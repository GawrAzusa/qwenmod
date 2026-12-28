package me.rerere.rikkahub.ui.assistant

import android.app.assist.AssistStructure
import android.graphics.Bitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.AssistantScreenContextManager
import me.rerere.rikkahub.assistant.AssistantScreenPayload
import me.rerere.rikkahub.assistant.AssistantScreenShareController
import me.rerere.rikkahub.assistant.AssistantTurnContext
import me.rerere.rikkahub.assistant.AssistantVoiceCoordinator
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import me.rerere.rikkahub.assistant.HideAssistantOverlay
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import me.rerere.rikkahub.assistant.ScreenTurnResult
import me.rerere.rikkahub.assistant.ToolOutcome
import me.rerere.rikkahub.assistant.outcome
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.SessionActivity
import me.rerere.rikkahub.service.isVoiceTurnInput
import kotlin.uuid.Uuid

/** Memory only. Receiving context never attaches, persists or sends it. */
data class AssistantScreenSnapshot(val screenshot: Bitmap? = null, val structure: AssistStructure? = null)

interface GeminiAssistantSessionDriver {
    val state: StateFlow<GeminiAssistantUiState>
    val requestInitialTypingFocus: StateFlow<Boolean>
    fun onShow(fromKeyguard: Boolean)

    /**
     * 离开：已经发出的回合移交给对话继续跑，没发出去的丢弃，窗口收起的所有路径都会走到；
     * 正在选附件时例外，草稿、附件和截图留在暂存里，选完回来恢复
     */
    fun onHide()

    /** 结束：撤回排队的输入，取消自己的回合并撤销待审批的工具；用户主动关闭时在 [onHide] 之前调用 */
    fun onClose()
    fun onMinimizeFromBack()
    fun listen()
    fun wakeVoiceFromHardware()
    fun setTtsEnabled(enabled: Boolean)
    fun setContinuousVoiceEnabled(enabled: Boolean)
    fun cancelListening()
    fun cancelListeningForTyping()
    fun captureScreen(retake: Boolean)
    fun sendExistingScreen()
    fun sendTextOnly()
    fun removeScreenshot()
    fun addUserAttachments(parts: List<UIMessagePart>)
    fun removeUserAttachment(part: UIMessagePart)
    fun removeUserAttachment(index: Int)
    fun clearUserAttachments()
    fun setAttachmentError(error: String?)
    fun stashAttachments(conversationId: Uuid, draft: String): String
    fun restoreAttachments(stash: AssistantAttachmentBridge.Stash)
    fun setSharing(enabled: Boolean)
    fun send(text: String, onSent: () -> Unit)
    fun stopGeneration()
    fun approve(toolCallId: String, approved: Boolean)

    fun interface Factory {
        fun create(
            scope: CoroutineScope,
            conversationId: Uuid,
            screen: StateFlow<AssistantScreenSnapshot>,
            hideOverlay: HideAssistantOverlay,
        ): GeminiAssistantSessionDriver
    }
}

/** The host owns the scope and the conversation reference for exactly one visible wake. */
internal class WakeSessionDriver(
    private val scope: CoroutineScope,
    screen: StateFlow<AssistantScreenSnapshot>,
    private val hideOverlay: HideAssistantOverlay,
    frameTimeoutMessage: String,
    private val strings: (Int) -> String,
    screenManager: AssistantScreenContextManager,
    private val shareController: AssistantScreenShareController,
    conversation: Flow<GeminiAssistantUiState>,
    private val toolApproval: (String, Boolean) -> Unit,
    private val ordinaryTask: () -> SessionActivity?,
    private val cancelOwnTurns: () -> Boolean,
    private val stopConversation: () -> Unit,
    private val releaseConversation: () -> Unit,
    private val shouldAutoListenOnWake: suspend () -> Boolean,
    private val discardUserAttachments: (List<UIMessagePart>) -> Unit = {},
    createVoice: (suspend () -> AssistantTurnContext?) -> AssistantVoiceCoordinator,
) : GeminiAssistantSessionDriver {
    private val screens = MutableStateFlow(screenManager)
    private val currentScreen get() = screens.value
    private val userAttachments = MutableStateFlow<List<UIMessagePart>>(emptyList())
    private val attachmentError = MutableStateFlow<String?>(null)
    private val microphoneRequired = MutableStateFlow(false)
    private enum class ScreenChoice { RETRY, EXISTING, TEXT_ONLY }
    private val pendingScreenChoice = MutableStateFlow<CompletableDeferred<ScreenChoice>?>(null)
    private val voice = createVoice { screenForTurn(frameTimeoutMessage) }.apply {
        bindUserAttachments({ userAttachments.value }) { userAttachments.value = emptyList() }
    }

    private suspend fun awaitScreenChoice(): ScreenChoice {
        val choice = CompletableDeferred<ScreenChoice>()
        pendingScreenChoice.value = choice
        return try {
            choice.await()
        } finally {
            pendingScreenChoice.value = null
        }
    }

    private suspend fun screenForTurn(frameTimeoutMessage: String): AssistantTurnContext? {
        // A failed retake keeps the previous preview, but does not authorize sending it.
        while (currentScreen.status.first { it != ScreenCaptureStatus.CAPTURING }.failed) {
            when (awaitScreenChoice()) {
                ScreenChoice.RETRY -> currentScreen.retake(hideOverlay)
                ScreenChoice.EXISTING -> currentScreen.confirmExistingAttachment()
                ScreenChoice.TEXT_ONLY -> {
                    currentScreen.clear()
                    return AssistantTurnContext.TextOnly
                }
            }
        }
        var stalled = false
        while (true) {
            if (currentScreen.attachedScreen.value == null && shareController.isSharing.value) {
                // Consent (or a restarted share after a stall) can finish before the worker publishes its first frame.
                val ready = withTimeoutOrNull(5_000) {
                    combine(shareController.latestFrame, shareController.isSharing) { frame, active ->
                        frame != null || !active
                    }.first { it }
                }
                check(ready == true) { frameTimeoutMessage }
            }
            when (val result = currentScreen.providePayloadForTurn(shareController, hideOverlay)) {
                is AssistantScreenPayload -> return result
                null -> if (!stalled) return null
                ScreenTurnResult.Stalled -> stalled = true
            }
            // Once a shared capture stalls, neither a stale Retry tap nor projection loss mid-Retry may send text alone.
            do {
                if (awaitScreenChoice() == ScreenChoice.TEXT_ONLY) return AssistantTurnContext.TextOnly
            } while (!shareController.isSharing.value)
        }
    }

    init {
        scope.launch {
            screen.map { it.screenshot }.distinctUntilChanged().collect { currentScreen.setSystemAssistScreenshot(it) }
        }
    }

    // The UI StateFlow starts with an idle placeholder while the repository runs on Default.
    // Gate auto-start on the first real snapshot, not that placeholder or a second subscription.
    private val liveChat = conversation.stateIn(scope, SharingStarted.Eagerly, null)
    private var initialInput: Job? = null
    override val requestInitialTypingFocus = MutableStateFlow(false)

    private fun cancelInitialInput() {
        initialInput?.cancel()
        requestInitialTypingFocus.value = false
    }

    private val chatState = combine(
        combine(liveChat.filterNotNull(), voice.submittedTurnId) { chat, turnId ->
            if (turnId == null || chat.userMessageId == turnId) chat
            // 会话末尾不是自己这一轮（还在排队，或别处又发了消息）：只藏起它的回复，进度、错误和等审批的工具照常显示
            else chat.copy(
                phase = if (chat.generating) AssistantPhase.THINKING else AssistantPhase.IDLE,
                reply = emptyList(),
            )
        },
        screens.flatMapLatest { manager ->
            combine(manager.attachedScreen, manager.status) { preview, status -> preview to status }
        },
        shareController.isSharing,
        shareController.errorResource,
    ) { chat, screenState, sharing, shareError ->
        val (attachment, status) = screenState
        chat.copy(
            attachedScreen = attachment,
            captureStatus = status,
            isSharing = sharing,
            error = shareError?.let(strings) ?: chat.error,
        )
    }

    private val turnState = combine(
        chatState,
        voice.voicePhase,
        voice.lastUserTranscript,
        voice.errorMessage,
        microphoneRequired,
    ) { chat, voicePhase, transcript, error, permission ->
        // Only a failure from this reply can defer to its localized ChatError. An earlier chat
        // must not mask a new admission, screen, recognition or playback error.
        val failedReply = voice.failedReplyTurnId
        val preferChatError = failedReply != null && chat.userMessageId == failedReply
        chat.copy(
            phase = when {
                voicePhase == AssistantVoicePhase.ERROR -> AssistantPhase.IDLE
                // 朗读自己的回复时，别的任务可能已经开始了
                voicePhase == AssistantVoicePhase.SPEAKING_TTS -> AssistantPhase.SPEAKING
                chat.generating -> chat.phase
                voicePhase == AssistantVoicePhase.THINKING_STREAMING -> AssistantPhase.THINKING
                voicePhase == AssistantVoicePhase.CONNECTING || voicePhase == AssistantVoicePhase.LISTENING ||
                    voicePhase == AssistantVoicePhase.FINALIZING_ASR -> AssistantPhase.LISTENING
                else -> AssistantPhase.IDLE
            },
            voicePhase = voicePhase,
            microphoneRequired = permission,
            transcript = transcript.ifBlank { chat.transcript },
            error = if (preferChatError) chat.error ?: error else error ?: chat.error,
        )
    }

    private val voiceState = combine(
        turnState, voice.audioLevel, voice.partialTranscript, voice.ttsEnabled, pendingScreenChoice,
    ) { turn, level, partial, speaker, pending ->
        turn.copy(
            audioLevel = level,
            partialTranscript = partial,
            ttsEnabled = speaker,
            awaitingScreenDecision = pending != null,
            reply = if (pending != null) emptyList() else turn.reply,
        )
    }

    override val state = combine(
        voiceState, voice.continuousVoiceEnabled, userAttachments, attachmentError,
    ) { turn, continuous, parts, error ->
        turn.copy(continuousVoiceEnabled = continuous, userAttachments = parts, error = error ?: turn.error)
    }.stateIn(scope, SharingStarted.Eagerly, GeminiAssistantUiState())

    private val GeminiAssistantUiState.blocksInitialInput: Boolean
        get() = generating || pendingTools.isNotEmpty() || awaitingScreenDecision

    override fun onShow(fromKeyguard: Boolean) {
        cancelInitialInput()
        if (state.value.blocksInitialInput) return
        initialInput = scope.launch {
            val snapshot = liveChat.filterNotNull().first()
            if (snapshot.blocksInitialInput || state.value.blocksInitialInput) return@launch
            val autoListen = shouldAutoListenOnWake()
            if (liveChat.value?.blocksInitialInput == true || state.value.blocksInitialInput) return@launch
            if (autoListen) {
                startOrFinishListening()
            } else if (!fromKeyguard) {
                requestInitialTypingFocus.value = true
            }
        }
    }

    override fun listen() {
        cancelInitialInput()
        startOrFinishListening()
    }

    override fun wakeVoiceFromHardware() {
        cancelInitialInput()
        microphoneRequired.value = !voice.microphoneGranted()
        if (microphoneRequired.value) return
        val current = state.value
        if (current.pendingTools.isNotEmpty() || current.awaitingScreenDecision) return
        voice.wakeListening()
    }

    private fun startOrFinishListening() {
        microphoneRequired.value = !voice.microphoneGranted()
        if (microphoneRequired.value) return
        when (voice.voicePhase.value) {
            AssistantVoicePhase.LISTENING -> voice.stopListeningAndSendNow()
            AssistantVoicePhase.SPEAKING_TTS -> {
                voice.interruptResponse()
                voice.startListening()
            }
            else -> voice.startListening()
        }
    }

    override fun setTtsEnabled(enabled: Boolean) = voice.setTtsEnabled(enabled)

    override fun setContinuousVoiceEnabled(enabled: Boolean) = voice.setContinuousVoiceEnabled(enabled)

    override fun cancelListeningForTyping() {
        cancelInitialInput()
        voice.cancelListeningForTyping()
    }

    override fun cancelListening() {
        cancelInitialInput()
        voice.cancelListening()
    }

    override fun captureScreen(retake: Boolean) {
        if (currentScreen.status.value == ScreenCaptureStatus.CAPTURING) return
        pendingScreenChoice.value?.let {
            it.complete(ScreenChoice.RETRY)
            return
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            currentScreen.captureSingleScreen(hideOverlay, forceFresh = retake)
        }
    }

    override fun sendExistingScreen() {
        pendingScreenChoice.value?.complete(
            if (currentScreen.attachedScreen.value != null) ScreenChoice.EXISTING else ScreenChoice.RETRY,
        )
    }

    override fun sendTextOnly() {
        pendingScreenChoice.value?.complete(ScreenChoice.TEXT_ONLY)
    }

    override fun removeScreenshot() = currentScreen.clear()

    override fun addUserAttachments(parts: List<UIMessagePart>) {
        require(parts.all { it is UIMessagePart.Image || it is UIMessagePart.Document })
        attachmentError.value = null
        userAttachments.value += parts
    }

    override fun removeUserAttachment(part: UIMessagePart) {
        removeUserAttachment(userAttachments.value.indexOfFirst { it === part })
    }

    override fun removeUserAttachment(index: Int) {
        if (index !in userAttachments.value.indices) return
        val parts = userAttachments.value.toMutableList()
        val removed = parts.removeAt(index)
        userAttachments.value = parts
        discardUserAttachments(listOf(removed))
    }

    override fun clearUserAttachments() {
        val previous = userAttachments.value
        userAttachments.value = emptyList()
        if (previous.isNotEmpty()) discardUserAttachments(previous)
    }

    override fun setAttachmentError(error: String?) {
        attachmentError.value = error
    }

    override fun stashAttachments(conversationId: Uuid, draft: String): String {
        cancelListeningForTyping()
        val preview = currentScreen.attachedScreen.value
        return AssistantAttachmentBridge.begin(
            AssistantAttachmentBridge.Stash(
                conversationId, draft, userAttachments.value, preview, voice.ttsEnabled.value, voice.continuousVoiceEnabled.value,
                currentScreen.takeIf { preview != null || it.status.value.failed }, discardUserAttachments,
            ), this,
        )
    }

    override fun restoreAttachments(stash: AssistantAttachmentBridge.Stash) {
        cancelInitialInput()
        stash.screenOwner?.let { screens.value = it }
        addUserAttachments(stash.userAttachments + stash.result)
        setAttachmentError(stash.error)
        voice.restoreTtsEnabled(stash.ttsEnabled)
        voice.restoreContinuousVoiceEnabled(stash.continuousVoiceEnabled)
    }

    override fun setSharing(enabled: Boolean) {
        if (enabled) shareController.startSharing() else shareController.stopSharing()
    }

    override fun send(text: String, onSent: () -> Unit) {
        cancelInitialInput()
        attachmentError.value = null
        voice.submitText(text, allowAttachmentOnly = currentScreen.attachedScreen.value != null, onSent = onSent)
    }

    override fun stopGeneration() {
        val phase = voice.voicePhase.value
        // 先记下此刻的任务，撤回自己的之后，排在后面的消息可能马上开始
        val task = ordinaryTask()
        voice.interruptResponse()
        if (phase == AssistantVoicePhase.SPEAKING_TTS) return
        // 还没发出去的输入也算自己的；自己的在等压缩结束时只取消自己的，压缩照常做完
        val ownInput = cancelOwnTurns() || phase == AssistantVoicePhase.THINKING_STREAMING
        if (task == SessionActivity.Generating || task != null && !ownInput) stopConversation()
    }

    override fun approve(toolCallId: String, approved: Boolean) {
        // 错误可能就是在提示先处理审批，不清掉就看不到之后的进度
        if (voice.voicePhase.value == AssistantVoicePhase.ERROR) voice.interruptResponse()
        toolApproval(toolCallId, approved)
    }

    override fun onMinimizeFromBack() {
        cancelInitialInput()
        voice.cancelListeningIfUncommitted()
        if (voice.voicePhase.value == AssistantVoicePhase.SPEAKING_TTS) voice.interruptResponse()
    }

    override fun onClose() {
        voice.close()
        cancelOwnTurns()
    }

    override fun onHide() {
        cancelInitialInput()
        voice.close()
        releaseConversation()
        shareController.stopSharing()
        if (AssistantAttachmentBridge.detach(this)) {
            currentScreen.setSystemAssistScreenshot(null)
            userAttachments.value = emptyList()
        } else {
            clearUserAttachments()
            currentScreen.clear()
        }
    }
}

// Back must not use cancelListening() unconditionally: it also discards FINALIZING_ASR.
internal fun AssistantVoiceCoordinator.cancelListeningIfUncommitted() {
    when (voicePhase.value) {
        AssistantVoicePhase.CONNECTING, AssistantVoicePhase.LISTENING -> cancelListening()
        else -> Unit
    }
}

// Raw request/exception details belong in diagnostics, not the compact overlay.
internal fun ChatError.overlayFailureText(fallback: String): String = title?.takeIf { it.isNotBlank() } ?: fallback

internal fun ChatService.assistantConversation(id: Uuid, replyFailure: String): Flow<GeminiAssistantUiState> = combine(
    getConversationFlow(id),
    getReplyMessageIdFlow(id),
    getGenerationJobStateFlow(id),
    getGenerationStartedAtFlow(id),
    errors,
) { conversation, replyId, job, started, errors ->
    val error = started?.let { since -> errors.lastOrNull { it.conversationId == id && it.timestamp >= since } }
    conversation.assistantState(replyId, job != null, error?.overlayFailureText(replyFailure))
}.flowOn(Dispatchers.Default)

internal fun Conversation.assistantState(
    replyId: Uuid?,
    generating: Boolean,
    error: String? = null,
): GeminiAssistantUiState {
    val messages = currentMessages
    val userIndex = messages.indexOfLast { it.isVoiceTurnInput }
    val user = messages.getOrNull(userIndex)
    // Compression can split one answer across several assistant nodes. Never include a previous turn.
    val end = when {
        replyId != null -> messages.indexOfLast { it.id == replyId }
        messages.lastOrNull()?.isContextCheckpoint == true -> messages.lastIndex
        else -> -1
    }
    val parts = if (user == null || end <= userIndex) emptyList() else {
        messages.subList(userIndex + 1, end + 1)
            .filter { it.role == MessageRole.ASSISTANT && !it.isNoticeOnly && !it.isContextCheckpoint }
            .flatMap { it.parts.assistantReplyParts() }
    }
    return GeminiAssistantUiState(
        phase = when {
            !generating -> AssistantPhase.IDLE
            parts.isEmpty() -> AssistantPhase.THINKING
            else -> AssistantPhase.STREAMING
        },
        transcript = user?.toText()?.trim().orEmpty(),
        userMessageId = user?.id,
        reply = parts,
        pendingTools = pendingToolCalls,
        error = error,
    )
}

// An input can stream for many frames before execution; do not claim it is running yet.
internal fun GeminiAssistantUiState.currentOrbTool(): UIMessagePart.Tool? {
    // THINKING with a retained reply is the pre-admission phase of a new voice turn.
    if (phase == AssistantPhase.THINKING && voicePhase == AssistantVoicePhase.THINKING_STREAMING) return null
    val calls = reply.filterIsInstance<UIMessagePart.Tool>()
    val current = calls.lastOrNull { it.startedAt != null && it.finishedAt == null && !it.isExecuted }
        ?: calls.lastOrNull()?.takeIf { it.isExecuted }
    // Never walk past a pending, denied or answered call to an earlier confirmation.
    return current?.takeIf {
        it.approvalState == ToolApprovalState.Auto || it.approvalState == ToolApprovalState.Approved
    }
}

internal fun UIMessagePart.Tool.orbProgressKind(result: ToolOutcome = outcome()) = when {
    !isExecuted -> OrbReplyDigest.Kind.RUNNING
    result.succeeded -> OrbReplyDigest.Kind.DONE
    else -> OrbReplyDigest.Kind.ERROR
}

internal fun List<UIMessagePart>.assistantReplyParts() = flatMap { part ->
    when (part) {
        is UIMessagePart.Text, is UIMessagePart.Image, is UIMessagePart.ServerTool -> listOf(part)
        is UIMessagePart.Tool -> listOf(part) + part.output.filterIsInstance<UIMessagePart.Image>()
        else -> emptyList()
    }
}