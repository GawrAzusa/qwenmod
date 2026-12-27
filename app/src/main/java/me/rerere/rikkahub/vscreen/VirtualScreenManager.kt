package me.rerere.rikkahub.vscreen

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.BuildConfig
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

private const val TAG = "VirtualScreenManager"
private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
private const val REQUEST_CODE = 1001
private const val FRAME_INTERVAL_MS = 100L
// MOD r18.4: 预览窗隐藏且没有截图/输入需求时，仅低频排空 ImageReader（避免副屏生产者阻塞），
// 不再每 100ms 拷贝整帧/查询旋转；预览显示、输入后 1.5s 内、截图时自动回到 100ms。
private const val IDLE_FRAME_INTERVAL_MS = 1000L
private const val PREVIEW_SHORT_SIDE = 360
/** r41 #12: 帧线程保活间隔（虚拟屏约 1 分钟无事件会睡眠，在会话存活期间重置 idle 计时） */
private const val KEEP_AWAKE_INTERVAL_MS = 15_000L
private const val MSG_FRAME = 1
private const val MSG_KEEP_AWAKE = 2
private const val PREVIEW_BUFFER_COUNT = 3
// MOD r18.5: 上一次输入动作的截图回显有效期（毫秒）；本次截图后清除，避免旧标记误导模型
private const val ACTION_MARK_TTL_MS = 15_000L

data class VirtualScreenState(
    val installed: Boolean = false,
    val running: Boolean = false,
    val granted: Boolean = false,
    val bound: Boolean = false,
)

data class VirtualScreenSession(
    val displayId: Int,
    val reader: ImageReader,
    val width: Int,
    val height: Int,
    var launchedPackage: String? = null,
    /** r34.2 VF-8: 硬事件标记——launch 切走/切回或观察到窗口失焦后恢复时置 true，成功注入后清零 */
    var focusProbeDue: Boolean = false,
    /** r34.2 VF-8: 上一次观察到的窗口 active+focused 状态，用于识别窗口恢复事件 */
    var lastWindowActive: Boolean? = null,
)

/** r13: 预览帧带递增序号，复用同一个 Bitmap 时 StateFlow 也能正常发出每一次更新 */
data class VirtualScreenFrame(
    val bitmap: Bitmap,
    val seq: Long,
)

/** MOD r18.5: 虚拟屏截图结果，附带绘制在返回副本上的最近动作回显文字 */
data class VirtualScreenShot(
    val png: ByteArray,
    val width: Int,
    val height: Int,
    val actionSummary: String? = null,
    /** r31 VR-1: 本次操作静默重建虚拟屏时的 displayId；null 表示复用原会话 */
    val recreatedDisplayId: Int? = null,
    /** r41 #12: 虚拟屏电源状态说明（ON / 从睡眠唤醒 / 仍在睡眠） */
    val displayNote: String? = null,
)

/** r31 VR-1: 输入类操作结果，附带静默重建虚拟屏的 displayId 供工具层提示模型 */
data class VirtualScreenInputResult(
    val ok: Boolean,
    val recreatedDisplayId: Int? = null,
    /** r33 VF-1: 仅 text 动作携带，说明注入方式与回读校验结果 */
    val textReport: VirtualScreenTextReport? = null,
    /** r41 #12: 睡眠唤醒/电源状态提示 */
    val note: String? = null,
)

/** r33 VF-1: 文本注入 + 控件树回读校验的诊断，直接进工具返回值。 */
data class VirtualScreenTextReport(
    val mode: String,
    val policy: String,
    val multiline: Boolean?,
    val injectedLength: Int,
    val newlinesFlattened: Int,
    val tabsFlattened: Int,
    /** r33.1 VF-5: 注入前被归一为 LF 的 CR 数量（含实际 \r 与字面量 "\\r"） */
    val crNormalized: Int,
    val crLiteralNormalized: Int,
    val verify: String,
    /** r33.1 VF-7: true=确认落地，false=未落地/不匹配，null=无法判定 */
    val applied: Boolean?,
    val beforeLength: Int?,
    val afterLength: Int?,
    val expectedPreview: String?,
    val actualPreview: String?,
    val field: String?,
    /** r35 VF-8: 写撤探针结论 LIVE/STALE/SKIPPED/UNAVAILABLE；SKIPPED=按设计未探，UNAVAILABLE=探了但无可靠结论 */
    val focusProbe: String = TextInputPolicy.FocusProbe.SKIPPED.name,
    val note: String? = null,
)

private data class FocusSnapshot(
    val focused: Boolean,
    val password: Boolean,
    val multiline: Boolean?,
    val text: String,
    val textLength: Int,
    val truncated: Boolean,
    val field: String,
    /** r34.1 VF-8: inspectFocus 的树/窗口静态字段（仅诊断） */
    val liveFocus: Boolean? = null,
    val bounds: List<Int>? = null,
    val windowFocused: Boolean = false,
    val windowActive: Boolean = false,
    val selectionStart: Int = -1,
    val selectionEnd: Int = -1,
)

/** MOD r18.5: 最近一次点按/滑动/节点操作（逻辑屏幕坐标），仅用于给模型的截图副本上画标记 */
private data class ScreenActionMark(
    val kind: String,
    val x1: Int,
    val y1: Int,
    val x2: Int,
    val y2: Int,
    val label: String,
    val at: Long,
    val rotation: Int,
    val nodeBounds: IntArray? = null,
)

/** r15: 副屏读树返回的扁平节点（i 为模型点按用的索引） */
data class VirtualScreenNode(
    val index: Int,
    val text: String,
    val desc: String,
    val resourceId: String,
    val className: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val longClickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean?,
    val focused: Boolean,
    val enabled: Boolean,
    val password: Boolean,
    /** r37.2 A11Y-4: 被同窗口上层视图/遮罩盖住；click 已置 false，tap_node 会拒绝 */
    val covered: Boolean = false,
    /** r37.2 A11Y-4: 有遮挡时的绘制序号（越大越靠上层） */
    val z: Int? = null,
) {
    val cx: Int get() = (left + right) / 2
    val cy: Int get() = (top + bottom) / 2
    fun label(): String = text.ifBlank { desc }.ifBlank { resourceId.substringAfterLast('/') }.ifBlank { className }
    fun signature(): String =
        "$index|$text|$desc|$resourceId|$className|$left,$top,$right,$bottom|$clickable|$editable|$scrollable|$checked|$focused|$enabled|$covered"
}

/** 遮挡是按系统给的绘制顺序推断的，可能出错，拒绝时要留下按坐标点按的出路 */
internal fun coveredNodeRefusal(node: VirtualScreenNode): String =
    "Node #${node.index} looks covered by an overlay in the same window (covered=true). " +
        "Call inspect again and tap a visible node, or close the overlay first. This check can be wrong: " +
        "if a screenshot shows the node on top, use action=tap with x=${node.cx}, y=${node.cy}."

data class VirtualScreenTree(
    val raw: String,
    val displayId: Int,
    val rotation: Int,
    val packageName: String?,
    val nodeCount: Int,
    val truncatedBy: List<String>,
    val nodes: List<VirtualScreenNode>,
    val windowTitles: List<String>,
    /** r35 VF-2: 当前逻辑屏尺寸（像素），tree bounds 与 tap/swipe 共用这一套像素坐标 */
    val width: Int = 0,
    val height: Int = 0,
    /** r31 VR-1: 本次读树前静默重建虚拟屏时的 displayId；null 表示复用原会话 */
    val recreatedDisplayId: Int? = null,
    /** 读树时虚拟屏睡着的原因，醒着为 null */
    val displayNote: String? = null,
) {
    fun signature(): String = buildString {
        append(packageName.orEmpty())
        for (n in nodes) {
            append('\n')
            append(n.signature())
        }
    }
}

/**
 * MOD: app-side owner of the background virtual screen. Frames arrive in this process through an
 * ImageReader surface handed to the shell-side UserService, so screenshots never touch the main
 * screen and never need the accessibility screenshot API. Frame pipeline ported from Mika
 * (Apache-2.0): throttled <=10fps, reusable full frame, downscaled preview for the floating window.
 *
 * MOD r13 performance/race rewrite:
 * - zero-copy from the Image plane buffer into ping-pong full-frame bitmaps (no per-frame ByteArray;
 *   screenshot no longer races with the frame thread mutating the published bitmap);
 * - one deduplicated frame message at a time (60Hz producer can no longer queue burst copies);
 * - idle polling stops once the screen is static (new frames wake the listener; input wakes retry);
 * - preview bitmaps are reused from a small ring and preview work is skipped while no preview window;
 * - all public actions are serialized on [opMutex] and guarded by a session token across destroy().
 */
class VirtualScreenManager(private val context: Context) {
    private val _state = MutableStateFlow(VirtualScreenState())
    val state: StateFlow<VirtualScreenState> = _state.asStateFlow()

    private val _preview = MutableStateFlow<VirtualScreenFrame?>(null)
    /** Downscaled live frames for the floating preview window. */
    val preview: StateFlow<VirtualScreenFrame?> = _preview.asStateFlow()

    // r41 #12: 虚拟屏会话是否活跃；主界面据此让出 FLAG_KEEP_SCREEN_ON，避免虚拟屏任务把主屏也钉亮
    private val _sessionActive = MutableStateFlow(false)
    val sessionActive: StateFlow<Boolean> = _sessionActive.asStateFlow()

    private val opMutex = Mutex()

    @Volatile
    private var binder: IVirtualScreen? = null

    @Volatile
    var session: VirtualScreenSession? = null
        private set

    private val frameLock = Any()
    // 已发布的整帧 / 下一帧要写入的空闲整帧（乒乓复用，写空闲帧不会动到正在截图/预览的那一帧）
    private var fullFrame: Bitmap? = null
    private var spareFrame: Bitmap? = null
    @Volatile
    private var lastFrameAt = 0L
    /** r18.4: 最近一次取帧/排空的时间，用于节流调度；与 fullFrame 新鲜度 [lastFrameAt] 分开 */
    @Volatile
    private var lastProcessAt = 0L
    /** r12: 最近一次输入/启动动作完成的时间（uptimeMillis），截图时据此等待新帧，避免拿到动作前的旧画面 */
    @Volatile
    private var lastInputAt = 0L
    /** r13: 这个时间点之前即使没有新帧也继续轮询（建屏/输入/截图后的短窗口），之后静止画面不再空转 */
    @Volatile
    private var retryUntil = 0L
    @Volatile
    private var sessionToken = 0
    private var frameThread: HandlerThread? = null
    private var frameHandler: Handler? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    // 仅帧线程访问（previewLock 保护旧帧线程收尾与新会话帧线程交叠的极小窗口）
    private val previewLock = Any()
    private val previewBuffers = arrayOfNulls<Bitmap>(PREVIEW_BUFFER_COUNT)
    private var previewIndex = 0
    private var previewSeq = 0L
    private var previewCanvas: Canvas? = null
    private val previewDstRect = Rect()
    // r15: 当前虚拟屏旋转（0..3）与最近一次读树结果；读树结果供 tap_node 使用
    @Volatile
    private var currentRotation = 0
    @Volatile
    private var lastInspect: VirtualScreenTree? = null
    /** r41 #12: 仅 opMutex 内读写，最近一次 ensureDisplayAwake 的说明 */
    private var awakeNotice: String? = null
    // MOD r18.5: 最近一次输入动作，下一次截图时画在返回给模型的副本上供其自查位置
    @Volatile
    private var lastActionMark: ScreenActionMark? = null
    private val json = Json { ignoreUnknownKeys = true }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            binder = service?.let { IVirtualScreen.Stub.asInterface(it) }
            refresh()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binder = null
            session = null
            _sessionActive.value = false
            refresh()
        }
    }

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(context, VirtualScreenUserService::class.java))
            .daemon(false)
            .processNameSuffix("vscreen")
            // bump the low digits per mod build so Shizuku never reuses a stale service process/dex
            .version(BuildConfig.VERSION_CODE.toInt() * 1000 + 16)
    }

    init {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky { refresh() }
            Shizuku.addBinderDeadListener {
                binder = null
                session = null
                _sessionActive.value = false
                refresh()
            }
            Shizuku.addRequestPermissionResultListener { requestCode, _ ->
                if (requestCode == REQUEST_CODE) refresh()
            }
        }
        refresh()
    }

    fun refresh(): VirtualScreenState {
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val installed = running || runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        }.isSuccess
        val granted = running && runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val next = VirtualScreenState(installed, running, granted, binder != null)
        _state.value = next
        return next
    }

    fun requestPermission() {
        runCatching { Shizuku.requestPermission(REQUEST_CODE) }
    }

    fun openShizuku(): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) ?: return false
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    private suspend fun ensureBinder(): IVirtualScreen {
        binder?.let { return it }
        val state = refresh()
        if (!state.installed) {
            error("Shizuku is not installed. Install the Shizuku app and activate it via wireless debugging first.")
        }
        if (!state.running) {
            openShizuku()
            error("Shizuku is not running. The Shizuku app was opened: start it via wireless debugging, then retry.")
        }
        if (!state.granted) {
            requestPermission()
            error("Shizuku permission not granted. Allow it in the Shizuku dialog, then retry.")
        }
        var tempConn: ServiceConnection? = null
        var bindError: String? = null
        val bound = withTimeoutOrNull(15000) {
            suspendCancellableCoroutine { cont ->
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        if (cont.isActive) cont.resume(service)
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {}
                }
                tempConn = conn
                runCatching { Shizuku.bindUserService(userServiceArgs, conn) }
                    .onFailure {
                        bindError = "${it.javaClass.simpleName}: ${it.message}"
                        if (cont.isActive) cont.resume(null)
                    }
                cont.invokeOnCancellation { runCatching { Shizuku.unbindUserService(userServiceArgs, conn, true) } }
            }
        }
        val service = bound?.let { IVirtualScreen.Stub.asInterface(it) }
            ?: error(
                "Failed to bind the Shizuku user service${bindError?.let { " ($it)" } ?: " (timeout)"}" +
                    collectLogcat().let { if (it.isBlank()) "" else "\n--- logcat ---\n$it" }
            )
        binder = service
        // keep one official connection alive so the service process survives, drop the temp one
        runCatching { Shizuku.bindUserService(userServiceArgs, connection) }
        tempConn?.let { runCatching { Shizuku.unbindUserService(userServiceArgs, it, false) } }
        refresh()
        return service
    }

    suspend fun create(width: Int, height: Int, dpi: Int): VirtualScreenSession =
        opMutex.withLock { createLocked(width, height, dpi) }

    private suspend fun createLocked(width: Int, height: Int, dpi: Int): VirtualScreenSession {
        destroyLocked()
        // r10: default to the MAIN display's size/density. A mismatch makes the cross-display
        // move-back a configuration change, which apps like WeChat answer by rebuilding their UI
        // (losing the page the AI left). Same metrics = no config change = stack survives.
        val dm = context.resources.displayMetrics
        val w = if (width > 0) width else dm.widthPixels
        val h = if (height > 0) height else dm.heightPixels
        val d = if (dpi > 0) dpi else dm.densityDpi
        val service = ensureBinder()
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val id = service.createDisplay(reader.surface, w, h, d)
        if (id < 0) {
            reader.close()
            error("Virtual display creation failed [r10] (shell createVirtualDisplay returned -1)")
        }
        val s = VirtualScreenSession(id, reader, w, h)
        session = s
        _sessionActive.value = true
        sessionToken++
        lastFrameAt = 0L
        lastProcessAt = 0L
        lastInputAt = 0L
        retryUntil = SystemClock.uptimeMillis() + 3000L
        val thread = HandlerThread("vscreen-frames").apply { start() }
        frameThread = thread
        val handler = Handler(thread.looper, Handler.Callback { msg: Message ->
            when (msg.what) {
                MSG_FRAME -> {
                    processFrame()
                    true
                }
                MSG_KEEP_AWAKE -> {
                    // r41 #12: 会话期间每 15s 重置一次虚拟屏 idle 计时，避免长回合中间自己睡过去
                    val current = session
                    if (current != null) {
                        runCatching { binder?.pokeDisplay(current.displayId) }
                            .onFailure { Log.w(TAG, "keepAwake pokeDisplay(${current.displayId}) failed", it) }
                        frameHandler?.sendEmptyMessageDelayed(MSG_KEEP_AWAKE, KEEP_AWAKE_INTERVAL_MS)
                    }
                    true
                }
                else -> false
            }
        })
        frameHandler = handler
        reader.setOnImageAvailableListener({ scheduleFrame() }, handler)
        handler.post { scheduleFrame() }
        handler.sendEmptyMessageDelayed(MSG_KEEP_AWAKE, KEEP_AWAKE_INTERVAL_MS)
        Log.i(TAG, "virtual display created: id=$id ${w}x$h dpi=$d")
        return s
    }

    /** r13: 同一时间只保留一条待执行的取帧消息；onImageAvailable 高频触发时不会堆积成连续拷贝尖峰 */
    private fun scheduleFrame() {
        val handler = frameHandler ?: return
        val now = SystemClock.uptimeMillis()
        val interval = if (VirtualScreenPreview.isActive || now < retryUntil) {
            FRAME_INTERVAL_MS
        } else {
            IDLE_FRAME_INTERVAL_MS
        }
        val due = maxOf(now, lastProcessAt + interval)
        handler.removeMessages(MSG_FRAME)
        handler.sendEmptyMessageAtTime(MSG_FRAME, due)
    }

    private fun processFrame() {
        val s = session ?: return
        val token = sessionToken
        val image = runCatching { s.reader.acquireLatestImage() }.getOrNull()
        val now = SystemClock.uptimeMillis()
        if (image == null) {
            // r13: 刚建屏/刚输入后的短窗口继续轮询拿首帧；静止画面之后不再每 100ms 空转，等新帧回调唤醒
            val waitingFirst = synchronized(frameLock) { fullFrame == null }
            if (sessionToken == token && (waitingFirst || now < retryUntil)) {
                frameHandler?.sendEmptyMessageDelayed(MSG_FRAME, FRAME_INTERVAL_MS)
            }
            return
        }
        try {
            if (sessionToken != token) return
            // r18.4: 无预览、无输入/截图需求时只排空缓冲，不做整帧拷贝和旋转 binder 查询
            val needFullFrame = VirtualScreenPreview.isActive || now < retryUntil
            if (!needFullFrame) {
                lastProcessAt = now
                return
            }
            val bmp = copyFrame(image, s.width, s.height) ?: return
            var published = false
            synchronized(frameLock) {
                if (sessionToken == token) {
                    val old = fullFrame
                    spareFrame = old?.takeIf { it !== bmp && it.width == bmp.width && it.height == bmp.height }
                    fullFrame = bmp
                    published = true
                }
            }
            if (!published) return
            lastProcessAt = now
            lastFrameAt = now
            val rotation = queryRotation(s)
            val changed = rotation != currentRotation
            currentRotation = rotation
            if (changed && VirtualScreenPreview.isActive) {
                VirtualScreenPreview.updateAspect(logicalAspect(s))
            }
            if (VirtualScreenPreview.isActive) emitPreview(bmp)
        } catch (t: Throwable) {
            Log.w(TAG, "frame copy failed", t)
        } finally {
            image.close()
        }
    }

    /**
     * r13: 直接把 Image 的 RGBA_8888 plane buffer 拷进空闲的整帧 Bitmap（零额外数组、一次拷贝）。
     * 写入的永远是 [spareFrame]（不是已发布的 [fullFrame]），发布时在锁内交换，截图不会读到写一半的帧。
     */
    private fun copyFrame(image: Image, width: Int, height: Int): Bitmap? {
        val plane = image.planes[0]
        if (plane.pixelStride != 4) {
            Log.w(TAG, "unsupported pixel stride ${plane.pixelStride}")
            return null
        }
        val strideWidth = plane.rowStride / plane.pixelStride
        val buffer = plane.buffer
        buffer.rewind()
        if (buffer.remaining() < strideWidth * height * 4) {
            Log.w(TAG, "frame buffer too small: remaining=${buffer.remaining()}, need=${strideWidth * height * 4}")
            return null
        }
        var dst = synchronized(frameLock) { spareFrame }
        if (dst == null || dst.width != strideWidth || dst.height != height) {
            dst = Bitmap.createBitmap(strideWidth, height, Bitmap.Config.ARGB_8888)
        }
        dst.copyPixelsFromBuffer(buffer)
        if (strideWidth == width) return dst
        // 行对齐有额外 padding 的设备：裁到实际宽度（极少见，仅此路径会新建 Bitmap）
        val cropped = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(cropped).drawBitmap(dst, 0f, 0f, null)
        return cropped
    }

    private fun queryRotation(s: VirtualScreenSession): Int =
        runCatching { binder?.getDisplayRotation(s.displayId) ?: 0 }.getOrDefault(0)

    private fun logicalSize(s: VirtualScreenSession, rotation: Int): Pair<Int, Int> =
        if (rotation % 2 == 1) s.height to s.width else s.width to s.height

    private fun logicalAspect(s: VirtualScreenSession): Float {
        val (w, h) = logicalSize(s, currentRotation)
        return h.toFloat() / w.toFloat().coerceAtLeast(1f)
    }

    /** 把系统旋转写入物理缓冲的画面转回应用逻辑坐标（Mika DisplayFrame 移植）。 */
    private fun drawUpright(src: Bitmap, canvas: Canvas, rotation: Int, dst: Rect, paint: Paint) {
        val srcW = src.width.toFloat()
        val srcH = src.height.toFloat()
        val logicalW = if (rotation % 2 == 1) srcH else srcW
        val logicalH = if (rotation % 2 == 1) srcW else srcH
        val srcRect = Rect(0, 0, src.width, src.height)
        canvas.save()
        canvas.translate(dst.left.toFloat(), dst.top.toFloat())
        canvas.scale(dst.width() / logicalW, dst.height() / logicalH)
        when (rotation) {
            1 -> { canvas.translate(0f, srcW); canvas.rotate(-90f) }
            2 -> { canvas.translate(srcW, srcH); canvas.rotate(180f) }
            3 -> { canvas.translate(srcH, 0f); canvas.rotate(90f) }
        }
        canvas.drawBitmap(src, srcRect, srcRect, paint)
        canvas.restore()
    }

    /** r13/r15: 复用一组预览位图做缩略图（带序号），旋转后按逻辑方向显示；仅在帧线程调用 */
    private fun emitPreview(src: Bitmap) = synchronized(previewLock) {
        val rotation = currentRotation
        val logicalW = if (rotation % 2 == 1) src.height else src.width
        val logicalH = if (rotation % 2 == 1) src.width else src.height
        val minSide = minOf(logicalW, logicalH)
        val scale = PREVIEW_SHORT_SIDE.toFloat() / minSide
        val pw: Int
        val ph: Int
        if (scale >= 1f) {
            pw = logicalW
            ph = logicalH
        } else {
            pw = (logicalW * scale).toInt().coerceAtLeast(1)
            ph = (logicalH * scale).toInt().coerceAtLeast(1)
        }
        var bmp = previewBuffers[previewIndex]
        if (bmp == null || bmp.isRecycled || bmp.width != pw || bmp.height != ph) {
            bmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
            previewBuffers[previewIndex] = bmp
        }
        previewDstRect.set(0, 0, pw, ph)
        val canvas = previewCanvas ?: Canvas().also { previewCanvas = it }
        canvas.setBitmap(bmp)
        drawUpright(src, canvas, rotation, previewDstRect, paint)
        previewIndex = (previewIndex + 1) % PREVIEW_BUFFER_COUNT
        previewSeq++
        _preview.value = VirtualScreenFrame(bmp, previewSeq)
    }

    /** r13: 预览窗重新显示时立刻把当前这一帧补上（静止画面时不必等下一帧） */
    private fun refreshPreviewNow() {
        if (!VirtualScreenPreview.isActive) return
        val src = synchronized(frameLock) { fullFrame } ?: return
        runCatching { emitPreview(src) }.onFailure { Log.w(TAG, "preview refresh failed", it) }
    }

    /** r8: shell-side summary of task fates when the display was finished (moved back / closed). */
    @Volatile
    var lastFinishSummary: String? = null
        private set

    suspend fun destroy() {
        opMutex.withLock { destroyLocked() }
    }

    private suspend fun destroyLocked() {
        val s = session
        session = null
        _sessionActive.value = false
        sessionToken++
        if (s != null) {
            // r32: hand app tasks back to the main screen (back of stack, kept in recents) before releasing;
            // plain release remains the fallback if the shell side cannot inspect/move tasks.
            // r41 #8: finishDisplay 可能读取主屏节点树并 sleep，统一放到 IO 线程，避免主线程回收死锁
            // r41 #12: 失败出口不再静默吞异常：finish 失败 / release 兜底失败都写日志
            lastFinishSummary = withContext(Dispatchers.IO) {
                runCatching { binder?.finishDisplay(s.displayId, handoffFlags()) }
                    .onFailure { Log.w(TAG, "finishDisplay(${s.displayId}) failed; fallback releaseDisplay", it) }
                    .getOrElse {
                        runCatching { binder?.releaseDisplay(s.displayId) }
                            .onFailure { e -> Log.w(TAG, "releaseDisplay fallback(${s.displayId}) failed", e) }
                        null
                    }
            }
            runCatching { s.reader.setOnImageAvailableListener(null, null) }
                .onFailure { Log.w(TAG, "clear frame listener(${s.displayId}) failed", it) }
            runCatching { s.reader.close() }
                .onFailure { Log.w(TAG, "close ImageReader(${s.displayId}) failed", it) }
        }
        frameHandler?.removeCallbacksAndMessages(null)
        frameThread?.quitSafely()
        frameThread = null
        frameHandler = null
        lastFrameAt = 0L
        lastProcessAt = 0L
        lastInputAt = 0L
        retryUntil = 0L
        currentRotation = 0
        lastInspect = null
        lastActionMark = null
        synchronized(frameLock) {
            fullFrame = null
            spareFrame = null
        }
        _preview.value = null
        if (VirtualScreenPreview.isActive) {
            VirtualScreenPreview.hideAwait()
        }
    }

    /** Latest full-res frame as PNG; waits for the first frame after creation/launch. */
    suspend fun screenshot(): VirtualScreenShot = opMutex.withLock {
        val access = sessionAccessLocked()
        val s = access.session
        val service = requireBinder()
        val awake = ensureDisplayAwake(service, s.displayId)
        val displayNote = consumeAwakeNotice()
        if (!awake) {
            error(
                "${sessionRecreatedPrefix(access.recreatedDisplayId)}Virtual display is not awake: ${displayNote.orEmpty()}",
            )
        }
        val requestAt = SystemClock.uptimeMillis()
        retryUntil = maxOf(retryUntil, requestAt + 1500L)
        scheduleFrame()
        var bmp = synchronized(frameLock) { fullFrame }
        if (bmp == null) {
            for (i in 0 until 60) {
                delay(100)
                bmp = synchronized(frameLock) { fullFrame }
                if (bmp != null) break
            }
        } else {
            // r12: 如果刚做完输入/启动动作还没过多久且之后没有新帧，先等一帧新画面（最多 ~1s），
            // 再多等 120ms 让界面画完，避免并行工具调用或快速截图时拿到动作前的旧画面。
            val inputAt = lastInputAt
            if (inputAt > 0 && lastFrameAt < inputAt) {
                val remaining = 1000L - (SystemClock.uptimeMillis() - inputAt)
                if (remaining > 0) {
                    val deadline = SystemClock.uptimeMillis() + remaining
                    while (SystemClock.uptimeMillis() < deadline && lastFrameAt < inputAt) {
                        delay(40)
                    }
                    if (lastFrameAt >= inputAt) delay(120)
                    bmp = synchronized(frameLock) { fullFrame } ?: bmp
                }
            } else if (lastFrameAt < requestAt) {
                // r18.4: 空闲降频后 fullFrame 可能最多旧 1 秒；截图时短暂等待一帧新画面，静态画面等不到则沿用缓存
                val deadline = SystemClock.uptimeMillis() + 400L
                while (SystemClock.uptimeMillis() < deadline && lastFrameAt < requestAt) {
                    delay(25)
                }
                if (lastFrameAt >= requestAt) delay(80)
                bmp = synchronized(frameLock) { fullFrame } ?: bmp
            }
        }
        // r13: 在锁内复制一份快照，帧线程之后复用/覆盖旧位图不会影响这次 PNG 编码
        val snapshot = synchronized(frameLock) { (fullFrame ?: bmp)?.copy(Bitmap.Config.ARGB_8888, false) }
        val b = snapshot ?: run {
            val diag = runCatching {
                requireBinder().exec(
                    arrayOf(
                        "sh", "-c",
                        "dumpsys display | grep -E 'mDisplayId=|state=|uniqueId' | head -30; echo ---; " +
                            "dumpsys activity activities | grep -E 'displayId=|Hist #' | head -25",
                    )
                )
            }.getOrDefault("")
            error(
                "${sessionRecreatedPrefix(access.recreatedDisplayId)}No frame received from the virtual display yet [r10]. " +
                    "The launched app may still be on the main screen (existing task); try launch again or screenshot after a tap.\n--- diag ---\n$diag"
            )
        }
        try {
            // r15: 按当前旋转把物理缓冲帧转回应用逻辑方向；截图尺寸与 AI 坐标都是逻辑尺寸
            val rotation = queryRotation(s).also { currentRotation = it }
            val upright = if (rotation % 2 == 0 && rotation == 0) b else {
                val (lw, lh) = logicalSize(s, rotation)
                runCatching {
                    Bitmap.createBitmap(lw, lh, Bitmap.Config.ARGB_8888).also { outBmp ->
                        val canvas = Canvas(outBmp)
                        // 旋转 180 也走这套；按逻辑尺寸缩放 1:1
                        val srcW = b.width.toFloat()
                        val srcH = b.height.toFloat()
                        canvas.save()
                        canvas.scale(lw / (if (rotation % 2 == 1) srcH else srcW), lh / (if (rotation % 2 == 1) srcW else srcH))
                        when (rotation) {
                            1 -> { canvas.translate(0f, srcW); canvas.rotate(-90f) }
                            2 -> { canvas.translate(srcW, srcH); canvas.rotate(180f) }
                            3 -> { canvas.translate(srcH, 0f); canvas.rotate(90f) }
                        }
                        canvas.drawBitmap(b, 0f, 0f, paint)
                        canvas.restore()
                    }
                }.getOrDefault(b)
            }
            try {
                val size = if (upright !== b) {
                    val (lw, lh) = logicalSize(s, rotation)
                    lw to lh
                } else {
                    s.width to s.height
                }
                // r18.5: 只画在这张返回给模型的副本上，不动 fullFrame / 悬浮预览 / 陪看
                val pendingMark = lastActionMark
                val mark = pendingMark?.takeIf {
                    val now = SystemClock.uptimeMillis()
                    it.rotation == rotation && now - it.at <= ACTION_MARK_TTL_MS
                }
                val drawnSummary = mark?.let {
                    runCatching { drawActionMark(upright, it) }.getOrNull()
                }
                val out = ByteArrayOutputStream()
                upright.compress(Bitmap.CompressFormat.PNG, 100, out)
                val bytes = out.toByteArray()
                // 一次截图消费掉旧动作（过期/旋转不一致的也清掉，避免之后误画）
                if (pendingMark != null && lastActionMark === pendingMark) lastActionMark = null
                VirtualScreenShot(
                    png = bytes,
                    width = size.first,
                    height = size.second,
                    actionSummary = drawnSummary,
                    recreatedDisplayId = access.recreatedDisplayId,
                    displayNote = displayNote ?: "display_state=${readDisplayPower(s.displayId).label}",
                )
            } finally {
                if (upright !== b) upright.recycle()
            }
        } finally {
            b.recycle()
        }
    }

    /** r15: 读取当前虚拟屏控件树（副屏读树），并把结果缓存给 tap_node 用 */
    suspend fun inspectTree(): VirtualScreenTree = opMutex.withLock {
        val access = sessionAccessLocked()
        val s = access.session
        currentRotation = queryRotation(s)
        val tree = try {
            val service = requireBinder()
            // 唤不醒也照读，控件树里带着 display_state
            ensureDisplayAwake(service, s.displayId)
            val raw = service.inspectDisplay(s.displayId)
            parseTree(raw, s)
        } catch (t: Throwable) {
            throw withRecreatedPrefix(t, access.recreatedDisplayId)
        }
        lastInspect = tree
        tree.copy(recreatedDisplayId = access.recreatedDisplayId)
    }

    /** r15: 点按最近一次 inspect 里的第 index 个节点中心（r31: 无会话时先静默重建，再提示节点已失效） */
    suspend fun tapInspectNode(index: Int): Pair<Boolean, String> = opMutex.withLock {
        val access = sessionAccessLocked()
        val recreatedNote = sessionRecreatedSuffix(access.recreatedDisplayId)
        val node = lastInspect?.nodes?.firstOrNull { it.index == index }
            ?: return@withLock false to (
                "Node #$index not in the last inspect result. Call action=inspect first and use one of its i values." +
                    recreatedNote
                )
        if (node.covered) return@withLock false to (coveredNodeRefusal(node) + recreatedNote)
        val ok = tapLocked(access.session, node.cx, node.cy)
        val awakeNote = consumeAwakeNotice()?.let { " ($it)" }.orEmpty()
        if (ok) {
            lastActionMark = ScreenActionMark(
                kind = "node",
                x1 = node.cx,
                y1 = node.cy,
                x2 = node.cx,
                y2 = node.cy,
                label = "tap_node #$index (${node.cx}, ${node.cy}) \"${node.label().take(16)}\"",
                at = SystemClock.uptimeMillis(),
                rotation = currentRotation,
                nodeBounds = intArrayOf(node.left, node.top, node.right, node.bottom),
            )
        }
        val result = if (ok) "Tapped node #$index「${node.label()}」at (${node.cx}, ${node.cy})"
        else "tap injection failed for node #$index"
        ok to (result + awakeNote + recreatedNote)
    }

    /** r18.5: 在截图副本上画出最近动作的十字/圆圈、滑动箭头/节点框和文字标签 */
    private fun drawActionMark(bitmap: Bitmap, mark: ScreenActionMark): String? {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 2 || h <= 2) return null
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val canvas = Canvas(bitmap)
        val strokePx = 3f * density
        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = strokePx + 4f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 45, 85)
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(60, 255, 45, 85)
            style = Paint.Style.FILL
        }
        fun fx(v: Int) = v.toFloat().coerceIn(0f, w.toFloat())
        fun fy(v: Int) = v.toFloat().coerceIn(0f, h.toFloat())
        val x1 = fx(mark.x1)
        val y1 = fy(mark.y1)
        if (mark.kind == "swipe") {
            val x2 = fx(mark.x2)
            val y2 = fy(mark.y2)
            canvas.drawLine(x1, y1, x2, y2, halo)
            canvas.drawLine(x1, y1, x2, y2, stroke)
            val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(255, 45, 85)
                style = Paint.Style.FILL
            }
            val r = 11f * density
            for ((px, py) in listOf(x1 to y1, x2 to y2)) {
                canvas.drawCircle(px, py, r + 3f * density, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    style = Paint.Style.FILL
                })
                canvas.drawCircle(px, py, r, dot)
            }
            // 终点画一个简单的箭头
            val dx = x2 - x1
            val dy = y2 - y1
            val len = kotlin.math.sqrt(dx * dx + dy * dy)
            if (len > 1f) {
                val ux = dx / len
                val uy = dy / len
                val arrow = 20f * density
                val wing = 12f * density
                val ax = x2 - ux * arrow
                val ay = y2 - uy * arrow
                val lx = ax - uy * wing
                val ly = ay + ux * wing
                val rx = ax + uy * wing
                val ry = ay - ux * wing
                canvas.drawLine(x2, y2, lx, ly, halo)
                canvas.drawLine(x2, y2, rx, ry, halo)
                canvas.drawLine(x2, y2, lx, ly, stroke)
                canvas.drawLine(x2, y2, rx, ry, stroke)
            }
        } else {
            mark.nodeBounds?.let { b ->
                val left = fx(b.getOrElse(0) { 0 })
                val top = fy(b.getOrElse(1) { 0 })
                val right = fx(b.getOrElse(2) { 0 })
                val bottom = fy(b.getOrElse(3) { 0 })
                if (right > left + 1f && bottom > top + 1f) {
                    val rect = RectF(left, top, right, bottom)
                    canvas.drawRect(rect, fill)
                    canvas.drawRect(rect, halo)
                    canvas.drawRect(rect, stroke)
                }
            }
            val r = 20f * density
            val arm = 34f * density
            canvas.drawCircle(x1, y1, r, halo)
            canvas.drawCircle(x1, y1, r, stroke)
            canvas.drawLine((x1 - arm).coerceAtLeast(0f), y1, (x1 + arm).coerceAtMost(w.toFloat()), y1, halo)
            canvas.drawLine(x1, (y1 - arm).coerceAtLeast(0f), x1, (y1 + arm).coerceAtMost(h.toFloat()), halo)
            canvas.drawLine((x1 - arm).coerceAtLeast(0f), y1, (x1 + arm).coerceAtMost(w.toFloat()), y1, stroke)
            canvas.drawLine(x1, (y1 - arm).coerceAtLeast(0f), x1, (y1 + arm).coerceAtMost(h.toFloat()), stroke)
            canvas.drawCircle(x1, y1, 4f * density, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(255, 45, 85)
                style = Paint.Style.FILL
            })
        }
        val label = mark.label.take(40)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13f * density
            isFakeBoldText = true
        }
        val maxTextWidth = (w - 16f * density).coerceAtLeast(24f)
        val measured = textPaint.measureText(label)
        if (measured > maxTextWidth) {
            textPaint.textSize = (textPaint.textSize * maxTextWidth / measured).coerceAtLeast(8f * density)
        }
        val fm = textPaint.fontMetrics
        val padH = 8f * density
        val padV = 5f * density
        val boxW = textPaint.measureText(label) + padH * 2
        val boxH = (fm.descent - fm.ascent) + padV * 2
        val bx = (x1 - boxW / 2).coerceIn(2f * density, (w - boxW - 2f * density).coerceAtLeast(2f * density))
        var by = y1 - 22f * density - boxH
        if (by < 2f * density) by = y1 + 22f * density
        by = by.coerceIn(2f * density, (h - boxH - 2f * density).coerceAtLeast(2f * density))
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 20, 20, 20) }
        canvas.drawRoundRect(bx, by, bx + boxW, by + boxH, 6f * density, 6f * density, bg)
        canvas.drawText(label, bx + padH, by + padV - fm.ascent, textPaint)
        return mark.label
    }

    private fun parseTree(raw: String, s: VirtualScreenSession): VirtualScreenTree {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrElse {
            error("bad inspect JSON: ${raw.take(200)}")
        }
        val status = obj["status"]?.jsonPrimitive?.contentOrNull
        if (status != "ok") {
            val code = obj["code"]?.jsonPrimitive?.contentOrNull ?: "unknown"
            error("inspect failed: $code")
        }
        val rotation = obj["rotation"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: currentRotation
        val nodes = mutableListOf<VirtualScreenNode>()
        val titles = mutableListOf<String>()
        var topPackage: String? = null
        val windows = obj["windows"] as? JsonArray ?: JsonArray(emptyList())
        for (wEl in windows) {
            val w = runCatching { wEl.jsonObject }.getOrNull() ?: continue
            val pkg = w["package"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (topPackage == null && pkg.isNotBlank()) topPackage = pkg
            val title = w["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (title.isNotBlank() && title !in titles) titles += title
            val arr = w["nodes"] as? JsonArray ?: continue
            for (nEl in arr) {
                val n = runCatching { nEl.jsonObject }.getOrNull() ?: continue
                fun str(key: String) = n[key]?.jsonPrimitive?.contentOrNull.orEmpty()
                fun bool(key: String) = n[key]?.jsonPrimitive?.contentOrNull == "true"
                val b = (n["bounds"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull?.toIntOrNull() }
                    ?: listOf(0, 0, 0, 0)
                val index = str("i").toIntOrNull() ?: continue
                nodes += VirtualScreenNode(
                    index = index,
                    text = str("text"),
                    desc = str("desc"),
                    resourceId = str("id"),
                    className = str("class"),
                    left = b.getOrElse(0) { 0 },
                    top = b.getOrElse(1) { 0 },
                    right = b.getOrElse(2) { 0 },
                    bottom = b.getOrElse(3) { 0 },
                    clickable = bool("click"),
                    longClickable = bool("long_click"),
                    editable = bool("editable"),
                    scrollable = bool("scroll"),
                    checked = n["checked"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull(),
                    focused = bool("focused"),
                    enabled = !n.containsKey("enabled") || bool("enabled"),
                    password = bool("password"),
                    covered = bool("covered"),
                    z = str("z").toIntOrNull(),
                )
            }
        }
        nodes.sortBy { it.index }
        val truncatedBy = (obj["truncated_by"] as? JsonArray)?.mapNotNull {
            it.jsonPrimitive.contentOrNull
        } ?: emptyList()
        val count = obj["node_count"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: nodes.size
        // r41 #11: 横屏时物理缓冲仍是竖屏宽高，树/坐标必须用旋转后的逻辑宽高
        val (logicalW, logicalH) = logicalSize(s, rotation)
        return VirtualScreenTree(
            raw, s.displayId, rotation, topPackage, count, truncatedBy, nodes, titles,
            width = logicalW, height = logicalH,
            displayNote = obj["display_note"]?.jsonPrimitive?.contentOrNull,
        )
    }

    /** r12: 记录一次输入/启动动作，截图据此判断是否需要等新帧 */
    private fun markInput() {
        val now = SystemClock.uptimeMillis()
        lastInputAt = now
        retryUntil = maxOf(retryUntil, now + 1500L)
        scheduleFrame()
    }

    private data class SessionAccess(
        val session: VirtualScreenSession,
        val recreatedDisplayId: Int? = null,
    )

    /** r31 VR-1: 需要会话的操作发现会话已被销毁时，静默按默认参数重建并继续。 */
    private suspend fun sessionAccessLocked(): SessionAccess {
        session?.let { return SessionAccess(it) }
        val created = createLocked(0, 0, 0)
        Log.i(TAG, "session missing during operation: recreated displayId=${created.displayId}")
        return SessionAccess(created, created.displayId)
    }

    private fun sessionRecreatedSuffix(displayId: Int?): String =
        displayId?.let {
            "\nsession_recreated: displayId=$it (previous screen state was lost; re-navigate if needed)"
        }.orEmpty()

    private fun sessionRecreatedPrefix(displayId: Int?): String =
        displayId?.let { "session_recreated: displayId=$it; " }.orEmpty()

    private fun withRecreatedPrefix(t: Throwable, displayId: Int?): Throwable {
        if (displayId == null || t is kotlinx.coroutines.CancellationException) return t
        return IllegalStateException(
            "session_recreated: displayId=$displayId; ${t.message ?: t.javaClass.simpleName}",
            t,
        )
    }

    suspend fun launch(packageName: String): String = opMutex.withLock {
        val access = sessionAccessLocked()
        val s = access.session
        val recreatedNote = sessionRecreatedSuffix(access.recreatedDisplayId)
        if (context.packageManager.getLaunchIntentForPackage(packageName) == null) {
            error("${sessionRecreatedPrefix(access.recreatedDisplayId)}App not installed: $packageName")
        }
        val service = requireBinder()
        if (!ensureDisplayAwake(service, s.displayId)) {
            error(
                "${sessionRecreatedPrefix(access.recreatedDisplayId)}$packageName was not launched: " +
                    consumeAwakeNotice().orEmpty()
            )
        }
        val awakeNote = consumeAwakeNotice()?.let { " [$it]" }.orEmpty()
        // r8 (Mika parity): occupancy guard + single-task reuse live shell-side. NEW_TASK only, so an
        // existing background task reparents here and finishDisplay hands the SAME task back to main.
        when (val code = service.startApp(s.displayId, packageName)) {
            0 -> {
                // r34.2 VF-8: 应用切换（切走或切回）是硬恢复事件，下一次 text 前必须做同通路探针
                if (s.launchedPackage != null && s.launchedPackage != packageName) {
                    s.focusProbeDue = true
                }
                if (s.launchedPackage != packageName) s.lastWindowActive = null
                s.launchedPackage = packageName
                markInput()
                "Launched $packageName on virtual display ${s.displayId} [r10]. Wait ~2s for the app to draw, then screenshot.$awakeNote$recreatedNote"
            }
            1 -> "REFUSED: $packageName is currently visible on the user's main screen. " +
                "Ask the user to switch to another app first, then retry launch (occupancy guard).$recreatedNote"
            2 -> error("${sessionRecreatedPrefix(access.recreatedDisplayId)}No launchable activity for $packageName")
            else -> error(
                "${sessionRecreatedPrefix(access.recreatedDisplayId)}launch failed on display ${s.displayId} " +
                    "(shell startApp=$code) [r10]"
            )
        }
    }

    /**
     * r41 #12: 输入/截图前检查电源状态并尽最大努力唤醒。
     * 返回 true 表示可继续注入。没有睡眠迹象就放行，STATE_UNKNOWN 也算（照常 poke）；
     * 睡着的先唤醒，唤醒后仍睡着返回 false，原因在 [awakeNotice]
     */
    private fun ensureDisplayAwake(service: IVirtualScreen, displayId: Int): Boolean {
        awakeNotice = null
        val before = runCatching { service.getDisplayState(displayId) }.getOrDefault(Display.STATE_UNKNOWN)
        if (!DisplayPowerPolicy.isAsleep(before)) {
            if (before == Display.STATE_UNKNOWN) runCatching { service.pokeDisplay(displayId) }
            return true
        }
        val after = runCatching { service.wakeDisplay(displayId) }.getOrDefault(before)
        val hasOwnDisplayGroup = runCatching { service.hasOwnDisplayGroup(displayId) }.getOrDefault(true)
        val outcome = DisplayPowerPolicy.wakeOutcome(before, after, hasOwnDisplayGroup)
        awakeNotice = outcome.notice
        return outcome.awake
    }

    /** 只读取虚拟屏的电源状态，不尝试唤醒；服务断开或读取失败时状态为 UNKNOWN */
    internal fun readDisplayPower(displayId: Int): DisplayPowerStatus {
        val unknown = DisplayPowerPolicy.readOnlyStatus(Display.STATE_UNKNOWN, hasOwnDisplayGroup = true)
        val service = binder ?: return unknown
        return runCatching {
            DisplayPowerPolicy.readOnlyStatus(
                service.getDisplayState(displayId), service.hasOwnDisplayGroup(displayId)
            )
        }.onFailure { Log.w(TAG, "read display power($displayId) failed", it) }.getOrDefault(unknown)
    }

    private fun consumeAwakeNotice(): String? = awakeNotice.also { awakeNotice = null }

    private suspend fun tapLocked(s: VirtualScreenSession, x: Int, y: Int): Boolean {
        val service = requireBinder()
        if (!ensureDisplayAwake(service, s.displayId)) return false
        val ok = service.injectTap(s.displayId, x, y)
        if (ok) {
            lastActionMark = ScreenActionMark(
                kind = "tap",
                x1 = x,
                y1 = y,
                x2 = x,
                y2 = y,
                label = "tap ($x, $y)",
                at = SystemClock.uptimeMillis(),
                rotation = currentRotation,
            )
            markInput()
        }
        return ok
    }

    suspend fun tap(x: Int, y: Int): VirtualScreenInputResult = opMutex.withLock {
        val access = sessionAccessLocked()
        val ok = tapLocked(access.session, x, y)
        val note = consumeAwakeNotice()
        VirtualScreenInputResult(ok, access.recreatedDisplayId, note = note)
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): VirtualScreenInputResult = opMutex.withLock {
        val access = sessionAccessLocked()
        val ms = durationMs.coerceIn(50L, 10_000L)
        val steps = 8
        val xs = IntArray(steps + 1) { x1 + (x2 - x1) * it / steps }
        val ys = IntArray(steps + 1) { y1 + (y2 - y1) * it / steps }
        val times = LongArray(steps + 1) { ms * it / steps }
        val service = requireBinder()
        val awake = ensureDisplayAwake(service, access.session.displayId)
        val note = consumeAwakeNotice()
        val ok = awake && service.injectStroke(access.session.displayId, xs, ys, times)
        if (ok) {
            lastActionMark = ScreenActionMark(
                kind = "swipe",
                x1 = x1,
                y1 = y1,
                x2 = x2,
                y2 = y2,
                label = "swipe ($x1, $y1) -> ($x2, $y2)",
                at = SystemClock.uptimeMillis(),
                rotation = currentRotation,
            )
            markInput()
        }
        VirtualScreenInputResult(ok, access.recreatedDisplayId, note = note)
    }

    suspend fun key(keyCode: Int): VirtualScreenInputResult = opMutex.withLock {
        val access = sessionAccessLocked()
        val s = access.session
        if (keyCode == KeyEvent.KEYCODE_POWER) {
            return@withLock VirtualScreenInputResult(
                ok = false,
                recreatedDisplayId = access.recreatedDisplayId,
                note = "KEYCODE_POWER is blocked on the virtual display (it would sleep the screen); use other navigation keys",
            )
        }
        val service = requireBinder()
        val awake = ensureDisplayAwake(service, s.displayId)
        val note = consumeAwakeNotice()
        val ok = if (!awake) {
            false
        } else if (keyCode == KeyEvent.KEYCODE_WAKEUP) {
            true
        } else {
            service.injectKey(s.displayId, keyCode, s.launchedPackage)
        }
        if (ok) markInput()
        VirtualScreenInputResult(ok, access.recreatedDisplayId, note = note)
    }

    private fun readFocus(service: IVirtualScreen, displayId: Int): FocusSnapshot? {
        val raw = runCatching { service.inspectFocus(displayId) }.getOrNull() ?: return null
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        if (obj["status"]?.jsonPrimitive?.contentOrNull != "ok") return null
        if (obj["found"]?.jsonPrimitive?.contentOrNull != "true") return null
        fun str(key: String) = obj[key]?.jsonPrimitive?.contentOrNull.orEmpty()
        fun bool(key: String) = obj[key]?.jsonPrimitive?.contentOrNull == "true"
        val cls = str("class")
        val resId = str("id").substringAfterLast('/')
        val field = listOfNotNull(
            cls.takeIf { it.isNotBlank() },
            resId.takeIf { it.isNotBlank() },
        ).joinToString("#")
        val text = str("text")
        val liveFocus = obj["live_focus"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
        val selectionStart = obj["selection_start"]?.jsonPrimitive?.intOrNull ?: -1
        val selectionEnd = obj["selection_end"]?.jsonPrimitive?.intOrNull ?: -1
        val bounds = (obj["bounds"] as? JsonArray)?.mapNotNull {
            it.jsonPrimitive.contentOrNull?.toIntOrNull()
        }?.takeIf { it.size == 4 }
        return FocusSnapshot(
            focused = bool("focused"),
            password = bool("password"),
            multiline = obj["multiline"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull(),
            text = text,
            textLength = str("text_length").toIntOrNull() ?: text.length,
            truncated = bool("truncated"),
            field = field,
            liveFocus = liveFocus,
            bounds = bounds,
            windowFocused = bool("window_focused"),
            windowActive = bool("window_active"),
            selectionStart = selectionStart,
            selectionEnd = selectionEnd,
        )
    }

    private fun FocusSnapshot.toPolicyFocus(): TextInputPolicy.FocusText = TextInputPolicy.FocusText(
        password = password,
        multiline = multiline,
        text = text,
        truncated = truncated,
        focused = focused,
        liveFocus = liveFocus,
        selectionStart = selectionStart,
        selectionEnd = selectionEnd,
    )

    private fun buildTextReport(
        plan: TextInputPolicy.TextInjectionPlan,
        before: FocusSnapshot?,
        after: FocusSnapshot?,
        verdict: TextInputPolicy.ReadbackVerdict,
        noteOverride: String? = null,
        focusProbe: TextInputPolicy.FocusProbe = TextInputPolicy.FocusProbe.SKIPPED,
    ): VirtualScreenTextReport {
        val mismatch = verdict.verify == "mismatch"
        return VirtualScreenTextReport(
            mode = plan.mode,
            policy = plan.policy,
            multiline = plan.multiline,
            injectedLength = plan.sent.length,
            newlinesFlattened = plan.newlinesFlattened,
            tabsFlattened = plan.tabsFlattened,
            crNormalized = plan.crNormalized,
            crLiteralNormalized = plan.crLiteralNormalized,
            verify = verdict.verify,
            applied = verdict.applied,
            beforeLength = before?.textLength,
            afterLength = after?.textLength,
            expectedPreview = if (mismatch) TextInputPolicy.preview(plan.sent) else null,
            actualPreview = if (mismatch) TextInputPolicy.preview(after?.text.orEmpty()) else null,
            field = before?.field?.ifBlank { null } ?: after?.field?.ifBlank { null },
            focusProbe = focusProbe.name,
            note = noteOverride ?: verdict.note,
        )
    }

    suspend fun text(text: String): VirtualScreenInputResult = opMutex.withLock {
        val access = sessionAccessLocked()
        val s = access.session
        val service = requireBinder()
        val awake = ensureDisplayAwake(service, s.displayId)
        val awakeNote = consumeAwakeNotice()
        if (!awake) {
            return@withLock VirtualScreenInputResult(false, access.recreatedDisplayId, note = awakeNote)
        }
        // r33 VF-1: 注入前先读焦点输入框的 multiline flag，注入后回读原文校验换行/制表符是否落地
        val before = readFocus(service, s.displayId)
        // r34.2 VF-8: 窗口从失焦/失活状态恢复是硬事件，置脏等待写撤探针（不靠时间窗口猜）
        before?.let {
            val active = it.windowFocused && it.windowActive
            if (s.lastWindowActive == false && active) s.focusProbeDue = true
            s.lastWindowActive = active
        }
        val plan = TextInputPolicy.plan(text, before?.multiline)
        val beforePolicy = before?.toPolicyFocus()
        if (plan.sent.isEmpty()) {
            val verdict = TextInputPolicy.emptyContentVerdict()
            val report = buildTextReport(plan, before, before, verdict, noteOverride = "empty_content")
            return@withLock VirtualScreenInputResult(true, access.recreatedDisplayId, report)
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val paste = plan.mode == "paste"
        // Android 10+ 后台读不到剪贴板会返回 null；读不到旧内容时不要还原成空串，否则会把用户的剪贴板清空。
        val oldClip = if (paste) runCatching { clipboard.primaryClip }.getOrNull() else null
        var clipBorrowed = false
        // r34.2 VF-8: 探针与正式注入必须同通路：严格按正式 plan.mode 决定 paste(Ctrl+V) 还是 keys(injectText)
        fun injectPayload(payload: String): Boolean = if (paste) {
            clipboard.setPrimaryClip(ClipData.newPlainText("qianwen", payload))
            clipBorrowed = true
            service.injectCtrlV(s.displayId, s.launchedPackage)
        } else {
            service.injectText(s.displayId, payload, s.launchedPackage)
        }
        fun injectOnce(): Boolean = injectPayload(plan.sent)
        var focusProbe = TextInputPolicy.FocusProbe.SKIPPED
        try {
            // r34.2 VF-8 / r35：写撤探针——只在恢复事件后首次注入前探；平时不探，回报 SKIPPED。
            // r35 四态：决定探但注入失败/读不到/异形变化 -> UNAVAILABLE；不归入 SKIPPED。
            if (s.focusProbeDue && TextInputPolicy.canProbeFocus(beforePolicy)) {
                val b = beforePolicy!!
                val sentinel = TextInputPolicy.FOCUS_PROBE_SENTINEL
                val expected = TextInputPolicy.textWithSentinel(b.text, b.selectionStart, sentinel)
                if (expected == null || !injectPayload(sentinel)) {
                    focusProbe = TextInputPolicy.FocusProbe.UNAVAILABLE
                } else {
                    markInput()
                    delay(if (paste) 700 else 250)
                    val probed = readFocus(service, s.displayId)
                    val probedPolicy = probed?.toPolicyFocus()
                    val probedText = probedPolicy?.takeIf { !it.password && !it.truncated }?.text
                    when (TextInputPolicy.classifyProbeReadback(b.text, expected, probedText)) {
                        TextInputPolicy.ProbeReadback.STALE -> {
                            // 哨兵没落地，字段保持原样，无需清理
                            focusProbe = TextInputPolicy.FocusProbe.STALE
                        }
                        TextInputPolicy.ProbeReadback.SENTINEL_LANDED -> {
                            var deleted = true
                            repeat(sentinel.length) {
                                val ok = runCatching {
                                    service.injectKey(s.displayId, KeyEvent.KEYCODE_DEL, s.launchedPackage)
                                }.getOrDefault(false)
                                if (!ok) deleted = false
                                delay(60)
                            }
                            if (deleted) markInput()
                            delay(250)
                            val restored = readFocus(service, s.displayId)
                            val restoredOk = restored != null && !restored.password &&
                                !restored.truncated && restored.text == b.text
                            focusProbe = TextInputPolicy.FocusProbe.LIVE
                            if (!restoredOk) {
                                // 探针证明了通路是通的，但哨兵没删干净：不能继续正式注入，避免把脏内容留在用户输入框
                                val report = buildTextReport(
                                    plan, before, restored,
                                    TextInputPolicy.ReadbackVerdict(
                                        "mismatch", "focus_probe_cleanup_failed", applied = false
                                    ),
                                    focusProbe = focusProbe,
                                )
                                return@withLock VirtualScreenInputResult(false, access.recreatedDisplayId, report)
                            }
                        }
                        TextInputPolicy.ProbeReadback.UNREADABLE -> {
                            val report = buildTextReport(
                                plan, before, probed,
                                TextInputPolicy.ReadbackVerdict(
                                    "mismatch", "focus_probe_readback_unavailable", applied = false
                                ),
                                focusProbe = TextInputPolicy.FocusProbe.UNAVAILABLE,
                            )
                            return@withLock VirtualScreenInputResult(false, access.recreatedDisplayId, report)
                        }
                        TextInputPolicy.ProbeReadback.UNEXPECTED -> {
                            val report = buildTextReport(
                                plan, before, probed,
                                TextInputPolicy.ReadbackVerdict(
                                    "mismatch", "focus_probe_unexpected_change", applied = false
                                ),
                                focusProbe = TextInputPolicy.FocusProbe.UNAVAILABLE,
                            )
                            return@withLock VirtualScreenInputResult(false, access.recreatedDisplayId, report)
                        }
                    }
                }
            }
            val injected = injectOnce()
            if (!injected) {
                // r35 VF-9: 无字段且前后都读不到 -> focus_not_found；有字段但注入接口失败 -> injection_failed
                val afterFailed = readFocus(service, s.displayId)
                val verdict = TextInputPolicy.injectionFailedVerdict(
                    beforePolicy, afterFailed?.toPolicyFocus()
                )
                val report = buildTextReport(
                    plan, before, afterFailed, verdict,
                    focusProbe = focusProbe,
                )
                return@withLock VirtualScreenInputResult(false, access.recreatedDisplayId, report)
            }
            markInput()
            // 粘贴后留足时间让目标 App 处理剪贴板；再回读焦点输入框原文（保留换行/制表符）
            delay(if (paste) 700 else 250)
            var after = readFocus(service, s.displayId)
            var verdict = TextInputPolicy.verify(plan.sent, beforePolicy, after?.toPolicyFocus())
            var noteOverride: String? = null
            // r34.2 VF-8 真值表：首次 mismatch 且字段原文严格一字未变 → 重读最新 bounds → 补一次 tap → 仅重试一次。
            // 不再看 before.focused（避免假聚焦布尔值把重试和 note 一起静默吞掉）；部分落地不重试。
            if (verdict.verify == "mismatch" &&
                TextInputPolicy.shouldRefocusRetry(plan.sent, beforePolicy, after?.toPolicyFocus())
            ) {
                val fresh = readFocus(service, s.displayId)
                val bounds = fresh?.bounds
                val sameField = fresh != null && fresh.field == before?.field
                if (sameField && bounds != null && bounds[2] > bounds[0] && bounds[3] > bounds[1]) {
                    val cx = (bounds[0] + bounds[2]) / 2
                    val cy = (bounds[1] + bounds[3]) / 2
                    if (tapLocked(s, cx, cy)) {
                        delay(300)
                        val retried = injectOnce()
                        if (retried) {
                            markInput()
                            delay(if (paste) 700 else 250)
                            val after2 = readFocus(service, s.displayId)
                            val verdict2 = TextInputPolicy.verify(
                                plan.sent, beforePolicy, after2?.toPolicyFocus()
                            )
                            after = after2
                            verdict = verdict2
                            // 重试后：match 才算 refocus_retry；仍一字未变=幻影；已变但仍 mismatch=原 mismatch（note=null）
                            noteOverride = TextInputPolicy.retryNote(beforePolicy, after2?.toPolicyFocus(), verdict2)
                        }
                    }
                }
            }
            // r33.1 VF-7: 读不到焦点输入框（focus_not_found / focus_lost_after_injection）说明按键没有落点，
            // 不能报成功；其他 mismatch 也返回失败；密码框/截断仍按“已尝试但无法判定”返回。
            val ok = when (verdict.verify) {
                "mismatch", "not_sent" -> false
                "unavailable" -> verdict.applied != false
                else -> true
            }
            if (ok) s.focusProbeDue = false
            val report = buildTextReport(plan, before, after, verdict, noteOverride, focusProbe)
            VirtualScreenInputResult(ok, access.recreatedDisplayId, report, note = awakeNote)
        } finally {
            if (clipBorrowed && oldClip != null) {
                runCatching { clipboard.setPrimaryClip(oldClip) }
            }
        }
    }

    suspend fun showPreview(): Boolean = opMutex.withLock {
        val s = session ?: return@withLock false
        currentRotation = queryRotation(s)
        val aspect = logicalAspect(s)
        val ok = VirtualScreenPreview.show(context, preview, aspect)
        if (ok) {
            scheduleFrame()
            frameHandler?.post { refreshPreviewNow() }
        }
        ok
    }

    suspend fun hidePreview() {
        opMutex.withLock {
            VirtualScreenPreview.hideAwait()
            _preview.value = null
        }
    }

    /** r9: live task-stack dump across all displays, works without an active session. */
    suspend fun listTasks(): String = opMutex.withLock { ensureBinder().listTasks() }

    /** r10: user switch (local tools page). Off = keep screen+preview after the turn. */
    private val prefs = context.getSharedPreferences("vscreen", Context.MODE_PRIVATE)
    var autoDestroyEnabled: Boolean
        get() = prefs.getBoolean("auto_destroy", true)
        set(value) {
            prefs.edit().putBoolean("auto_destroy", value).apply()
        }

    /** r32 VR-2: 移交前等 idle / 关弹窗 / 滚回顶部（默认开，保留 prefs 开关供后续设置页接入）。 */
    var handoffCleanupEnabled: Boolean
        get() = prefs.getBoolean("handoff_cleanup", true)
        set(value) {
            prefs.edit().putBoolean("handoff_cleanup", value).apply()
        }

    /** r32 VR-3: 跑腿新开的 App 移交后 finish 掉，不留在 recents。 */
    var recentsHygieneEnabled: Boolean
        get() = prefs.getBoolean("handoff_recents_hygiene", true)
        set(value) {
            prefs.edit().putBoolean("handoff_recents_hygiene", value).apply()
        }

    /** r32 VR-4: 主屏前台 App 未变化时静默销毁，不移动任务、不抢焦点。 */
    var handoffFocusGuardEnabled: Boolean
        get() = prefs.getBoolean("handoff_focus_guard", true)
        set(value) {
            prefs.edit().putBoolean("handoff_focus_guard", value).apply()
        }

    private fun handoffFlags(): Int {
        var flags = 0
        if (handoffCleanupEnabled) {
            flags = flags or HandoffPolicy.FLAGS_CLEANUP
        }
        if (recentsHygieneEnabled) flags = flags or HandoffPolicy.FLAG_RECENTS_HYGIENE
        if (handoffFocusGuardEnabled) flags = flags or HandoffPolicy.FLAG_FOCUS_GUARD
        return flags
    }

    /** Called at assistant turn end: never keep a virtual screen alive between tasks. */
    suspend fun autoDestroy() {
        if (!autoDestroyEnabled) {
            if (session != null) {
                Log.i(TAG, "turn ended: keeping virtual screen (auto-destroy switch off)")
            }
            return
        }
        opMutex.withLock {
            if (session != null) {
                destroyLocked()
                Log.i(TAG, "turn ended: auto-destroyed virtual screen; ${lastFinishSummary ?: "no summary"}")
            }
        }
    }

    /** On bind failure, pull recent crash/shizuku lines via Shizuku shell so the error self-diagnoses. */
    private fun collectLogcat(): String = runCatching {
        // Shizuku.newProcess is private in api 13.x; reflect it (library class, not hidden framework API)
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java
        ).apply { isAccessible = true }
        val process = method.invoke(null, arrayOf("logcat", "-d", "-t", "400"), null, null) as Process
        // r13: 后台线程排空输出 + 等进程退出（最多 2s），避免子进程卡住时永久阻塞
        val out = StringBuilder()
        val drain = Thread {
            runCatching {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        synchronized(out) {
                            if (out.length < 64_000) out.append(buf, 0, n)
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        val finished = process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        drain.join(300)
        synchronized(out) { out.toString() }.lines().filter {
            it.contains("AndroidRuntime") || it.contains("FATAL") || it.contains("vscreen") ||
                it.contains("Shizuku") || it.contains("rikkahub")
        }.takeLast(14).joinToString("\n")
    }.getOrDefault("")

    private suspend fun requireBinder(): IVirtualScreen = ensureBinder()
}