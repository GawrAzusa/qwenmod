package me.rerere.rikkahub.service

import android.app.Activity
import android.app.Application
import android.os.Bundle
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.companion.CompanionDanmakuPermissionActivity
import me.rerere.rikkahub.data.ai.tools.local.PHONE_USE_TOOL_NAME
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.ui.floating.FloatingDictationActivity
import kotlin.uuid.Uuid
import java.util.concurrent.atomic.AtomicLong

/** A consent prompt or the dictation host must not dismiss its own FloatingX composer. */
internal class FloatingUiLifecycle(private val foreground: (Boolean) -> Unit) : Application.ActivityLifecycleCallbacks {
    private var started = 0

    internal fun update(type: Class<out Activity>, starting: Boolean, changingConfig: Boolean = false) {
        if (type == FloatingDictationActivity::class.java || type == CompanionDanmakuPermissionActivity::class.java) return
        if (starting) {
            if (++started == 1) foreground(true)
        } else if (--started == 0 && !changingConfig) {
            foreground(false)
        }
    }

    override fun onActivityStarted(activity: Activity) = update(activity.javaClass, starting = true)
    override fun onActivityStopped(activity: Activity) = update(activity.javaClass, false, activity.isChangingConfigurations)
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

/** 悬浮窗要显示的会话，[expanded] 为 true 时展开成面板；[focusRequestId] 非 0 时本次展开自动拉起输入法（每次唤起用新 id，保证同会话再次唤起也能触发） */
data class FloatingChatWindow(
    val conversationId: Uuid,
    val expanded: Boolean,
    val focusRequestId: Long = 0,
    internal val claimEpoch: Long = 0,
)

/**
 * 决定后台悬浮窗显示哪个会话、是否展开，不涉及窗口本身。
 *
 * 只在开关打开、应用在后台时工作：切到后台时正在生成的会话，以及之后开始生成的会话成为目标；
 * 生成结束后继续显示，方便直接回复推进，用户关掉后等下一个开始生成的会话。
 * 用了 Phone Use 的一轮结束时自动展开成面板。
 * 回到前台时全部重置，在应用里看着生成完的会话，切到后台不会再弹出来。
 */
class ChatFloatingTracker(
    application: Application,
    appScope: AppScope,
    lazyChatService: Lazy<ChatService>,
    settingsStore: SettingsStore,
    private val overlayCoordinator: AssistantOverlayCoordinator = AssistantOverlayCoordinator(),
) {
    // 只在后台用到，进程启动时不急着创建 ChatService
    private val chatService by lazyChatService

    // 启动时当作在前台：没有界面时启动的进程也没有用户在等的生成
    private val isForeground = MutableStateFlow(true)
    private val actions = MutableSharedFlow<Action>(extraBufferCapacity = 8)

    // r18.6: 组合键手动唤起的小窗。优先于后台生成状态，收起/关闭只影响这一路
    private val manual = MutableStateFlow<FloatingChatWindow?>(null)
    private val focusRequestCounter = AtomicLong(0)

    private val enabledFlow = settingsStore.settingsFlow
        .map { it.displaySetting.enableFloatingChatWindow }
        .distinctUntilChanged()

    private val backgroundActive = combine(enabledFlow, isForeground) { enabled, foreground ->
        enabled && !foreground
    }.distinctUntilChanged()

    // After the first voice claim, keep observing job drains in the foreground. Restarting the
    // reducer with empty epochs on every background transition would re-claim independent jobs.
    private val backgroundWindow = combine(backgroundActive, overlayCoordinator.state) { active, state ->
        active || state.claimEpochs.isNotEmpty()
    }.distinctUntilChanged().flatMapLatest { observe ->
        if (!observe) flowOf(null) else trackJobs(
            chatService.getFloatingTrackableJobs(), actions, overlayCoordinator.state,
            backgroundActive, ::usedPhoneUse,
        )
    }

    val window: StateFlow<FloatingChatWindow?> = coordinatedWindow(
        enabledFlow, backgroundWindow, manual, overlayCoordinator.state,
    ).stateIn(appScope, SharingStarted.Eagerly, null)

    init {
        application.registerActivityLifecycleCallbacks(FloatingUiLifecycle { foreground ->
            isForeground.value = foreground
            if (foreground) manual.value = null
        })
        // 持有目标会话的引用，悬浮窗显示期间会话不会因为没有页面打开而被回收；换会话或不再显示时释放
        appScope.launch {
            window.map { it?.conversationId }.distinctUntilChanged().collectLatest { id ->
                if (id == null) return@collectLatest
                chatService.addConversationReference(id)
                try {
                    awaitCancellation()
                } finally {
                    chatService.removeConversationReference(id)
                }
            }
        }
    }

    /** r18.6: 主动弹出手动小窗，直接展开到指定会话；r18.7: 展开后自动拉起输入法 */
    fun wake(conversationId: Uuid) {
        val voice = overlayCoordinator.state.value
        if (voice.activeSession.blocks(conversationId)) return
        manual.value = FloatingChatWindow(
            conversationId,
            claimEpoch = voice.claimEpochs[conversationId] ?: 0L,
            expanded = true,
            focusRequestId = focusRequestCounter.incrementAndGet(),
        )
    }

    fun expand() {
        val current = manual.value
        if (current != null) {
            manual.value = current.copy(
                expanded = true,
                focusRequestId = focusRequestCounter.incrementAndGet(),
            )
        } else {
            actions.tryEmit(Action.ExpandFocus(focusRequestCounter.incrementAndGet()))
        }
    }

    fun collapse() {
        val current = manual.value
        if (current != null) {
            manual.value = current.copy(expanded = false, focusRequestId = 0)
        } else {
            actions.tryEmit(Action.Collapse)
        }
    }

    /** 关掉悬浮窗，等下一个开始生成的会话 */
    fun dismiss() {
        val current = manual.value
        if (current != null) {
            manual.value = null
        } else {
            actions.tryEmit(Action.Dismiss)
        }
    }

    internal companion object {
        private fun VoiceOverlaySessionState?.blocks(id: Uuid): Boolean =
            this != null && (!minimized || conversationId == null || conversationId == id)

        fun coordinatedWindow(
            enabled: Flow<Boolean>,
            background: Flow<FloatingChatWindow?>,
            manual: MutableStateFlow<FloatingChatWindow?>,
            voice: StateFlow<VoiceCoordinatorState>,
        ): Flow<FloatingChatWindow?> = combine(enabled, background, manual, voice) { active, bg, panel, state ->
            // The visibility collector can run before the job reducer. Never publish its stale target,
            // even for one frame between a conflated bind+hide and the reducer consuming the claim.
            fun blocked(window: FloatingChatWindow) = state.activeSession.blocks(window.conversationId) ||
                window.claimEpoch < (state.claimEpochs[window.conversationId] ?: 0L)
            val visiblePanel = panel?.takeUnless(::blocked)
            if (panel != null && visiblePanel == null) manual.compareAndSet(panel, null)
            if (!active) null else visiblePanel ?: bg?.takeUnless(::blocked)
        }.distinctUntilChanged()

        fun trackJobs(
            jobs: Flow<Map<Uuid, Any>>,
            actions: Flow<Action>,
            voice: StateFlow<VoiceCoordinatorState>,
            backgroundActive: Flow<Boolean> = flowOf(true),
            expandWhenFinished: (Uuid) -> Boolean,
        ): Flow<FloatingChatWindow?> {
            val changes = combine(jobs, voice, backgroundActive) { running, state, active ->
                Action.JobsChanged(running, state.activeSession?.conversationId, state.claimEpochs, active)
            }
            return merge(changes, actions)
                .scan(TrackingState()) { state, action -> state.reduce(action, expandWhenFinished) }
                .map { it.window }
        }
    }

    // 生成结束时本轮的回复还留着，下一轮开始才清掉
    private fun usedPhoneUse(conversationId: Uuid): Boolean {
        val replyId = chatService.getReplyMessageIdFlow(conversationId).value ?: return false
        return chatService.getConversationFlow(conversationId).value.messageNodes.any { node ->
            node.messages.any { message ->
                message.id == replyId && message.getTools().any { it.toolName == PHONE_USE_TOOL_NAME }
            }
        }
    }

    internal sealed interface Action {
        data class JobsChanged(
            val running: Map<Uuid, Any>,
            val activeVoiceId: Uuid? = null,
            val claimEpochs: Map<Uuid, Long> = emptyMap(),
            val backgroundActive: Boolean = true,
        ) : Action
        data class ExpandFocus(val focusRequestId: Long) : Action
        data object Collapse : Action
        data object Dismiss : Action
    }

    // 状态转移是纯函数，单测直接覆盖
    internal data class TrackingState(
        val running: Map<Uuid, Any> = emptyMap(),
        val seenClaimEpochs: Map<Uuid, Long> = emptyMap(),
        val suppressedJobs: Map<Uuid, Any> = emptyMap(),
        val pendingVoiceId: Uuid? = null,
        val target: Uuid? = null,
        val expanded: Boolean = false,
        val focusRequestId: Long = 0,
    ) {
        val window: FloatingChatWindow?
            get() = target?.let { FloatingChatWindow(it, expanded, focusRequestId, seenClaimEpochs[it] ?: 0L) }

        /**
         * [expandWhenFinished] 决定目标会话这一轮结束时要不要自动展开面板。
         * Phone Use 的轮次停下来（做完、出错、等审批或等回答）时用户正看着别的应用，结果或要处理的事直接展开给他看；
         * 普通聊天不展开，切出去做别的事时不被打断。
         */
        fun reduce(action: Action, expandWhenFinished: (Uuid) -> Boolean = { false }): TrackingState = when (action) {
            is Action.JobsChanged -> {
                val newlyClaimed = if (action.claimEpochs === seenClaimEpochs) emptySet() else {
                    action.claimEpochs.filter { (id, epoch) -> epoch > (seenClaimEpochs[id] ?: 0L) }.keys
                }
                // The session excludes assistant-owned jobs and voice approvals. Also claim ordinary
                // work observed during a binding, including publications batched with hide.
                val activeClaims = newlyClaimed + setOfNotNull(action.activeVoiceId, pendingVoiceId)
                val nextSuppressed = action.running.filter { (id, job) ->
                    id in activeClaims || suppressedJobs[id] === job
                }
                val eligible = if (action.backgroundActive) action.running else emptyMap()
                // StateFlow may skip the empty slot between a draining job and its successor.
                val started = eligible.entries.lastOrNull { (id, job) ->
                    running[id] !== job && id !in nextSuppressed
                }?.key
                val retained = target?.takeUnless { !action.backgroundActive || it in nextSuppressed || it in activeClaims }
                val finished = retained?.takeIf { started == null && it in running && it !in action.running }
                val newTarget = started ?: retained
                val newExpanded = (retained != null && expanded) || (finished != null && expandWhenFinished(finished))
                copy(
                    running = eligible,
                    seenClaimEpochs = action.claimEpochs,
                    suppressedJobs = nextSuppressed,
                    pendingVoiceId = action.activeVoiceId?.takeIf {
                        it !in action.running && (it in newlyClaimed || it == pendingVoiceId)
                    },
                    target = newTarget,
                    expanded = newExpanded,
                    focusRequestId = if (newTarget != target || !newExpanded) 0 else focusRequestId,
                )
            }

            is Action.ExpandFocus -> copy(
                expanded = target != null,
                focusRequestId = if (target != null) action.focusRequestId else 0,
            )
            Action.Collapse -> copy(expanded = false, focusRequestId = 0)
            Action.Dismiss -> copy(target = null, expanded = false, focusRequestId = 0)
        }
    }
}