package me.rerere.rikkahub.ui.components.ai

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.components.ui.permission.PermissionCamera
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.utils.getComponentActivity
import me.rerere.rikkahub.utils.isAllowedFileType
import me.rerere.ui.sketch.SketchDialog
import me.rerere.ui.sketch.SketchResult
import me.rerere.ui.toast.ToastType
import org.koin.compose.koinInject
import java.io.File
import kotlin.uuid.Uuid

internal data class ChatAttachmentPickerActions(
    val onTakePicture: () -> Unit,
    val onPickImage: () -> Unit,
    val onPickVideo: () -> Unit,
    val onPickAudio: () -> Unit,
    val onPickFile: () -> Unit,
    val onSketch: () -> Unit,
)

@Composable
internal fun rememberChatAttachmentPickerActions(
    inputState: ChatInputState,
    setting: Settings,
    onAttachmentAdded: () -> Unit,
): ChatAttachmentPickerActions {
    val context = LocalContext.current
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    val filesManager: FilesManager = koinInject()
    val cameraPermission = rememberPermissionState(PermissionCamera)
    PermissionManager(permissionState = cameraPermission)

    var cameraOutputUri by remember { mutableStateOf<Uri?>(null) }
    var cameraOutputFile by remember { mutableStateOf<File?>(null) }
    val launchCameraCrop = useCropLauncher(
        onCroppedImageReady = { croppedUri ->
            inputState.addImages(filesManager.createChatFilesByContents(listOf(croppedUri)))
            onAttachmentAdded()
        },
        onCleanup = {
            cameraOutputFile?.delete()
            cameraOutputFile = null
            cameraOutputUri = null
        }
    )
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { captureSuccessful ->
        if (captureSuccessful && cameraOutputUri != null) {
            if (setting.displaySetting.skipCropImage) {
                inputState.addImages(filesManager.createChatFilesByContents(listOf(cameraOutputUri!!)))
                cameraOutputFile?.delete()
                cameraOutputFile = null
                cameraOutputUri = null
                onAttachmentAdded()
            } else {
                launchCameraCrop(cameraOutputUri!!)
            }
        } else {
            cameraOutputFile?.delete()
            cameraOutputFile = null
            cameraOutputUri = null
        }
    }
    val onTakePicture: () -> Unit = {
        if (cameraPermission.allRequiredPermissionsGranted) {
            cameraOutputFile = context.cacheDir.resolve("camera_${Uuid.random()}.jpg")
            cameraOutputUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                cameraOutputFile!!
            )
            cameraLauncher.launch(cameraOutputUri!!)
        } else {
            cameraPermission.requestPermissions()
        }
    }

    // MOD r19: 图片/视频改用应用内相册选择页（自建相册列表），不再走系统照片选择器的相册页
    val launchImageCrop = useCropLauncher(
        onCroppedImageReady = { croppedUri ->
            inputState.addImages(filesManager.createChatFilesByContents(listOf(croppedUri)))
            onAttachmentAdded()
        },
    )

    // MOD r18.5/r19: 选图/选视频前申请完整的照片/视频权限，自建相册页需要完整权限才能列出全部相册
    // （Android 14+ 若用户选了“仅所选照片”，再次申请会尝试弹“允许访问所有照片”）
    val mediaPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }
    fun hasFullMediaAccess(): Boolean = mediaPermissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    fun hasPartialMediaAccess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            ) == PackageManager.PERMISSION_GRANTED
    val mediaPrefs = remember {
        context.getSharedPreferences("media_picker_access", android.content.Context.MODE_PRIVATE)
    }
    var pendingMediaPickerKind by remember { mutableStateOf<GalleryKind?>(null) }
    var galleryPickerKind by remember { mutableStateOf<GalleryKind?>(null) }
    val mediaPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val kind = pendingMediaPickerKind
        pendingMediaPickerKind = null
        mediaPrefs.edit().putBoolean("asked", true).apply()
        if (!hasFullMediaAccess()) {
            val messageRes = if (hasPartialMediaAccess()) {
                R.string.chat_input_media_permission_partial
            } else {
                R.string.chat_input_media_permission_denied
            }
            toaster.show(resources.getString(messageRes), type = ToastType.Warning)
        }
        // 有部分授权时仍打开自建相册页（只显示已授权的那部分），完全拒绝则不打开
        if (kind != null && (hasFullMediaAccess() || hasPartialMediaAccess())) {
            galleryPickerKind = kind
        }
    }
    val openMediaPicker: (GalleryKind) -> Unit = { kind ->
        if (hasFullMediaAccess()) {
            galleryPickerKind = kind
        } else {
            val askedBefore = mediaPrefs.getBoolean("asked", false)
            val activity = context.getComponentActivity()
            // r21: 逐项检查缺失权限的 rationale，避免“只授了图片、没授视频”时被误判成永久拒绝
            val missingPermissions = mediaPermissions.filter {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
            }
            val canRequestAgain = missingPermissions.any {
                activity?.shouldShowRequestPermissionRationale(it) ?: true
            }
            if (askedBefore && !hasPartialMediaAccess() && !canRequestAgain) {
                // 已被永久拒绝：带用户去应用详情页开启完整照片/视频权限
                toaster.show(
                    resources.getString(R.string.chat_input_media_permission_open_settings),
                    type = ToastType.Warning
                )
                runCatching {
                    context.startActivity(
                        Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${context.packageName}")
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            } else {
                pendingMediaPickerKind = kind
                mediaPermissionLauncher.launch(mediaPermissions)
            }
        }
    }

    val audioPickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            if (selectedUris.isNotEmpty()) {
                inputState.addAudios(filesManager.createChatFilesByContents(selectedUris))
                onAttachmentAdded()
            }
        }

    val filePickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) {
                val documents = uris.mapNotNull { uri ->
                    val fileName = filesManager.getFileNameFromUri(uri) ?: "file"
                    val mime = filesManager.getFileMimeType(uri) ?: "text/plain"
                    if (isAllowedFileType(fileName, mime)) {
                        val localUri = filesManager.createChatFilesByContents(listOf(uri)).firstOrNull()
                            ?: run {
                                toaster.show(
                                    resources.getString(R.string.chat_input_file_read_failed, fileName),
                                    type = ToastType.Error
                                )
                                return@mapNotNull null
                            }
                        UIMessagePart.Document(url = localUri.toString(), fileName = fileName, mime = mime)
                    } else {
                        toaster.show(
                            resources.getString(R.string.chat_input_unsupported_file_type, fileName),
                            type = ToastType.Error
                        )
                        null
                    }
                }
                if (documents.isNotEmpty()) {
                    inputState.addFiles(documents)
                    onAttachmentAdded()
                }
            }
        }

    val scope = rememberCoroutineScope()
    var showSketch by remember { mutableStateOf(false) }
    // MOD r19: 自建相册页（图片/视频各自一个模式），选完走原来的裁剪/附件入列管线
    galleryPickerKind?.let { kind ->
        LocalGalleryPickerDialog(
            kind = kind,
            onDismiss = { galleryPickerKind = null },
            onConfirm = { selectedUris ->
                galleryPickerKind = null
                if (selectedUris.isNotEmpty()) {
                    if (kind == GalleryKind.IMAGE && !setting.displaySetting.skipCropImage && selectedUris.size == 1) {
                        launchImageCrop(selectedUris.first())
                    } else {
                        // r21: 图片/视频复制到应用目录放到 IO 线程，避免多选大文件时卡住主线程
                        scope.launch {
                            val copied = withContext(Dispatchers.IO) {
                                filesManager.createChatFilesByContents(selectedUris)
                            }
                            if (copied.isEmpty()) {
                                toaster.show(
                                    resources.getString(R.string.chat_input_attachment_read_failed),
                                    type = ToastType.Error
                                )
                            } else {
                                if (kind == GalleryKind.IMAGE) {
                                    inputState.addImages(copied)
                                } else {
                                    inputState.addVideos(copied)
                                }
                                onAttachmentAdded()
                            }
                        }
                    }
                }
            },
            onBrowseFiles = {
                galleryPickerKind = null
                filePickerLauncher.launch(arrayOf("*/*"))
            },
        )
    }
    if (showSketch) {
        SketchDialog(
            onDismiss = { showSketch = false },
            onConfirm = { result ->
                showSketch = false
                scope.launch {
                    inputState.addImages(listOfNotNull(filesManager.createChatFileBySketch(result)))
                    onAttachmentAdded()
                }
            },
        )
    }

    return ChatAttachmentPickerActions(
        onTakePicture = onTakePicture,
        onPickImage = { openMediaPicker(GalleryKind.IMAGE) },
        onPickVideo = { openMediaPicker(GalleryKind.VIDEO) },
        onPickAudio = { audioPickerLauncher.launch("audio/*") },
        onPickFile = { filePickerLauncher.launch(arrayOf("*/*")) },
        onSketch = { showSketch = true },
    )
}

/** 把画板的结果存成聊天附件。 */
internal suspend fun FilesManager.createChatFileBySketch(result: SketchResult): Uri? = withContext(Dispatchers.IO) {
    createChatFilesByByteArrays(
        byteArrays = listOf(result.encode()),
        displayName = "sketch.${result.extension}",
        mimeType = result.mimeType,
    ).firstOrNull()
}
