package me.rerere.rikkahub.ui.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.service.FloatingWakeVoiceInteractionService
import me.rerere.rikkahub.ui.assistant.AssistantAttachmentBridge.Mode
import me.rerere.rikkahub.utils.isAllowedFileType
import org.koin.android.ext.android.inject
import java.io.File
import kotlin.uuid.Uuid

/** Translucent, non-exported activity: the voice window has no ActivityResultRegistry. */
class AssistantAttachmentActivity : ComponentActivity() {
    companion object {
        private const val REQUEST = "attachment_request"
        private const val MODE = "attachment_mode"

        internal fun intent(context: Context, id: String, mode: Mode) =
            Intent(context, AssistantAttachmentActivity::class.java)
                .putExtra(REQUEST, id).putExtra(MODE, mode.name)
                .addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
    }

    private val files by inject<FilesManager>()
    private val transfer by viewModels<AssistantAttachmentTransfer>()
    private val requestId by lazy { intent.getStringExtra(REQUEST).orEmpty() }
    private val mode by lazy { Mode.valueOf(requireNotNull(intent.getStringExtra(MODE))) }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchPicker() else deliver(error = R.string.assistant_overlay_camera_permission)
    }
    private val camera = registerForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        val uri = transfer.cameraUri
        when {
            !taken -> deliver()
            uri == null || transfer.cameraFile?.length() == 0L -> deliver(error = R.string.assistant_overlay_attachment_failed)
            else -> importSelection(listOf(uri))
        }
    }
    private val gallery = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(6)) {
        // The ACTION_OPEN_DOCUMENT fallback on older devices does not enforce the picker limit.
        importSelection(it.take(6))
    }
    private val documents = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { importSelection(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AssistantAttachmentBridge.isPending(requestId)) {
            finish()
            return
        }
        when {
            transfer.copy != null -> awaitCopy()
            savedInstanceState == null -> launchPicker()
            // Otherwise the registry will redeliver the result across rotation.
        }
    }

    private fun launchPicker() {
        try {
            when (mode) {
                Mode.CAMERA -> {
                    if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                        permission.launch(Manifest.permission.CAMERA)
                        return
                    }
                    val file = File(cacheDir, "assistant_cam_${Uuid.random()}.jpg")
                    transfer.cameraFile = file
                    val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
                    transfer.cameraUri = uri
                    camera.launch(uri)
                }
                Mode.GALLERY -> gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                Mode.DOCUMENT -> documents.launch(arrayOf("*/*"))
            }
        } catch (e: RuntimeException) {
            Log.w("AssistantAttachment", "Picker unavailable", e)
            deliver(error = R.string.assistant_overlay_attachment_failed)
        }
    }

    private fun importSelection(uris: List<Uri>) {
        if (uris.isEmpty() || !AssistantAttachmentBridge.isPending(requestId)) {
            deliver()
            return
        }
        transfer.start(files, mode, uris)
        awaitCopy()
    }

    private fun awaitCopy() {
        lifecycleScope.launch {
            val result = requireNotNull(transfer.copy).await()
            deliver(result.parts, result.error)
        }
    }

    private fun deliver(parts: List<UIMessagePart> = emptyList(), error: Int? = null) {
        finish()
        if (!AssistantAttachmentBridge.complete(requestId, parts, error?.let { getString(it) }) {
                FloatingWakeVoiceInteractionService.resumeAttachments(it)
            }
        ) {
            files.discardAssistantFiles(parts)
        }
    }
}

internal fun FilesManager.discardAssistantFiles(parts: List<UIMessagePart>) {
    deleteChatFiles(parts.mapNotNull {
        when (it) {
            is UIMessagePart.Document -> it.url.toUri()
            is UIMessagePart.Image -> it.url.toUri()
            else -> null
        }
    })
}

internal data class AttachmentResult(val parts: List<UIMessagePart> = emptyList(), val error: Int? = null)

/** Keep the camera destination and one in-progress copy across activity recreation. */
internal class AssistantAttachmentTransfer : ViewModel() {
    var cameraFile: File? = null
    var cameraUri: Uri? = null
    var copy: Deferred<AttachmentResult>? = null
        private set

    fun start(files: FilesManager, mode: Mode, uris: List<Uri>) {
        copy = viewModelScope.async(Dispatchers.IO) {
            try {
                val metadata = if (mode == Mode.DOCUMENT) uris.map { uri ->
                    val name = files.getFileNameFromUri(uri) ?: uri.lastPathSegment.orEmpty()
                    val mime = files.getFileMimeType(uri) ?: "application/octet-stream"
                    if (!isAllowedFileType(name, mime)) {
                        return@async AttachmentResult(error = R.string.assistant_overlay_attachment_unsupported)
                    }
                    name to mime
                } else emptyList()
                val copied = files.createChatFilesByContents(uris)
                // FilesManager skips failed entries. Never associate a file with another document's metadata.
                if (copied.size != uris.size) {
                    files.deleteChatFiles(copied)
                    return@async AttachmentResult(error = R.string.assistant_overlay_attachment_failed)
                }
                AttachmentResult(copied.mapIndexed { index, uri ->
                    if (mode == Mode.DOCUMENT) {
                        val (name, mime) = metadata[index]
                        UIMessagePart.Document(uri.toString(), name, mime)
                    } else UIMessagePart.Image(uri.toString())
                })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("AssistantAttachment", "Could not import selection", e)
                AttachmentResult(error = R.string.assistant_overlay_attachment_failed)
            } finally {
                cameraFile?.delete()
                cameraFile = null
            }
        }
    }

    override fun onCleared() {
        cameraFile?.delete()
    }
}
