package me.rerere.rikkahub.ui.assistant

import android.app.assist.AssistStructure
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.service.ChatService
import java.io.ByteArrayOutputStream
import kotlin.uuid.Uuid

/** Memory only. Receiving context never attaches, persists or sends it. */
data class AssistantScreenSnapshot(val screenshot: Bitmap? = null, val structure: AssistStructure? = null)

/** One instance per visible wake. A Koin factory may decorate the text driver via delegation. */
interface GeminiAssistantSessionDriver {
    val state: StateFlow<GeminiAssistantUiState>
    /** Start auto-listening here, after the host has checked the lock and acquired the conversation. */
    fun onShow(fromKeyguard: Boolean)
    fun onHide()
    fun listen()
    fun captureScreen(retake: Boolean)
    fun removeScreenshot()
    fun setSharing(enabled: Boolean)
    fun send(text: String, onSent: () -> Unit)
    fun stopGeneration()
    fun approve(toolCallId: String, approved: Boolean)

    fun interface Factory {
        fun create(
            scope: CoroutineScope,
            conversationId: Uuid,
            screen: StateFlow<AssistantScreenSnapshot>,
            textDriver: GeminiAssistantSessionDriver,
        ): GeminiAssistantSessionDriver
    }
}

internal class TextSessionDriver(
    private val scope: CoroutineScope,
    private val id: Uuid,
    private val screen: StateFlow<AssistantScreenSnapshot>,
    private val chat: ChatService,
    private val files: FilesManager,
    private val phone: PhoneUseManager,
) : GeminiAssistantSessionDriver {
    private val ui = MutableStateFlow(GeminiAssistantUiState())
    override val state: StateFlow<GeminiAssistantUiState> = ui

    init {
        scope.launch {
            combine(
                chat.getConversationFlow(id), chat.getReplyMessageIdFlow(id),
                chat.getGenerationJobStateFlow(id), chat.getGenerationStartedAtFlow(id), chat.errors,
            ) { conversation, replyId, job, started, errors ->
                val reply = replyId?.let { key ->
                    conversation.getMessageNodeByMessageId(key)?.messages?.first { it.id == key }
                }
                val parts = reply?.parts.orEmpty().filter { it is UIMessagePart.Text || it is UIMessagePart.Image }
                val error = started?.let { since -> errors.lastOrNull { it.conversationId == id && it.timestamp >= since } }
                GeminiAssistantUiState(
                    phase = when {
                        job == null -> AssistantPhase.IDLE
                        parts.isEmpty() -> AssistantPhase.THINKING
                        else -> AssistantPhase.STREAMING
                    },
                    transcript = conversation.currentMessages.lastOrNull {
                        it.role == MessageRole.USER && !it.isNoticeOnly
                    }?.toText()?.trim().orEmpty(),
                    reply = parts,
                    pendingTools = conversation.pendingToolCalls,
                    error = error?.let { it.title ?: it.error.message ?: "回复失败" },
                )
            }.flowOn(Dispatchers.Default).collect { turn ->
                ui.update {
                    it.copy(
                        phase = turn.phase, transcript = turn.transcript, reply = turn.reply,
                        pendingTools = turn.pendingTools, error = turn.error ?: it.error,
                    )
                }
            }
        }
    }

    override fun onShow(fromKeyguard: Boolean) = Unit
    override fun onHide() = Unit // The host cancels the scope and releases the ChatService reference.
    override fun listen() = ui.update { it.copy(error = "语音暂不可用，请使用键盘") }
    override fun setSharing(enabled: Boolean) = ui.update { it.copy(error = "连续共享暂不可用，可选择看屏幕") }
    override fun removeScreenshot() = ui.update { it.copy(screenshot = null, error = null) }

    override fun captureScreen(retake: Boolean) {
        if (ui.value.isTemporarilyHiddenForCapture || ui.value.sending) return
        if (!retake) {
            val bitmap = screen.value.screenshot
            ui.update {
                it.copy(
                    screenshot = bitmap,
                    offerRetake = bitmap == null,
                    error = if (bitmap == null) "系统未提供截图，可用无障碍重截" else null,
                )
            }
            return
        }
        scope.launch {
            try {
                val controller = checkNotNull(phone.controller.value) { "重截需要先开启 Phone Use 无障碍服务" }
                ui.update { it.copy(isTemporarilyHiddenForCapture = true) }
                // Let the transparent window and empty input region reach the compositor first.
                awaitFrame()
                awaitFrame()
                val bytes = controller.screenshot(1600)
                val bitmap = withContext(Dispatchers.Default) {
                    checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) { "无法解码截图" }
                }
                ui.update { it.copy(screenshot = bitmap, offerRetake = false, error = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ui.update { it.copy(error = e.message ?: "截屏失败") }
            } finally {
                ui.update { it.copy(isTemporarilyHiddenForCapture = false) }
            }
        }
    }

    override fun send(text: String, onSent: () -> Unit) {
        val snapshot = ui.value
        if (snapshot.sending || (text.isBlank() && snapshot.screenshot == null)) return
        ui.update { it.copy(sending = true, error = null) }
        scope.launch {
            try {
                val parts = mutableListOf<UIMessagePart>()
                if (text.isNotBlank()) parts += UIMessagePart.Text(text.trim())
                snapshot.screenshot?.let { bitmap ->
                    val uri = withContext(Dispatchers.IO) {
                        val bytes = ByteArrayOutputStream().use {
                            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) { "截图编码失败" }
                            it.toByteArray()
                        }
                        files.createChatFilesByByteArrays(listOf(bytes), "assistant.jpg", "image/jpeg").single()
                    }
                    parts += UIMessagePart.Image(uri.toString())
                }
                chat.sendMessage(id, parts)
                ui.update { it.copy(screenshot = null) }
                onSent()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ui.update { it.copy(error = e.message ?: "发送失败") }
            } finally {
                ui.update { it.copy(sending = false) }
            }
        }
    }

    override fun stopGeneration() {
        scope.launch { chat.stopGeneration(id) }
    }

    override fun approve(toolCallId: String, approved: Boolean) {
        chat.handleToolApproval(id, toolCallId, approved)
    }
}
