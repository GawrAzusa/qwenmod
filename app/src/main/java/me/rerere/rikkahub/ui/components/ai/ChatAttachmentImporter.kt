package me.rerere.rikkahub.ui.components.ai

import android.net.Uri
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.utils.isAllowedFileType
import me.rerere.ui.sketch.SketchResult

/** 附件导入的结果，由界面收集后提示 */
sealed interface AttachmentImportEvent {
    data object Added : AttachmentImportEvent

    /** 读取失败；[fileName] 为空时不知道是哪一个 */
    data class ReadFailed(val fileName: String?) : AttachmentImportEvent

    data class Unsupported(val fileName: String) : AttachmentImportEvent

    data class Failed(val error: Throwable) : AttachmentImportEvent

    /** 复制期间输入框换了编辑对象，附件已丢弃 */
    data object TargetChanged : AttachmentImportEvent
}

/**
 * MOD: 输入框附件导入的运行规则，所有导入入口共用。由持有 [inputState] 的一方创建并提供 [scope]：
 * 聊天页是 ChatVM 的 viewModelScope，页面重组、旋转、切换布局都不会中断，会话销毁时才取消
 *
 * - 导入期间计入 [ChatInputState.pendingImports]，发送入口据此拦截
 * - 复制在 [ioDispatcher] 上进行，完成后在 [scope] 的线程上提交，提交只追加，不覆盖期间新加的内容
 * - 取消时删掉已复制的文件；复制抛错时发 [AttachmentImportEvent.Failed]
 * - 附件归发起导入时的那条输入：复制期间切换了编辑的消息（或退出编辑）就丢弃并发 [AttachmentImportEvent.TargetChanged]
 */
class AttachmentImportRunner(
    private val scope: CoroutineScope,
    private val inputState: ChatInputState,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val eventChannel = Channel<AttachmentImportEvent>(Channel.UNLIMITED)

    /** 界面暂时不在时先缓冲，回来后仍能收到 */
    val events: Flow<AttachmentImportEvent> = eventChannel.receiveAsFlow()

    fun emit(event: AttachmentImportEvent) {
        eventChannel.trySend(event)
    }

    /** 把导入结果追加到输入框当前内容后面（不覆盖期间新加的），并提示没能加入的文件 */
    fun appendParts(imported: ImportedParts) {
        imported.unsupportedNames.forEach { emit(AttachmentImportEvent.Unsupported(it)) }
        imported.failedNames.forEach { emit(AttachmentImportEvent.ReadFailed(it)) }
        if (imported.parts.isEmpty()) return
        inputState.messageContent = inputState.messageContent + imported.parts
        emit(AttachmentImportEvent.Added)
    }

    /**
     * @param awaitReady 复制前要等的条件，返回 false 时放弃这次导入（等待期间也计入进行中）
     * @param release 结束后（含失败、取消）执行，用来删掉交给这次导入的临时源文件
     */
    fun <R> launch(
        copy: () -> R,
        discard: (R) -> Unit,
        commit: (R) -> Unit,
        awaitReady: suspend () -> Boolean = { true },
        release: () -> Unit = {},
    ): Job =
        // 不经调度立即开始，调用返回前计数已经加上，不依赖 scope 用的是不是 immediate 调度器
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                inputState.trackImport {
                    if (!awaitReady()) return@trackImport
                    val target = inputState.editingMessage
                    val result = importOffMainThread(copy, discard, ioDispatcher)
                    if (inputState.editingMessage == target) {
                        commit(result)
                    } else {
                        withContext(NonCancellable + ioDispatcher) { discard(result) }
                        emit(AttachmentImportEvent.TargetChanged)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                emit(AttachmentImportEvent.Failed(error))
            } finally {
                withContext(NonCancellable + ioDispatcher) { release() }
            }
        }
}

/** 复制出的附件，以及没能加入的文件名 */
data class ImportedParts(
    val parts: List<UIMessagePart>,
    val unsupportedNames: List<String> = emptyList(),
    val failedNames: List<String> = emptyList(),
)

/** 聊天输入框的附件导入入口：选择器各路径、粘贴、画板、分享进入都走这里 */
class ChatAttachmentImporter(
    scope: CoroutineScope,
    private val inputState: ChatInputState,
    private val filesManager: FilesManager,
) {
    private val runner = AttachmentImportRunner(scope, inputState)

    val events: Flow<AttachmentImportEvent> = runner.events

    fun importImages(uris: List<Uri>, release: () -> Unit = {}) =
        importMedia(uris, release) { UIMessagePart.Image(it.toString()) }

    fun importVideos(uris: List<Uri>) = importMedia(uris) { UIMessagePart.Video(it.toString()) }

    fun importAudios(uris: List<Uri>) = importMedia(uris) { UIMessagePart.Audio(it.toString()) }

    private fun importMedia(uris: List<Uri>, release: () -> Unit = {}, toPart: (Uri) -> UIMessagePart) {
        if (uris.isEmpty()) return release()
        runner.launch(
            copy = { filesManager.createChatFilesByContents(uris) },
            discard = { filesManager.deleteChatFiles(it) },
            commit = { copied ->
                if (copied.size < uris.size) runner.emit(AttachmentImportEvent.ReadFailed(null))
                runner.appendParts(ImportedParts(copied.map(toPart)))
            },
            release = release,
        )
    }

    /** 文件选择器选的文档：先按名称和 MIME 判断类型，不支持的不复制 */
    fun importDocuments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        launchParts {
            copyClassified(uris) { _, name, mime ->
                val documentMime = mime ?: "text/plain"
                if (isAllowedFileType(name, documentMime)) Classified.Document(documentMime) else null
            }
        }
    }

    /**
     * 分享或快捷方式带进来的文件：图片、视频、音频按类型加入，其余按文档判断类型
     * [isAllowed] 是分享来源过滤，[onCopied] 在某个文件复制成功后调用（用于收回快捷方式照片的放行）
     */
    fun importShared(
        uris: List<Uri>,
        awaitReady: suspend () -> Boolean,
        isAllowed: (Uri) -> Boolean,
        onCopied: (Uri) -> Unit,
    ) {
        if (uris.isEmpty()) return
        launchParts(awaitReady) {
            copyClassified(uris.filter(isAllowed), onCopied) { _, name, mime ->
                when {
                    mime?.startsWith("image/") == true -> Classified.Image
                    mime?.startsWith("video/") == true -> Classified.Video
                    mime?.startsWith("audio/") == true -> Classified.Audio
                    // r21: 与文件选择器保持一致，只把可解析的文档类型作为文本附件发给模型
                    isAllowedFileType(name, mime ?: "application/octet-stream") ->
                        Classified.Document(mime ?: "application/octet-stream")

                    else -> null
                }
            }
        }
    }

    /** 粘贴的长文本存成文本附件 */
    fun importPastedText(text: String) {
        launchParts { ImportedParts(listOf(filesManager.createChatTextFile(text))) }
    }

    /** 画板画好的新图片 */
    fun importSketch(result: SketchResult) {
        launchParts { ImportedParts(listOfNotNull(saveSketch(result)?.let { UIMessagePart.Image(it.toString()) })) }
    }

    /** 在输入框已有的 [original] 上画完：保存后原位替换；保存期间原图已被移走就不加 */
    fun replaceWithSketch(original: UIMessagePart.Image, result: SketchResult) {
        runner.launch(
            copy = { saveSketch(result) },
            discard = { uri -> uri?.let { filesManager.deleteChatFiles(listOf(it)) } },
            commit = { uri ->
                if (uri == null) return@launch
                if (original !in inputState.messageContent) {
                    filesManager.deleteChatFiles(listOf(uri))
                    return@launch
                }
                inputState.messageContent = inputState.messageContent.map {
                    if (it == original) UIMessagePart.Image(uri.toString()) else it
                }
                if (inputState.shouldDeleteFileOnRemove(original)) {
                    filesManager.deleteChatFiles(listOf(original.url.toUri()))
                }
            },
        )
    }

    private fun saveSketch(result: SketchResult): Uri? = filesManager.createChatFilesByByteArrays(
        byteArrays = listOf(result.encode()),
        displayName = "sketch.${result.extension}",
        mimeType = result.mimeType,
    ).firstOrNull()

    private fun launchParts(awaitReady: suspend () -> Boolean = { true }, copy: () -> ImportedParts) {
        runner.launch(
            copy = copy,
            discard = { imported -> filesManager.deleteChatFiles(imported.parts.mapNotNull { it.localUri() }) },
            commit = runner::appendParts,
            awaitReady = awaitReady,
        )
    }

    private sealed interface Classified {
        data object Image : Classified
        data object Video : Classified
        data object Audio : Classified
        data class Document(val mime: String) : Classified
    }

    /** 逐个查询名称和 MIME 并分类，分类为 null 的不复制，记为不支持 */
    private fun copyClassified(
        uris: List<Uri>,
        onCopied: (Uri) -> Unit = {},
        classify: (uri: Uri, name: String, mime: String?) -> Classified?,
    ): ImportedParts {
        val parts = mutableListOf<UIMessagePart>()
        val unsupported = mutableListOf<String>()
        val failed = mutableListOf<String>()
        uris.forEach { uri ->
            val name = filesManager.getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
            val kind = classify(uri, name, filesManager.getFileMimeType(uri))
            if (kind == null) {
                unsupported += name
                return@forEach
            }
            val local = filesManager.createChatFilesByContents(listOf(uri)).firstOrNull()
            if (local == null) {
                failed += name
                return@forEach
            }
            onCopied(uri)
            parts += when (kind) {
                Classified.Image -> UIMessagePart.Image(local.toString())
                Classified.Video -> UIMessagePart.Video(local.toString())
                Classified.Audio -> UIMessagePart.Audio(local.toString())
                is Classified.Document -> UIMessagePart.Document(
                    url = local.toString(),
                    fileName = name,
                    mime = kind.mime
                )
            }
        }
        return ImportedParts(parts, unsupported, failed)
    }

    private fun UIMessagePart.localUri(): Uri? = when (this) {
        is UIMessagePart.Image -> url.toUri()
        is UIMessagePart.Video -> url.toUri()
        is UIMessagePart.Audio -> url.toUri()
        is UIMessagePart.Document -> url.toUri()
        else -> null
    }
}
