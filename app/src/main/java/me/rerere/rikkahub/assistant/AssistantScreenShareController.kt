package me.rerere.rikkahub.assistant

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.companion.CompanionDanmakuPermissionActivity
import me.rerere.rikkahub.companion.CompanionDanmakuService
import me.rerere.rikkahub.data.files.FilesManager
import kotlin.uuid.Uuid

/** Borrowed preview bytes. They are wiped on replacement or stop; do not retain them. */
class SharedScreenFrame internal constructor(val jpeg: ByteArray)

/** Control calls run on the session main thread. The projection worker only publishes JPEGs. */
class AssistantScreenShareController internal constructor(
    private val store: ScreenStore,
    private val readerDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val requestConsent: (String) -> Unit,
) {
    constructor(context: Context, filesManager: FilesManager) : this(ScreenStore(filesManager), requestConsent = { id ->
        context.startActivity(
            Intent(context, CompanionDanmakuPermissionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(AssistantShareConsent.REQUEST_ID, id),
        )
    })

    private val sharing = MutableStateFlow(false)
    val isSharing = sharing.asStateFlow()
    private val frame = MutableStateFlow<SharedScreenFrame?>(null)
    val latestFrame = frame.asStateFlow()
    private val error = MutableStateFlow<Int?>(null)
    val errorResource = error.asStateFlow()
    private var active: Session? = null

    @MainThread
    fun startSharing() {
        if (sharing.value || AssistantShareConsent.pendingFor(this)) return
        error.value = null
        val request = AssistantShareConsent.reserve(this) ?: return failed(R.string.assistant_wake_share_busy)
        try {
            requestConsent(request)
        } catch (_: Exception) {
            AssistantShareConsent.reject(request, R.string.assistant_wake_share_prompt_failed)
        }
    }

    internal fun failed(@StringRes message: Int) { error.value = message }

    @Synchronized
    internal fun beginSession(
        drain: () -> Unit = {},
        readFrame: () -> ByteArray?,
        release: () -> Unit,
    ): Session {
        check(active == null)
        val session = Session(drain, readFrame, release)
        active = session
        sharing.value = true
        return session
    }

    internal inner class Session(
        private val drain: () -> Unit,
        private val readFrame: () -> ByteArray?,
        val release: () -> Unit,
    ) {
        private val readerMutex = Mutex()

        fun isCurrent() = synchronized(this@AssistantScreenShareController) { active === this }

        // The periodic worker already runs on Dispatchers.Default.
        suspend fun sample() = readerMutex.withLock {
            if (isCurrent()) readFrame()?.let(::publish)
        }

        private suspend fun readHiddenFrame(): ByteArray? = withTimeoutOrNull(240) {
            while (isCurrent()) {
                val jpeg = readFrame()
                if (jpeg != null && jpeg.isNotEmpty()) return@withTimeoutOrNull jpeg
                delay(16)
            }
            null
        }

        suspend fun copyForTurn(withOverlayHidden: HideAssistantOverlay): ByteArray? = readerMutex.withLock {
            if (!isCurrent()) return null
            // Drain BEFORE changing alpha: on a static screen the hide may produce just one frame.
            drain()
            var fresh: ByteArray? = null
            try {
                withOverlayHidden {
                    // The host has awaited two display frames. Allow projection to finish compositing.
                    delay(40)
                    withContext(readerDispatcher) {
                        val jpeg = readHiddenFrame() ?: return@withContext
                        // Copy the hidden read, never the preview. publish may wipe a duplicate.
                        fresh = jpeg.copyOf()
                        publish(jpeg)
                    }
                    null
                }
                if (!isCurrent()) return null
                fresh.also { fresh = null }
            } finally {
                // A stop or cancellation during overlay restoration revokes the unclaimed copy.
                fresh?.fill(0)
            }
        }

        fun publish(jpeg: ByteArray) = synchronized(this@AssistantScreenShareController) {
            val old = frame.value?.jpeg
            if (active !== this || jpeg.isEmpty() || jpeg.contentEquals(old)) {
                if (jpeg !== old) jpeg.fill(0)
            } else {
                frame.value = SharedScreenFrame(jpeg)
                old?.fill(0)
            }
        }

        fun ended() = synchronized(this@AssistantScreenShareController) {
            if (active === this) reset()
        }
    }

    private fun reset() {
        active = null
        frame.value?.jpeg?.fill(0)
        frame.value = null
        sharing.value = false
    }

    @MainThread
    fun stopSharing() {
        AssistantShareConsent.cancel(this)
        val session = synchronized(this) { active.also { reset() } }
        session?.release?.invoke()
    }

    suspend fun providePayloadForTurn(withOverlayHidden: HideAssistantOverlay): ScreenTurnResult? {
        val session = synchronized(this) { active } ?: return null
        val copy = session.copyForTurn(withOverlayHidden)
            ?: return if (session.isCurrent()) ScreenTurnResult.Stalled else null
        return try {
            currentCoroutineContext().ensureActive()
            if (!session.isCurrent()) return null
            val uri = store.persist(copy, session::isCurrent) ?: return null
            AssistantScreenPayload(UIMessagePart.Image(uri), rollback = { store.delete(uri) })
        } finally {
            copy.fill(0)
        }
    }
}

/** Main-thread, one-shot rendezvous across the non-exported activity/service. Never store consent data. */
internal object AssistantShareConsent {
    const val REQUEST_ID = "assistant_share_id"
    const val START = "me.rerere.rikkahub.action.START_ASSISTANT_SCREEN_SHARE"
    const val STOP = "me.rerere.rikkahub.action.STOP_ASSISTANT_SCREEN_SHARE"
    private var pending: Pair<String, AssistantScreenShareController>? = null

    fun reserve(owner: AssistantScreenShareController): String? {
        if (pending != null || CompanionDanmakuService.isRunning) return null
        val id = Uuid.random().toString()
        pending = id to owner
        return id
    }

    fun pendingFor(owner: AssistantScreenShareController) = pending?.second === owner
    fun cancel(owner: AssistantScreenShareController) { if (pendingFor(owner)) pending = null }
    fun matches(id: String) = pending?.first == id

    fun take(id: String?): AssistantScreenShareController? {
        if (id == null || !matches(id)) return null
        return pending?.second.also { pending = null }
    }

    fun reject(id: String, @StringRes reason: Int) { take(id)?.failed(reason) }

    fun result(context: Context, id: String, code: Int, data: Intent?) {
        if (!matches(id)) return
        if (code != Activity.RESULT_OK || data == null) return reject(id, R.string.assistant_wake_share_denied)
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CompanionDanmakuService::class.java).setAction(START)
                    .putExtra(REQUEST_ID, id).putExtra(CompanionDanmakuService.EXTRA_RESULT_DATA, data),
            )
        } catch (_: Exception) {
            reject(id, R.string.assistant_wake_share_start_failed)
        }
    }

    fun notification(context: Context, channel: String, id: String) = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_stat_rikkahub)
        .setContentTitle(context.getString(R.string.assistant_wake_share_title))
        .setContentText(context.getString(R.string.assistant_wake_share_detail))
        .setOngoing(true)
        .setSilent(true)
        .addAction(
            0, context.getString(R.string.assistant_overlay_stop_share),
            PendingIntent.getService(
                context, 13,
                Intent(context, CompanionDanmakuService::class.java).setAction(STOP).putExtra(REQUEST_ID, id),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        ).build()
}
