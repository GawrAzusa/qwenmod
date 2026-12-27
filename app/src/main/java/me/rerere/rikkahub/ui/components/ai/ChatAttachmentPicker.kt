package me.rerere.rikkahub.ui.components.ai

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.ui.permission.PermissionCamera
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.getComponentActivity
import me.rerere.ui.sketch.SketchDialog
import me.rerere.ui.toast.ToastType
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

/**
 * 附件面板各入口。选好的文件都交给 [importer]（由 ChatVM 持有），复制在它的作用域里进行，
 * 结果与失败提示由 [ChatAttachmentImportEffects] 处理
 */
@Composable
internal fun rememberChatAttachmentPickerActions(
    importer: ChatAttachmentImporter,
    setting: Settings,
): ChatAttachmentPickerActions {
    val context = LocalContext.current
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    val cameraPermission = rememberPermissionState(PermissionCamera)
    PermissionManager(permissionState = cameraPermission)

    var cameraOutputUri by remember { mutableStateOf<Uri?>(null) }
    var cameraOutputFile by remember { mutableStateOf<File?>(null) }
    fun clearCameraOutput() {
        cameraOutputFile?.delete()
        cameraOutputFile = null
        cameraOutputUri = null
    }
    // 裁剪结果的临时文件交给导入，导入结束后删
    fun importCropped(cropped: File) = importer.importImages(listOf(cropped.toUri()), release = { cropped.delete() })
    val launchCameraCrop = useCropLauncher(
        onCroppedImageReady = ::importCropped,
        onCleanup = ::clearCameraOutput,
    )
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { captureSuccessful ->
        val outputUri = cameraOutputUri
        if (captureSuccessful && outputUri != null) {
            if (setting.displaySetting.skipCropImage) {
                // 临时照片交给导入，导入结束后删；复制期间再拍一张不会被误删
                val outputFile = cameraOutputFile
                cameraOutputFile = null
                cameraOutputUri = null
                importer.importImages(listOf(outputUri), release = { outputFile?.delete() })
            } else {
                launchCameraCrop(outputUri)
            }
        } else {
            clearCameraOutput()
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
    val launchImageCrop = useCropLauncher(onCroppedImageReady = ::importCropped)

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
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents(), importer::importAudios)

    val filePickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), importer::importDocuments)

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
                        if (kind == GalleryKind.IMAGE) {
                            importer.importImages(selectedUris)
                        } else {
                            importer.importVideos(selectedUris)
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
                importer.importSketch(result)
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

/** 收集 [importer] 的结果并提示；[onAdded] 在有附件加入时调用（例如收起附件面板） */
@Composable
internal fun ChatAttachmentImportEffects(importer: ChatAttachmentImporter, onAdded: () -> Unit = {}) {
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    val currentOnAdded by rememberUpdatedState(onAdded)
    LaunchedEffect(importer) {
        importer.events.collect { event ->
            when (event) {
                AttachmentImportEvent.Added -> currentOnAdded()
                is AttachmentImportEvent.ReadFailed -> toaster.show(
                    event.fileName?.let { resources.getString(R.string.chat_input_file_read_failed, it) }
                        ?: resources.getString(R.string.chat_input_attachment_read_failed),
                    type = ToastType.Error,
                )

                is AttachmentImportEvent.Unsupported -> toaster.show(
                    resources.getString(R.string.chat_input_unsupported_file_type, event.fileName),
                    type = ToastType.Error,
                )

                is AttachmentImportEvent.Failed -> {
                    Log.e("ChatAttachmentImport", "import attachment failed", event.error)
                    toaster.show("Failed to add attachment: ${event.error.message ?: event.error}", type = ToastType.Error)
                }

                AttachmentImportEvent.TargetChanged -> toaster.show(
                    "The message being edited changed, so the attachments that were still being added were dropped",
                    type = ToastType.Info,
                )
            }
        }
    }
}
