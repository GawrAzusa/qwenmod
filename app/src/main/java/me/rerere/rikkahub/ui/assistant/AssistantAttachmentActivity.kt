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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.service.FloatingWakeVoiceInteractionService
import me.rerere.rikkahub.ui.assistant.AssistantAttachmentBridge.Mode
import me.rerere.rikkahub.utils.isAllowedFileType
import org.koin.android.ext.android.inject
import java.io.File
import java.io.InputStream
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
        // Retain only application-scoped dependencies across a configuration change.
        val app = applicationContext
        val manager = files
        val selection = mode
        transfer.start(requestId, app::getString, manager::discardAssistantFiles) {
            val sources = uris.map { uri ->
                val name = manager.getFileNameFromUri(uri) ?: uri.lastPathSegment.orEmpty()
                val mime = manager.getFileMimeType(uri) ?: "application/octet-stream"
                AttachmentSource(name, mime) { checkNotNull(app.contentResolver.openInputStream(uri)) }
            }
            importAssistantFiles(
                app.cacheDir, selection, sources,
                promote = { file, name, mime -> manager.promoteStagedChatFile(file, name, mime).toString() },
                delete = { urls -> manager.deleteChatFiles(urls.map { it.toUri() }) },
            )
        }
        awaitCopy()
    }

    private fun awaitCopy() {
        // The waiter only closes this Activity. The retained transfer owns delivery and cleanup.
        lifecycleScope.launch {
            requireNotNull(transfer.copy).join()
            finish()
        }
    }

    private fun deliver(error: Int? = null) {
        AssistantAttachmentBridge.complete(requestId, emptyList(), error?.let { getString(it) }) {
            FloatingWakeVoiceInteractionService.resumeAttachments(it)
        }
        finish()
    }

    override fun finish() {
        if (AssistantAttachmentBridge.isPending(requestId)) transfer.cancel(requestId)
        super.finish()
    }

    override fun onDestroy() {
        if (isFinishing && AssistantAttachmentBridge.isPending(requestId)) transfer.cancel(requestId)
        super.onDestroy()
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

internal class AttachmentSource(val name: String, val mime: String, val open: () -> InputStream)

/** Stage one provider stream at a time; the batch owns promoted files until it returns. */
internal suspend fun importAssistantFiles(
    cacheDir: File,
    mode: Mode,
    sources: List<AttachmentSource>,
    promote: (File, String, String) -> String,
    delete: (List<String>) -> Unit,
): AttachmentResult {
    if (mode == Mode.DOCUMENT && sources.any { !isAllowedFileType(it.name, it.mime) }) {
        return AttachmentResult(error = R.string.assistant_overlay_attachment_unsupported)
    }
    val context = currentCoroutineContext()
    val created = mutableListOf<String>()
    try {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        val parts = sources.map { source ->
            context.ensureActive()
            val staged = File.createTempFile("assistant_import_", null, cacheDir)
            val url = try {
                source.open().use { input ->
                    staged.outputStream().use { output ->
                        while (true) {
                            context.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
                context.ensureActive()
                promote(staged, source.name, source.mime).also { created += it }
            } finally {
                staged.delete()
            }
            if (mode == Mode.DOCUMENT) UIMessagePart.Document(url, source.name, source.mime)
            else UIMessagePart.Image(url)
        }
        context.ensureActive()
        return AttachmentResult(parts)
    } catch (t: Throwable) {
        if (created.isNotEmpty()) delete(created)
        throw t
    }
}

/** Keep the camera destination and one in-progress copy across activity recreation. */
internal class AssistantAttachmentTransfer(
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val resume: (String) -> Unit = { FloatingWakeVoiceInteractionService.resumeAttachments(it) },
) : ViewModel() {
    var cameraFile: File? = null
    var cameraUri: Uri? = null
    var copy: Job? = null
        private set

    fun cancel(requestId: String) {
        copy?.cancel()
        // A blocked provider may not return promptly. Release the live or detached draft now.
        AssistantAttachmentBridge.complete(requestId, emptyList(), null, resume)
    }

    fun start(
        requestId: String,
        strings: (Int) -> String,
        discard: (List<UIMessagePart>) -> Unit,
        load: suspend () -> AttachmentResult,
    ) {
        copy = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var result = AttachmentResult()
            try {
                // Capture ownership inside IO: prompt cancellation can drop a withContext return value.
                withContext(io) { result = load() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("AssistantAttachment", "Could not import selection", e)
                result = AttachmentResult(error = R.string.assistant_overlay_attachment_failed)
            } finally {
                val cancelled = !isActive
                withContext(NonCancellable) {
                    val delivery = if (cancelled) AttachmentResult() else result
                    val accepted = AssistantAttachmentBridge.complete(
                        requestId, delivery.parts, delivery.error?.let(strings), resume,
                    )
                    cameraFile?.delete()
                    cameraFile = null
                    if ((!accepted || cancelled) && result.parts.isNotEmpty()) {
                        withContext(io) { discard(result.parts) }
                    }
                }
            }
        }
    }

    override fun onCleared() {
        cameraFile?.delete()
    }
}
