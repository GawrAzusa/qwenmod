package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlin.uuid.Uuid

data class VoiceOverlaySessionState(
    val sessionToken: Any,
    val conversationId: Uuid? = null,
    val minimized: Boolean = false,
)

data class VoiceCoordinatorState(
    val activeSession: VoiceOverlaySessionState? = null,
    val claimEpochs: Map<Uuid, Long> = emptyMap(),
    val captureHideCount: Int = 0,
) {
    val capturingOverlayScreen: Boolean get() = captureHideCount > 0

    // Preserve claims across hide: a StateFlow collector may never observe the bound session.
    internal fun claim(session: VoiceOverlaySessionState): VoiceCoordinatorState {
        val id = session.conversationId ?: return copy(activeSession = session)
        val epoch = (claimEpochs[id] ?: 0L) + 1L
        return copy(activeSession = session, claimEpochs = claimEpochs + (id to epoch))
    }
}

/** Coordinates native voice overlay ownership with FloatingX. Use a fresh Any() token per session. */
class AssistantOverlayCoordinator {
    private val _state = MutableStateFlow(VoiceCoordinatorState())
    val state: StateFlow<VoiceCoordinatorState> = _state.asStateFlow()

    fun onVoiceSessionShown(sessionToken: Any, conversationId: Uuid? = null, minimized: Boolean = false) {
        _state.update { it.claim(VoiceOverlaySessionState(sessionToken, conversationId, minimized)) }
    }

    fun onVoiceSessionConversationBound(sessionToken: Any, conversationId: Uuid) {
        _state.update { state ->
            val session = state.activeSession
            if (session?.sessionToken === sessionToken) state.claim(session.copy(conversationId = conversationId))
            else state
        }
    }

    fun onVoiceSessionMinimizedChanged(sessionToken: Any, minimized: Boolean) {
        _state.update { state ->
            val session = state.activeSession
            if (session?.sessionToken === sessionToken) state.copy(activeSession = session.copy(minimized = minimized))
            else state
        }
    }

    fun onVoiceSessionHidden(sessionToken: Any) {
        _state.update { state ->
            if (state.activeSession?.sessionToken === sessionToken) state.copy(activeSession = null) else state
        }
    }

    internal fun screenHidden(acting: StateFlow<Boolean>) = combine(
        state.map { it.capturingOverlayScreen }.distinctUntilChanged(), acting,
    ) { _, _ ->
        // The other owner may have acquired a lease before this collector drains a release.
        state.value.capturingOverlayScreen || acting.value
    }.distinctUntilChanged()

    internal suspend fun <T> withCaptureHidden(block: suspend () -> T): T {
        beginCaptureHide()
        return try {
            block()
        } finally {
            endCaptureHide()
        }
    }

    fun beginCaptureHide() = _state.update { it.copy(captureHideCount = it.captureHideCount + 1) }

    fun endCaptureHide() = _state.update {
        check(it.captureHideCount > 0) { "Unbalanced overlay capture" }
        it.copy(captureHideCount = it.captureHideCount - 1)
    }
}
