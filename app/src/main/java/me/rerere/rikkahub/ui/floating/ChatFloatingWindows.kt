package me.rerere.rikkahub.ui.floating

import android.Manifest
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets.Type
import android.view.WindowInsetsAnimation
import android.view.WindowManager
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.petterp.floatingx.compose.compose
import com.petterp.floatingx.core.FloatingX
import com.petterp.floatingx.core.FxControl
import com.petterp.floatingx.core.FxListener
import com.petterp.floatingx.core.animation.FxAnimations
import com.petterp.floatingx.core.gesture.FxChildPriority
import com.petterp.floatingx.core.gesture.FxDrag
import com.petterp.floatingx.core.gesture.FxGesture
import com.petterp.floatingx.core.layout.FxAdsorb
import com.petterp.floatingx.core.layout.FxGravity
import com.petterp.floatingx.core.storage.FxSpStorage
import com.petterp.floatingx.core.update
import com.petterp.floatingx.system.container.FxWindowContainer
import com.petterp.floatingx.system.permission.FxPermission
import com.petterp.floatingx.system.permission.FxPermissionStrategy
import com.petterp.floatingx.system.systemHost
import kotlin.math.roundToInt
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantScreenContextManager
import me.rerere.rikkahub.assistant.AssistantVoiceCoordinator
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import me.rerere.rikkahub.assistant.createAssistantCapture
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.GenerationPhase
import me.rerere.rikkahub.data.model.generationPhase
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.service.AssistantOverlayCoordinator
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ChatFloatingTracker
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.InboxState
import me.rerere.rikkahub.ui.assistant.AssistantDragPhysics
import me.rerere.rikkahub.ui.assistant.AssistantMode
import me.rerere.rikkahub.ui.assistant.assistantReplyParts
import me.rerere.rikkahub.ui.assistant.rememberAssistantDrag
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import okhttp3.OkHttpClient
import org.koin.compose.koinInject

private const val TAG = "ChatFloatingWindows"
private const val BUBBLE_TAG = "chat_floating_bubble"
private const val PANEL_TAG = "chat_floating_panel"

/** Both FloatingX hosts render the same conversation; only the panel accepts focus. */
class ChatFloatingWindows(
    private val context: Application,
    private val appScope: AppScope,
    private val tracker: ChatFloatingTracker,
    private val coordinator: AssistantOverlayCoordinator,
    private val phoneUseManager: PhoneUseManager,
    lazyChatService: Lazy<ChatService>,
) {
    private val chatService by lazyChatService
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var bubble: FxControl? = null
    private var panel: FxControl? = null

    // 悬浮窗显示期间一直汇总，气泡和面板切换时直接拿到当前状态，不会先空一帧
    private val uiState: StateFlow<FloatingChatUiState?> = tracker.window
        .map { it?.conversationId }
        .distinctUntilChanged()
        .flatMapLatest { id -> if (id == null) flowOf(null) else chatState(id) }
        .stateIn(appScope, SharingStarted.Eagerly, null)

    // 悬浮窗的 Context 不是 Activity，默认的 UriHandler 打开链接时缺少 NEW_TASK 会崩溃
    private val uriHandler = object : UriHandler {
        override fun openUri(uri: String) {
            val intent = Intent(Intent.ACTION_VIEW, uri.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "openUri: no activity for $uri", e)
            }
        }
    }

    init {
        appScope.launch {
            tracker.window.map { it?.expanded }.distinctUntilChanged().collect(::render)
        }
        appScope.launch {
            coordinator.screenHidden(phoneUseManager.acting).collect { hidden ->
                // A capture also holds a Phone Use lease. Do not collapse the composer for that lease.
                if (hidden && phoneUseManager.acting.value && !coordinator.state.value.capturingOverlayScreen) {
                    tracker.collapse()
                }
                yieldScreen(hidden)
            }
        }
    }

    /**
     * Phone Use 截图或执行手势时让出屏幕：悬浮窗不能出现在截图里，也不能挡住落在它位置上的点击。
     * 不用 hide()，它带动画，每个动作都收起再弹出会一直闪；这里只让窗口透明并且不接收触摸。
     * 透明度要改窗口参数而不是 View：Android 12 起，触摸穿过不透明的悬浮窗落到别的应用上会被系统丢弃，
     * 系统看的是窗口的透明度。
     */
    private fun yieldScreen(yielding: Boolean) {
        listOfNotNull(bubble, panel).forEach { control ->
            val window = control.contentView?.windowContainer() ?: return@forEach
            window.windowParams.alpha = if (yielding) 0f else 1f
            window.setWindowTouchable(!yielding)
            // setWindowTouchable 在标志没变时不会提交，透明度单独提交一次
            if (window.isAttachedToWm) windowManager.updateViewLayout(window, window.windowParams)
        }
    }

    private suspend fun captureCurrentScreen(manager: AssistantScreenContextManager) {
        if (coordinator.state.value.capturingOverlayScreen || phoneUseManager.acting.value) return
        coordinator.withCaptureHidden {
            manager.retake { capture ->
                // Both hosts observe the same lease. Wait for layout and a committed frame.
                awaitFrame()
                awaitFrame()
                capture()
            }
        }
    }

    private fun chatState(id: Uuid): Flow<FloatingChatUiState> {
        // 只显示这一轮的错误。开始时间要用启动任务时记下的，等这里观察到任务再取会晚于快速失败时报的错
        val error = combine(chatService.errors, chatService.getGenerationStartedAtFlow(id)) { errors, since ->
            since?.let { errors.lastOrNull { it.conversationId == id && it.timestamp >= since } }
        }
        val conversation = combine(chatService.getConversationFlow(id), chatService.getReplyMessageIdFlow(id), ::Pair)
        return combine(
            conversation,
            chatService.getGenerationJobStateFlow(id).map { it != null },
            chatService.getProcessingStatusFlow(id),
            chatService.getInboxFlow(id),
            error,
        ) { (conversation, replyMessageId), generating, processingStatus, queue, error ->
            buildFloatingChatUiState(conversation, replyMessageId, generating, processingStatus, queue, error)
        }.flowOn(Dispatchers.Default)
    }

    private fun render(expanded: Boolean?) {
        // 后台弹不出权限申请页，没有权限就不显示
        if (expanded == null || !FxPermission.isGranted(context)) {
            bubble?.cancel()
            panel?.cancel()
            bubble = null
            panel = null
            return
        }
        val bubble = bubble ?: installBubble().also { bubble = it }
        if (expanded) {
            bubble.hide()
            val active = panel ?: installPanel().also { panel = it }
            active.show()
            active.contentView?.rootView?.requestApplyInsets()
        } else {
            panel?.hide()
            bubble.show()
        }
        if (coordinator.state.value.capturingOverlayScreen || phoneUseManager.acting.value) yieldScreen(true)
    }

    private fun installBubble(): FxControl = FloatingX.install(BUBBLE_TAG) {
        compose {
            WindowContent { state -> ChatFloatingBubble(state = state, onClick = tracker::expand) }
        }
        anchor(FxGravity.CENTER_END, dy = -dp(96f))
        margin(left = dp(8f), right = dp(8f))
        gesture(FxGesture(click = true, longPress = false, drag = FxDrag.IMMEDIATE, childPriority = FxChildPriority.PARENT))
        adsorb(FxAdsorb.horizontal())
        persist(FxSpStorage(context))
        animation(FxAnimations.scale())
        systemHost(context) {
            permission(FxPermissionStrategy.skip())
            // FloatingX already accounts for safe insets. A second WM fit changes the Y
            // origin when switching between CENTER during drag and TOP after snapping.
            layoutParams {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    it.setFitInsetsTypes(0)
                    it.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
        }
    }.also { control ->
        control.addListener(object : FxListener {
            override fun onClick(control: FxControl, view: View) = tracker.expand()
        })
    }

    private fun View.windowContainer() = generateSequence(parent) { it.parent }
        .filterIsInstance<FxWindowContainer>().firstOrNull()

    private fun initialPanelWidthPx(): Int {
        val metrics = context.resources.displayMetrics
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) displayInsets() else {
            PanelDisplayInsets(IntSize(metrics.widthPixels, metrics.heightPixels), IntRect.Zero, 0)
        }
        return display.layout(metrics.density).width
    }

    private fun installPanel(): FxControl = FloatingX.install(PANEL_TAG) {
        compose {
            WindowContent { state ->
                key(state.conversationId) { PanelContent(state) }
            }
        }
        // Compose arbitrates panel drags against scrolling and typing; do not also drag the WM root.
        anchor(FxGravity.BOTTOM_CENTER)
        safeArea = false
        gesture(FxGesture(click = false, longPress = false, drag = FxDrag.DISABLED, childPriority = FxChildPriority.CHILD))
        animation(FxAnimations.fade())
        systemHost(context) {
            permission(FxPermissionStrategy.skip())
            layoutParams {
                it.flags = it.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv() and
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv()
                // WRAP_CONTENT width lets ViewRootImpl try a narrower dialog measure spec first.
                it.width = initialPanelWidthPx()
                it.height = WindowManager.LayoutParams.WRAP_CONTENT
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    // Offsets are display-relative, so the system must not fit the frame a second time.
                    it.setFitInsetsTypes(0)
                    it.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    it.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                        WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
                } else {
                    // Legacy overlays have no reliable absolute IME inset. Let WM fit the visible frame.
                    it.flags = it.flags and WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS.inv() and
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN.inv()
                    it.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                        WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
                }
            }
            onBackPressed {
                tracker.collapse()
                true
            }
        }
    }

    // 窗口隐藏时生命周期退回 STARTED，只在显示时订阅，流式输出不会让隐藏的窗口跟着重组
    @Composable
    private fun WindowContent(content: @Composable (FloatingChatUiState) -> Unit) {
        val state by uiState.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        // 悬浮窗只在应用退到后台时显示，这时 Activity 上的常亮标志已经失效，Phone Use 操作别的应用时屏幕会按时熄灭。
        // 生成期间改由显示着的悬浮窗保持亮屏。隐藏的窗口是 GONE，它的标志不起作用；手动按电源键锁屏不受影响
        val view = LocalView.current
        val generating = state?.generating == true
        DisposableEffect(view, generating) {
            view.keepScreenOn = generating
            onDispose { view.keepScreenOn = false }
        }
        RikkahubTheme {
            CompositionLocalProvider(LocalUriHandler provides uriHandler) {
                state?.let { content(it) }
            }
        }
    }

    private fun microphoneGranted() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    private fun promptForMicrophone() {
        Toast.makeText(context, R.string.assistant_wake_mic_permission, Toast.LENGTH_LONG).show()
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "App permissions unavailable", e)
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot launch app permissions", e)
        }
    }

    @Composable
    private fun PanelContent(state: FloatingChatUiState) {
        val id = state.conversationId
        val window by tracker.window.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        val manager = koinInject<AssistantScreenContextManager>()
        val scope = rememberCoroutineScope()
        val settings = koinInject<SettingsStore>()
        val client = koinInject<OkHttpClient>()
        val mic = remember(id, manager) {
            FloatingVoiceInput(::microphoneGranted, ::promptForMicrophone) {
                AssistantVoiceCoordinator(
                    scope = scope,
                    strings = context::getString,
                    hasPermission = ::microphoneGranted,
                    acquireMicrophoneHost = { onLost -> FloatingDictationActivity.acquire(context, onLost) },
                    createCapture = { createAssistantCapture(context, settings, client) },
                    screenContextSupplier = { manager.attachedScreen.value?.let { manager.singleScreenPayload() } },
                    send = { parts ->
                        chatService.enqueueFloatingMessage(id, parts)
                        null // A queued follow-up belongs to the inbox, never to the recorder.
                    },
                    noSpeechTimeoutMs = 10_000,
                )
            }
        }
        // FloatingX retains a hidden composition at STARTED. Do not wait for disposal to stop audio.
        LaunchedEffect(mic) {
            combine(tracker.window, coordinator.screenHidden(phoneUseManager.acting)) { current, hidden ->
                current?.conversationId == id && current.expanded && !hidden
            }.collect { visible -> if (!visible) mic.close() }
        }
        DisposableEffect(mic) {
            onDispose {
                mic.close()
                manager.clear()
            }
        }
        val voice = mic.voice
        val phase = voice?.voicePhase?.collectAsStateWithLifecycle()?.value ?: AssistantVoicePhase.IDLE
        val attached by manager.attachedScreen.collectAsStateWithLifecycle()
        val status by manager.status.collectAsStateWithLifecycle()
        val density = LocalDensity.current
        val view = LocalView.current
        val layout = rememberPanelLayout()
        var dragged by remember(id) { mutableStateOf<IntOffset?>(null) }
        var panelHeight by remember { mutableStateOf(0) }
        val drag = rememberAssistantDrag(
            availableHeight = with(density) { layout.maxHeight.toDp() },
            position = { size -> layout.position(dragged, size.height) },
            onMove = { point, size -> dragged = layout.position(point, size.height) },
        )
        val offsets = layout.offsets(dragged, panelHeight)
        LaunchedEffect(view, layout.width, offsets) {
            val container = view.windowContainer()
            if (container != null && container.windowParams.width != layout.width) {
                container.windowParams.width = layout.width
                if (container.isAttachedToWm) windowManager.updateViewLayout(container, container.windowParams)
            }
            // BOTTOM_CENTER resolves to center + dx, bottom - height - dy. Both offsets are px.
            panel?.update {
                anchor(FxGravity.BOTTOM_CENTER, dx = offsets.x, dy = offsets.y)
            }
        }
        with(density) {
            ChatFloatingPanel(
                state = state,
                modifier = Modifier.fillMaxWidth().onSizeChanged { panelHeight = it.height }.then(drag),
                maxHeight = layout.maxHeight.toDp(),
                keyboardOpen = layout.keyboardOpen,
                autoFocusRequestId = window?.takeIf { it.conversationId == id }?.focusRequestId ?: 0L,
                onCollapse = tracker::collapse,
                onDismiss = tracker::dismiss,
                onOpenConversation = { openConversation(id) },
                onToolApproval = { toolCallId, approved -> chatService.handleToolApproval(id, toolCallId, approved) },
                onStop = { appScope.launch { chatService.stopGeneration(id) } },
                onSend = { text -> manager.sendFloatingReply(text) { chatService.enqueueFloatingMessage(id, it) } },
                onTextOnly = { text -> manager.sendFloatingTextOnly(text) { chatService.enqueueFloatingMessage(id, it) } },
                onMicClick = {
                    val current = tracker.window.value
                    if (current?.conversationId == id && current.expanded &&
                        !coordinator.state.value.capturingOverlayScreen && !phoneUseManager.acting.value
                    ) mic.tap()
                },
                onCancelListeningForTyping = mic::cancel,
                voicePhase = phase,
                audioLevel = voice?.audioLevel?.collectAsStateWithLifecycle()?.value ?: 0f,
                partialTranscript = voice?.partialTranscript?.collectAsStateWithLifecycle()?.value.orEmpty(),
                voiceError = voice?.errorMessage?.collectAsStateWithLifecycle()?.value,
                onResumeQueue = { chatService.resumeInbox(id) },
                onCaptureScreen = { scope.launch { captureCurrentScreen(manager) } },
                attachedScreen = attached, captureStatus = status, onRemoveScreen = manager::clear,
            )
        }
    }

    @Composable
    private fun rememberPanelLayout(): FloatingPanelLayout {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return rememberDisplayPanelLayout()
        val configuration = LocalConfiguration.current
        val density = LocalDensity.current
        val ime = WindowInsets.ime.getBottom(density)
        val view = LocalView.current
        val display = view.resources.displayMetrics
        var frame by remember(view, configuration) { mutableStateOf(IntSize(display.widthPixels, display.heightPixels)) }
        DisposableEffect(view, configuration) {
            val bounds = Rect()
            val listener = ViewTreeObserver.OnGlobalLayoutListener {
                view.getWindowVisibleDisplayFrame(bounds)
                if (!bounds.isEmpty) frame = IntSize(bounds.width(), bounds.height())
            }
            view.viewTreeObserver.addOnGlobalLayoutListener(listener)
            onDispose { view.viewTreeObserver.removeOnGlobalLayoutListener(listener) }
        }
        return floatingPanelLayout(frame, IntRect.Zero, ime, density.density, resized = true)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun displayInsets(): PanelDisplayInsets {
        val metrics = windowManager.currentWindowMetrics
        val bounds = metrics.bounds
        val insets = metrics.windowInsets
        val bars = insets.getInsets(Type.systemBars() or Type.displayCutout())
        return PanelDisplayInsets(
            IntSize(bounds.width(), bounds.height()),
            IntRect(bars.left, bars.top, bars.right, bars.bottom),
            insets.getInsets(Type.ime()).bottom,
        )
    }

    @RequiresApi(Build.VERSION_CODES.R)
    @Composable
    private fun rememberDisplayPanelLayout(): FloatingPanelLayout {
        val root = LocalView.current.rootView
        val configuration = LocalConfiguration.current
        val density = LocalDensity.current.density
        var display by remember(root, configuration, density) { mutableStateOf(displayInsets()) }
        DisposableEffect(root, configuration, density) {
            // InsetsState intersects the IME with this moving window. Once lifted, local overlap
            // can be zero even with a visible keyboard. Use dispatch only as a change signal;
            // animate between display-wide endpoints, never add the previous lift to local insets.
            var running: WindowInsetsAnimation? = null
            var start = display.imeBottom
            var target = display
            root.setOnApplyWindowInsetsListener { view, insets ->
                target = displayInsets()
                if (running == null) display = target
                view.onApplyWindowInsets(insets)
            }
            root.setWindowInsetsAnimationCallback(object : WindowInsetsAnimation.Callback(WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onPrepare(animation: WindowInsetsAnimation) {
                    if (animation.typeMask and Type.ime() == 0) return
                    running = animation
                    start = display.imeBottom
                }

                override fun onProgress(
                    insets: android.view.WindowInsets,
                    runningAnimations: MutableList<WindowInsetsAnimation>,
                ): android.view.WindowInsets {
                    val current = running
                    if (current != null && current in runningAnimations) {
                        display = target.animatedFrom(start, current.interpolatedFraction)
                    }
                    return insets
                }

                override fun onEnd(animation: WindowInsetsAnimation) {
                    if (running !== animation) return
                    running = null
                    display = displayInsets()
                }
            })
            root.requestApplyInsets()
            onDispose {
                root.setWindowInsetsAnimationCallback(null)
                root.setOnApplyWindowInsetsListener(null)
            }
        }
        return display.layout(density)
    }

    private fun openConversation(conversationId: Uuid) {
        // 有悬浮窗权限的应用允许从后台启动 Activity
        context.startActivity(
            conversationIntent(context, conversationId.toString()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun dp(value: Float): Float = value * context.resources.displayMetrics.density
}

/** A recorder has no lifecycle until an explicit, authorized tap in this panel. */
internal class FloatingVoiceInput(
    private val granted: () -> Boolean,
    private val prompt: () -> Unit,
    private val create: () -> AssistantVoiceCoordinator,
) {
    var voice by mutableStateOf<AssistantVoiceCoordinator?>(null)
        private set

    fun tap() {
        if (!granted()) {
            close()
            prompt()
            return
        }
        val active = voice ?: create().also { voice = it }
        when (active.voicePhase.value) {
            AssistantVoicePhase.LISTENING -> active.stopListeningAndSendNow()
            AssistantVoicePhase.IDLE, AssistantVoicePhase.ERROR -> active.startListening()
            else -> active.cancelListening()
        }
    }

    fun cancel() { voice?.cancelListening() }

    fun close() {
        voice?.close()
        voice = null
    }
}

internal data class PanelDisplayInsets(val size: IntSize, val bars: IntRect, val imeBottom: Int) {
    fun layout(density: Float) = floatingPanelLayout(size, bars, imeBottom, density)

    fun animatedFrom(start: Int, fraction: Float) = copy(
        imeBottom = (start + (imeBottom - start) * fraction.coerceIn(0f, 1f)).roundToInt(),
    )
}

internal data class FloatingPanelLayout(
    val width: Int,
    val space: AssistantDragPhysics,
    val keyboardOpen: Boolean,
) {
    val maxHeight get() = space.height
    val horizontalShiftPx get() = (space.bars.left - space.bars.right) / 2f
    val bottomOffsetPx get() = space.bars.bottom

    fun position(dragged: IntOffset?, height: Int): IntOffset {
        val size = IntSize(width, height)
        return if (dragged == null) space.bottomCenter(size) else space.clamp(dragged, size)
    }

    // A taller reply or an IME may temporarily clip the preferred top. Never write that
    // projection back into the user's drag position during a layout/insets update.
    fun offsets(dragged: IntOffset?, height: Int): Offset {
        val delta = position(dragged, height) - space.bottomCenter(IntSize(width, height))
        return Offset(horizontalShiftPx + delta.x, (bottomOffsetPx - delta.y).toFloat())
    }
}

/** A resized frame already excludes the keyboard; only the clearance belongs inside it. */
internal fun floatingPanelLayout(
    window: IntSize,
    bars: IntRect,
    imeBottom: Int,
    density: Float,
    resized: Boolean = false,
): FloatingPanelLayout {
    val space = AssistantDragPhysics.fromInsets(window, bars, imeBottom, density)
    val consumed = if (resized) maxOf(bars.bottom, imeBottom) else 0
    val bottom = space.bars.bottom - consumed
    return FloatingPanelLayout(
        width = space.surfaceWidth(AssistantMode.EXPANDED_CARD, density),
        space = if (resized) space.copy(bars = space.bars.copy(bottom = bottom), imeBottom = 0) else space,
        keyboardOpen = imeBottom > bars.bottom,
    )
}

internal fun AssistantScreenContextManager.sendFloatingTextOnly(text: String, enqueue: (List<UIMessagePart>) -> Unit) {
    clear()
    if (text.isNotBlank()) enqueue(listOf(UIMessagePart.Text(text)))
}

internal fun AssistantScreenContextManager.sendFloatingReply(text: String, enqueue: (List<UIMessagePart>) -> Unit) {
    val screen = if (attachedScreen.value != null) singleScreenPayload() else null
    val parts = listOfNotNull(screen?.part, text.takeIf { it.isNotBlank() }?.let { UIMessagePart.Text(it) })
    if (parts.isEmpty()) return
    enqueue(parts)
    if (screen != null) screen.commit() else clear()
}

/** [replyMessageId] 是本轮正在写的助手消息，这一轮还没有输出时为空 */
internal fun buildFloatingChatUiState(
    conversation: Conversation,
    replyMessageId: Uuid?,
    generating: Boolean,
    processingStatus: String?,
    queue: InboxState,
    error: ChatError?,
): FloatingChatUiState {
    // 不看末尾也不看节点选中的分支：重新生成较早的消息时，后面的节点还在，用户也可能切回了旧回复
    val reply = replyMessageId?.let { id ->
        conversation.messageNodes.firstNotNullOfOrNull { node -> node.messages.firstOrNull { it.id == id } }
    }
    val text = reply?.parts?.filterIsInstance<UIMessagePart.Text>()?.lastOrNull()?.text?.trim().orEmpty()
    val reasoning = reply?.parts?.filterIsInstance<UIMessagePart.Reasoning>()?.lastOrNull()?.reasoning?.trim().orEmpty()
    return FloatingChatUiState(
        conversationId = conversation.id,
        title = conversation.title,
        generating = generating,
        processingStatus = processingStatus,
        phase = reply?.generationPhase() ?: GenerationPhase.Waiting,
        hasReply = reply != null,
        // 还没写正文时显示思考内容。按 Markdown 渲染，不能截断，切在代码块中间后面会整段错乱
        preview = text.ifEmpty { reasoning },
        previewIsReasoning = text.isEmpty(),
        images = reply?.parts?.assistantReplyParts()?.filterIsInstance<UIMessagePart.Image>()?.map { it.url }.orEmpty(),
        // 和 ChatService 判断是否在等审批用同一个条件，否则快速回复会被审批挡住却看不到原因
        pendingTools = conversation.pendingToolCalls,
        queuedCount = queue.items.size,
        queuePaused = queue.paused,
        error = error,
    )
}
