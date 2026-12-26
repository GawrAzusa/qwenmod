package me.rerere.rikkahub.ui.assistant

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.AssistantScreenContextManager
import me.rerere.rikkahub.assistant.AttachedScreenSnapshot
import kotlin.uuid.Uuid

/** Main-thread handoff. Only an opaque request id goes into the picker intent or saved state. */
object AssistantAttachmentBridge {
    enum class Mode { CAMERA, GALLERY, DOCUMENT }

    class Stash internal constructor(
        val conversationId: Uuid,
        val draft: String,
        val userAttachments: List<UIMessagePart>,
        val attachedScreen: AttachedScreenSnapshot?,
        val ttsEnabled: Boolean,
        val continuousVoiceEnabled: Boolean,
        // The manager owns the preview file and the consent state of a failed retake.
        internal val screenOwner: AssistantScreenContextManager?,
        internal val discardFiles: (List<UIMessagePart>) -> Unit,
    ) {
        internal var result: List<UIMessagePart> = emptyList()
        internal var error: String? = null
    }

    private class Request(val stash: Stash, var driver: GeminiAssistantSessionDriver?) {
        val id = Uuid.random().toString()
        var ready = false
    }

    private var request: Request? = null
    private val picking = MutableStateFlow(false)
    internal val isPicking = picking.asStateFlow()
    internal val readyId get() = request?.takeIf { it.ready }?.id

    internal fun begin(stash: Stash, driver: GeminiAssistantSessionDriver): String {
        check(request == null)
        val pending = Request(stash, driver)
        request = pending
        picking.value = true
        return pending.id
    }

    internal fun isPending(id: String) = request?.let { it.id == id && !it.ready } == true

    /** Transfer ownership only on a framework hide, never retain a dead session or its scope. */
    internal fun detach(driver: GeminiAssistantSessionDriver): Boolean {
        val pending = request?.takeIf { it.driver === driver } ?: return false
        pending.driver = null
        return true
    }

    internal fun complete(
        id: String,
        parts: List<UIMessagePart>,
        error: String?,
        resume: (String) -> Unit,
    ): Boolean {
        val pending = request?.takeIf { it.id == id && !it.ready } ?: return false
        val driver = pending.driver
        if (driver != null) {
            request = null
            driver.addUserAttachments(parts)
            driver.setAttachmentError(error)
        } else {
            pending.stash.result = parts
            pending.stash.error = error
            pending.ready = true
        }
        picking.value = false
        if (driver == null) resume(id)
        return true
    }

    internal fun peek(id: String): Stash? = request?.takeIf { it.id == id && it.ready }?.stash

    internal fun take(id: String): Stash? = peek(id)?.also { request = null }

    /** A new, unrelated wake supersedes the old picker, even if its activity returns later. */
    internal fun discard() {
        val old = request ?: return
        request = null
        picking.value = false
        if (old.driver == null) {
            old.stash.screenOwner?.clear()
            old.stash.discardFiles(old.stash.userAttachments + old.stash.result)
        }
    }
}
