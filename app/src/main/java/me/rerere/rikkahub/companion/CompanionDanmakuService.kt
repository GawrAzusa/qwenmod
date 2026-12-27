package me.rerere.rikkahub.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantScreenShareController
import me.rerere.rikkahub.assistant.AssistantShareConsent
import me.rerere.rikkahub.assistant.assistantJpeg
import me.rerere.rikkahub.data.ai.UsageRecorder
import me.rerere.rikkahub.data.ai.UsageSource
import me.rerere.rikkahub.data.ai.UsageTag
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.CompanionPrefs
import org.koin.android.ext.android.inject
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/**
 * MOD r16: AI 陪看弹幕前台服务。
 *
 * 流程：MediaProjection 系统内录每 3 秒抽一帧 → 裁掉顶部弹幕区后跑 ML Kit 中文 OCR →
 * 关键帧 + OCR 文字交给当前会话的视觉模型生成一条 30 字内短弹幕 → 全屏透明弹幕层滚过。
 * 不再识别语音；OCR 只是附加信息，是否调用视觉模型由画面变化和密度决定，不以 OCR 是否为空为前提。
 */
class CompanionDanmakuService : Service() {
    companion object {
        private const val TAG = "CompanionDanmaku"
        private const val CHANNEL_ID = "companion_danmaku"
        const val NOTIFICATION_ID = 0x43444D4B
        private const val ACTION_START = "me.rerere.rikkahub.action.COMPANION_DANMAKU_START"
        private const val ACTION_STOP = "me.rerere.rikkahub.action.COMPANION_DANMAKU_STOP"
        private const val ACTION_PAUSE = "me.rerere.rikkahub.action.COMPANION_DANMAKU_PAUSE"
        private const val ACTION_RESUME = "me.rerere.rikkahub.action.COMPANION_DANMAKU_RESUME"
        private const val EXTRA_RESULT_CODE = "result_code"
        internal const val EXTRA_RESULT_DATA = "result_data"
        internal var assistantSharing = false
            private set
        private const val CAPTURE_INTERVAL_MS = 3_000L
        private const val FIRST_CAPTURE_DELAY_MS = 1_200L
        private const val LLM_TIMEOUT_MS = 15_000L
        private const val SUMMARY_TIMEOUT_MS = 20_000L
        private const val WATCH_MEMORY_WINDOW_MS = 90_000L
        private const val MAX_WATCH_ENTRIES = 24
        private const val MIN_WATCH_ENTRIES = 8
        private const val OCR_MAX_CHARS = 600
        private const val THUMB_SIZE = 16

        private val RUNNING = AtomicBoolean(false)
        val isRunning: Boolean get() = RUNNING.get()

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, CompanionDanmakuService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, CompanionDanmakuService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        fun pause(context: Context) {
            val intent = Intent(context, CompanionDanmakuService::class.java).apply {
                action = ACTION_PAUSE
            }
            runCatching { context.startService(intent) }
        }

        fun resume(context: Context) {
            val intent = Intent(context, CompanionDanmakuService::class.java).apply {
                action = ACTION_RESUME
            }
            runCatching { context.startService(intent) }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureLock = Any()
    private val stateLock = Any()
    private val settingsStore: SettingsStore by inject()
    private val providerManager: ProviderManager by inject()
    private val usageRecorder: UsageRecorder by inject()
    private val chatService: ChatService by inject()

    private var recognizer: TextRecognizer? = null
    private var overlay: CompanionDanmakuOverlay? = null
    private var projection: MediaProjection? = null

    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    @Volatile
    private var imageReader: ImageReader? = null
    private var captureJob: Job? = null
    private var summaryJob: Job? = null
    private var foregroundStarted = false
private var shareSession: AssistantScreenShareController.Session? = null
    private var shareId: String? = null
    @Volatile
    private var running = false

    @Volatile
    private var paused = false

    @Volatile
    private var stopping = false
    private var sessionToken = 0

    private var config = CompanionDanmakuConfig()

    @Volatile
    private var lastAttemptAt = 0L

    // MOD r18.4: 复用缩略图采样缓冲，避免每帧 createScaledBitmap + 两次 IntArray 分配
    @Volatile
    private var previousThumb: IntArray? = null
    private val currentThumb = IntArray(THUMB_SIZE * THUMB_SIZE)
    private var thumbRowPixels = IntArray(0)
    private var thumbColMap = IntArray(0)
    private val thumbColR = IntArray(THUMB_SIZE)
    private val thumbColG = IntArray(THUMB_SIZE)
    private val thumbColB = IntArray(THUMB_SIZE)
    private val thumbColCount = IntArray(THUMB_SIZE)
    private val jpegOut = ByteArrayOutputStream()
    private var lastDisplayWidth = 0
    private var lastDisplayHeight = 0
    private var displayListenerRegistered = false
    private var sessionStartedAtElapsed = 0L
    private val recentComments = ArrayDeque<String>()
    private val recentOcr = ArrayDeque<String>()
    private val watchEntries = ArrayDeque<CompanionWatchEntry>()

    // MOD r18.3: 每次会话创建独立回调并校验 projection 身份，避免旧 projection 的迟到 onStop 误停新会话
    private var projectionCallback: MediaProjection.Callback? = null

    private val displayChangeRunnable = Runnable {
        if (running) recreateVirtualDisplay()
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || !running) return
            // 等系统把新方向/新尺寸落稳后再查；recreateVirtualDisplay 内部发现宽高没变会直接跳过
            mainHandler.removeCallbacks(displayChangeRunnable)
            mainHandler.postDelayed(displayChangeRunnable, 250)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    private fun prepareDanmaku() {
        if (overlay != null) return
        // OCR 只是视觉模型的附加信息：即使 ML Kit 初始化异常也降级为纯视觉，不让服务在 onCreate 崩溃
        recognizer = runCatching {
            TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        }.onFailure {
            Log.e(TAG, "ml kit init failed, fallback to vision only", it)
        }.getOrNull()
        overlay = CompanionDanmakuOverlay(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(AssistantShareConsent.REQUEST_ID)
        if (intent?.action == AssistantShareConsent.START) {
            val owner = AssistantShareConsent.take(id)
            when {
                running || stopping -> owner?.failed(R.string.assistant_wake_share_busy)
                owner == null || id == null -> stopSelf(startId)
                else -> startAssistantShare(intent, id, owner)
            }
            return START_NOT_STICKY
        }
        if (shareSession != null) {
            if (intent?.action == AssistantShareConsent.STOP && id == shareId) stopSelfCleanly()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_START -> {
                prepareDanmaku()
                handleStart(intent)
            }
            ACTION_STOP -> {
                Log.i(TAG, "stop requested")
                if (running) {
                    requestStopWithSummary("user")
                } else if (!stopping) {
                    stopSelfCleanly()
                }
            }
            ACTION_PAUSE -> {
                if (!running || stopping) {
                    if (!stopping) stopSelf(startId)
                } else {
                    paused = true
                    overlay?.clear()
                    updateNotification()
                    Log.i(TAG, "paused")
                }
            }
            ACTION_RESUME -> {
                if (!running || stopping) {
                    if (!stopping) stopSelf(startId)
                } else {
                    paused = false
                    lastAttemptAt = 0L
                    previousThumb = null
                    updateNotification()
                    Log.i(TAG, "resumed")
                }
            }
            else -> {
                if (!running) stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "service destroyed")
        releaseSession(hideOverlay = true)
        runCatching { recognizer?.close() }
        recognizer = null
        serviceScope.cancel()
        if (foregroundStarted) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        super.onDestroy()
    }

    private fun enterForeground(notification: Notification): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundStarted = true
        }.onFailure {
            Log.e(TAG, "startForeground failed", it)
        }.isSuccess
    }

    // Separate mode: reuse the capture resources only, never the overlay, OCR, model or summary.
    private fun startAssistantShare(intent: Intent, id: String, owner: AssistantScreenShareController) {
        try {
            check(enterForeground(AssistantShareConsent.notification(this, CHANNEL_ID, id)))
            val data = checkNotNull(getResultData(intent))
            val manager = getSystemService(MediaProjectionManager::class.java)
            val current = checkNotNull(manager.getMediaProjection(android.app.Activity.RESULT_OK, data))
            projection = current
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (projection === current) stopSelfCleanly()
                }
            }
            projectionCallback = callback
            current.registerCallback(callback, mainHandler)
            sessionToken++
            shareId = id
            check(createCaptureResources())
            getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, mainHandler)
            displayListenerRegistered = true
            running = true
            assistantSharing = true
            val token = sessionToken
            shareSession = owner.beginSession(
                drain = { synchronized(captureLock) { imageReader?.acquireLatestImage()?.close() } },
                readFrame = { readAssistantFrame(token) },
                release = { if (projection === current) stopSelfCleanly() },
            )
            startCaptureLoop(shareSession)
        } catch (e: Exception) {
            Log.w(TAG, "Assistant projection failed", e)
            owner.failed(R.string.assistant_wake_share_start_failed)
            stopSelfCleanly()
        }
    }

    private fun handleStart(intent: Intent) {
        sessionToken += 1
        stopping = false
        config = CompanionDanmakuConfig.load(this)
        paused = false
        lastAttemptAt = 0L
        previousThumb = null
        synchronized(stateLock) {
            recentComments.clear()
            recentOcr.clear()
            watchEntries.clear()
        }
        sessionStartedAtElapsed = SystemClock.uptimeMillis()

        if (!enterForeground(buildNotification())) {
            stopSelf()
            return
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
        val resultData = getResultData(intent)
        if (resultCode != -1 && resultData == null) {
            failStart("缺少屏幕录制授权数据")
            return
        }
        if (resultCode == android.app.Activity.RESULT_CANCELED || resultData == null) {
            failStart("没有拿到屏幕录制授权")
            return
        }

        val settings = settingsStore.settingsFlow.value.takeUnless { it.init }
        val model = settings?.getCurrentChatModel()
        if (settings != null && (model == null || !model.inputModalities.contains(Modality.IMAGE))) {
            failStart(
                if (model == null) {
                    getString(R.string.companion_danmaku_need_model)
                } else {
                    getString(R.string.companion_danmaku_need_vision_model)
                }
            )
            return
        }

        releaseSession(hideOverlay = false)

        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        projection = runCatching { projectionManager.getMediaProjection(resultCode, resultData) }
            .onFailure { Log.e(TAG, "getMediaProjection failed", it) }
            .getOrNull()
        val mediaProjection = projection
        if (mediaProjection == null) {
            failStart("获取屏幕录制失败，请重新开启 AI 陪看")
            return
        }
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "media projection stopped by system")
                mainHandler.post {
                    if (projection === mediaProjection && running) {
                        requestStopWithSummary("system")
                    }
                }
            }
        }
        projectionCallback = callback
        mediaProjection.registerCallback(callback, mainHandler)

        if (overlay?.show() != true) {
            failStart(getString(R.string.companion_danmaku_need_overlay))
            return
        }

        running = true
        RUNNING.set(true)
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, mainHandler)
        displayListenerRegistered = true
        // 首次必须先建成功再跑抽帧循环；Android 14 起一个 MediaProjection 只允许 createVirtualDisplay 一次
        if (!createCaptureResources()) {
            failStart("屏幕录制初始化失败，请重新开启 AI 陪看")
            return
        }
        startCaptureLoop()
        updateNotification()
        Log.i(
            TAG,
            "started style=${config.style.name} density=${config.density.name} " +
                "model=${model?.modelId ?: settings?.getCurrentChatModel()?.modelId ?: "?"} " +
                "screen=${lastDisplayWidth}x$lastDisplayHeight"
        )
    }

    private fun getResultData(intent: Intent): Intent? {
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        return data
    }

    private fun failStart(message: String) {
        Log.w(TAG, "start failed: $message")
        mainHandler.post { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
        stopSelfCleanly()
    }

    private fun currentDisplayBounds(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            val real = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(real)
            if (real.widthPixels > 0 && real.heightPixels > 0) {
                return real.widthPixels to real.heightPixels
            }
        }
        return dm.widthPixels to dm.heightPixels
    }

    private fun createCaptureResources(): Boolean {
        val mediaProjection = projection ?: return false
        val (screenWidth, screenHeight) = currentDisplayBounds()
        if (screenWidth <= 0 || screenHeight <= 0) return false
        val scale = if (shareId == null) 1f else minOf(1f, 1440f / maxOf(screenWidth, screenHeight))
        val width = (screenWidth * scale).toInt().coerceAtLeast(1)
        val height = (screenHeight * scale).toInt().coerceAtLeast(1)
        val densityDpi = resources.displayMetrics.densityDpi
        val newReader = runCatching {
            ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        }.onFailure { Log.e(TAG, "create ImageReader failed", it) }.getOrNull() ?: return false

        var oldReader: ImageReader? = null
        var adopted = false
        try {
            synchronized(captureLock) {
                val existing = virtualDisplay
                if (existing == null) {
                    // 只在第一次创建虚拟显示；后续旋转/尺寸变化只 resize + setSurface，绝不再 createVirtualDisplay
                    val display = mediaProjection.createVirtualDisplay(
                        "companion-capture",
                        width,
                        height,
                        densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        newReader.surface,
                        null,
                        mainHandler,
                    )
                    if (display == null) return false
                    oldReader = imageReader
                    imageReader = newReader
                    virtualDisplay = display
                    adopted = true
                } else {
                    existing.resize(width, height, densityDpi)
                    oldReader = imageReader
                    existing.surface = newReader.surface
                    imageReader = newReader
                    adopted = true
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "create/resize virtual display failed", e)
        } finally {
            if (!adopted) {
                runCatching { newReader.close() }
            } else {
                oldReader?.let { runCatching { it.close() } }
            }
        }
        if (!adopted) return false
        lastDisplayWidth = screenWidth
        lastDisplayHeight = screenHeight
        Log.i(TAG, "virtual display ready ${width}x$height")
        return true
    }

    private fun recreateVirtualDisplay() {
        if (!running || projection == null) return
        val (w, h) = currentDisplayBounds()
        if (w == lastDisplayWidth && h == lastDisplayHeight) return
        Log.i(TAG, "resize virtual display for new bounds ${w}x$h")
        runCatching { createCaptureResources() }
            .onFailure { Log.e(TAG, "resize virtual display failed", it) }
    }

    private fun startCaptureLoop(share: AssistantScreenShareController.Session? = null) {
        captureJob?.cancel()
        val token = sessionToken
        captureJob = serviceScope.launch(Dispatchers.Default) {
            var first = true
            while (isActive && running && token == sessionToken) {
                delay(if (share != null) 400L else if (first) FIRST_CAPTURE_DELAY_MS else CAPTURE_INTERVAL_MS)
                first = false
                if (!running || token != sessionToken) break
                if (paused) continue
                val powerManager = getSystemService(PowerManager::class.java)
                if (!powerManager.isInteractive) continue

                try {
                    if (share != null) {
                        share.sample()
                        continue
                    }
                    val frame = readLatestBitmap(token) ?: continue
                    try {
                        // MOD r18.1: 全屏采集下自身弹幕会进画面，送 OCR/视觉模型前按弹幕层坐标抹掉
                        maskOwnDanmaku(frame)
                        processFrame(frame, token)
                    } finally {
                        if (!frame.isRecycled) frame.recycle()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "process frame failed", e)
                }
            }
        }
    }

    private fun readAssistantFrame(token: Int): ByteArray? {
        val frame = readLatestBitmap(token) ?: return null
        return try {
            frame.assistantJpeg()
        } finally {
            frame.recycle()
        }
    }

    // Keep the Image under the resize/teardown lock, but never suspend or encode under it.
    private fun readLatestBitmap(token: Int): Bitmap? = synchronized(captureLock) {
        if (!running || token != sessionToken) return@synchronized null
        // No image is held between reads, so maxImages=2 lets acquireLatestImage drop stale frames.
        imageReader?.acquireLatestImage()?.use { imageToBitmap(it) }
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val bmpWidth = image.width + rowPadding / pixelStride
        val bmp = Bitmap.createBitmap(bmpWidth, image.height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        bmp.copyPixelsFromBuffer(buffer)
        if (bmpWidth == image.width) return bmp
        val cropped = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        Canvas(cropped).drawBitmap(bmp, 0f, 0f, null)
        bmp.recycle()
        return cropped
    }

    /**
     * MOD r18.1: 不隐藏弹幕层、不加 FLAG_SECURE（避免黑屏/闪烁），而是在抽帧后根据弹幕层快照，
     * 把当前自己的弹幕包围框用邻近干净画面补丁覆盖（带羽化边缘），让视觉模型既看不到自身文字，
     * 也看不到明显的打码/模糊条；适用于 OEM 不提供单应用共享的设备。
     */
    private fun maskOwnDanmaku(frame: Bitmap) {
        val snapshot = overlay?.snapshotMaskSnapshot() ?: return
        if (snapshot.rects.isEmpty()) return
        if (snapshot.viewWidth <= 0 || snapshot.viewHeight <= 0) return
        if (!frame.isMutable || frame.width <= 0 || frame.height <= 0) return
        val originX = snapshot.originX
        val originY = snapshot.originY
        val maskRects = ArrayList<Rect>(snapshot.rects.size)
        for (rect in snapshot.rects) {
            val left = floor(rect.left + originX).toInt().coerceIn(0, frame.width - 1)
            val top = floor(rect.top + originY).toInt().coerceIn(0, frame.height - 1)
            val right = ceil(rect.right + originX).toInt().coerceIn(left + 1, frame.width)
            val bottom = ceil(rect.bottom + originY).toInt().coerceIn(top + 1, frame.height)
            if (right > left && bottom > top) {
                maskRects.add(Rect(left, top, right, bottom))
            }
        }
        if (maskRects.isEmpty()) return
        for (dst in maskRects) {
            val sourceTop = findCleanCloneTop(frame, dst, maskRects)
            if (sourceTop != null) {
                clonePatchFeathered(frame, dst, sourceTop)
            } else {
                fillPatchWithNeighborRows(frame, dst)
            }
        }
    }

    private fun findCleanCloneTop(frame: Bitmap, dst: Rect, all: List<Rect>): Int? {
        val rows = dst.height()
        val cols = dst.width()
        if (rows <= 0 || cols <= 0) return null
        fun isClean(top: Int): Boolean {
            if (top < 0 || top + rows > frame.height) return false
            val candidate = Rect(dst.left, top, dst.right, top + rows)
            if (Rect.intersects(candidate, dst)) return false
            return all.none { it != dst && Rect.intersects(candidate, it) }
        }
        // 优先紧邻下方（同一条轨道/下一轨之间的干净画面），其次上方，再逐步远一点找
        val below = dst.bottom + 2
        if (isClean(below)) return below
        val above = dst.top - rows - 2
        if (isClean(above)) return above
        var step = 1
        while (step <= 6) {
            val down = dst.bottom + rows * step + 2
            if (isClean(down)) return down
            val up = dst.top - rows * (step + 1) - 2
            if (isClean(up)) return up
            step++
        }
        return null
    }

    private fun clonePatchFeathered(frame: Bitmap, dst: Rect, sourceTop: Int) {
        val cols = dst.width()
        val rows = dst.height()
        if (cols <= 0 || rows <= 0) return
        val srcPixels = IntArray(cols * rows)
        val origPixels = IntArray(cols * rows)
        frame.getPixels(srcPixels, 0, cols, dst.left, sourceTop, cols, rows)
        frame.getPixels(origPixels, 0, cols, dst.left, dst.top, cols, rows)
        // 外围几像素做羽化，和周围画面自然过渡；矩形本身已预留 padding，边缘处不含弹幕文字。
        // 直接在 srcPixels 上原地混合，省掉一份等大的 IntArray。
        val feather = minOf(6, rows / 4, cols / 4).coerceAtLeast(1)
        for (y in 0 until rows) {
            val wy = minOf(y, rows - 1 - y)
            for (x in 0 until cols) {
                val d = minOf(wy, minOf(x, cols - 1 - x))
                if (d < feather) {
                    val w = (d + 1).toFloat() / (feather + 1).toFloat()
                    val idx = y * cols + x
                    srcPixels[idx] = blendArgb(srcPixels[idx], origPixels[idx], w)
                }
            }
        }
        frame.setPixels(srcPixels, 0, cols, dst.left, dst.top, cols, rows)
    }

    private fun blendArgb(src: Int, dst: Int, srcWeight: Float): Int {
        val dstWeight = 1f - srcWeight
        val a = ((src ushr 24 and 0xFF) * srcWeight + (dst ushr 24 and 0xFF) * dstWeight).toInt()
        val r = ((src ushr 16 and 0xFF) * srcWeight + (dst ushr 16 and 0xFF) * dstWeight).toInt()
        val g = ((src ushr 8 and 0xFF) * srcWeight + (dst ushr 8 and 0xFF) * dstWeight).toInt()
        val b = ((src and 0xFF) * srcWeight + (dst and 0xFF) * dstWeight).toInt()
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun fillPatchWithNeighborRows(frame: Bitmap, dst: Rect) {
        val cols = dst.width()
        val rows = dst.height()
        if (cols <= 0 || rows <= 0) return
        val topSrcY = (dst.top - 1).coerceAtLeast(0)
        val bottomSrcY = dst.bottom.coerceAtMost(frame.height - 1)
        val pixels = IntArray(cols * 2)
        frame.getPixels(pixels, 0, cols, dst.left, topSrcY, cols, 1)
        frame.getPixels(pixels, cols, cols, dst.left, bottomSrcY, cols, 1)
        val strip = Bitmap.createBitmap(pixels, cols, 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(frame)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(
            strip,
            null,
            RectF(dst.left.toFloat(), dst.top.toFloat(), dst.right.toFloat(), dst.bottom.toFloat()),
            paint,
        )
        strip.recycle()
    }

    private suspend fun processFrame(frame: Bitmap, token: Int) {
        if (!running || token != sessionToken) return
        val thumb = makeThumbLuma(frame)
        val diff = computeDiff(thumb)
        val now = SystemClock.uptimeMillis()
        val sinceLast = if (lastAttemptAt == 0L) Long.MAX_VALUE else now - lastAttemptAt
        val density = config.density
        val intervalReady = sinceLast >= density.minIntervalMs
        val sceneReady = diff >= density.sceneThreshold
        val due = lastAttemptAt == 0L || (intervalReady && (sceneReady || sinceLast >= density.maxIntervalMs))
        Log.i(
            TAG,
            "frame ${frame.width}x${frame.height} diff=${"%.1f".format(diff)} " +
                "since=${if (lastAttemptAt == 0L) "first" else sinceLast.toString()} due=$due"
        )
        if (!due) return
        if (!running || token != sessionToken) return

        lastAttemptAt = now

        val ocrText = try {
            ocrFrame(frame)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RedactedLog.w(TAG, "ocr failed", e)
            ""
        }
        if (!running || token != sessionToken) return
        val ocrSnippet = ocrText.take(300)
        if (ocrSnippet.isNotBlank()) {
            synchronized(stateLock) {
                if (token == sessionToken && running && recentOcr.lastOrNull() != ocrSnippet) {
                    recentOcr.addLast(ocrSnippet)
                    while (recentOcr.size > 3) recentOcr.removeFirst()
                }
            }
        }
        Log.i(TAG, "ocr chars=${ocrText.length} text=${ocrText.take(80).replace('\n', ' ')}")

        val observation = try {
            requestObservation(frame, ocrText, token)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RedactedLog.w(TAG, "request observation failed", e)
            null
        }
        if (!running || token != sessionToken) return
        if (observation == null) {
            val fallbackSee = ocrSnippet.take(80)
            if (fallbackSee.isNotBlank()) {
                synchronized(stateLock) {
                    if (token == sessionToken && running) {
                        rememberObservationLocked(
                            CompanionWatchEntry(
                                atElapsedMs = SystemClock.uptimeMillis(),
                                see = fallbackSee,
                                memory = "",
                                said = "",
                                ocrSnippet = ocrSnippet.take(160),
                            )
                        )
                    }
                }
            }
            Log.w(TAG, "no usable companion observation")
            return
        }
        val observedAt = SystemClock.uptimeMillis()
        val say = observation.say.take(CompanionPrompt.MAX_SAY_CHARS).trim()
        var accepted: String? = null
        var shouldLogDuplicate = false
        var shouldLogQuiet = false
        synchronized(stateLock) {
            if (token == sessionToken && running) {
                val duplicate = say.isNotBlank() && recentComments.takeLast(4).any { it == say }
                val chosen = say.takeIf { it.isNotBlank() && !duplicate }
                accepted = chosen
                rememberObservationLocked(
                    CompanionWatchEntry(
                        atElapsedMs = observedAt,
                        see = observation.see,
                        memory = observation.memory,
                        said = chosen.orEmpty(),
                        ocrSnippet = ocrText.take(160),
                    )
                )
                if (chosen != null) {
                    recentComments.addLast(chosen)
                    while (recentComments.size > 8) recentComments.removeFirst()
                } else if (say.isNotBlank()) {
                    shouldLogDuplicate = true
                } else {
                    shouldLogQuiet = true
                }
            }
        }
        val shown = accepted
        if (shown == null) {
            if (shouldLogDuplicate) {
                Log.i(TAG, "skip duplicate danmaku: $say")
            } else if (shouldLogQuiet) {
                Log.i(TAG, "quiet moment see=${observation.see.take(50)} memory=${observation.memory.take(50)}")
            }
            return
        }
        Log.i(TAG, "danmaku: $shown")
        withContext(Dispatchers.Main) {
            // 停止后立刻重开时，旧抽取协程不能把迟到的弹幕画到新会话的悬浮层上
            if (running && token == sessionToken && !paused) {
                overlay?.addDanmaku(shown)
            }
        }
    }

    private fun rememberObservationLocked(entry: CompanionWatchEntry) {
        val last = watchEntries.lastOrNull()
        if (
            last != null &&
            last.see == entry.see &&
            last.memory == entry.memory &&
            last.said == entry.said
        ) {
            // 连续相同观察（例如模型失败时重复 OCR 兜底）只保留最新时间，避免滚动记忆被重复项挤满
            watchEntries.removeLast()
        }
        watchEntries.addLast(entry)
        val cutoff = entry.atElapsedMs - WATCH_MEMORY_WINDOW_MS
        while (
            watchEntries.size > MAX_WATCH_ENTRIES ||
            (watchEntries.size > MIN_WATCH_ENTRIES && watchEntries.first().atElapsedMs < cutoff)
        ) {
            watchEntries.removeFirst()
        }
    }

    private fun makeThumbLuma(frame: Bitmap): IntArray {
        val w = frame.width
        val h = frame.height
        val out = currentThumb
        if (w <= 0 || h <= 0) {
            out.fill(0)
            return out
        }
        if (thumbRowPixels.size != w) {
            thumbRowPixels = IntArray(w)
            thumbColMap = IntArray(w) { x ->
                ((x.toLong() * THUMB_SIZE) / w).toInt().coerceIn(0, THUMB_SIZE - 1)
            }
        }
        val row = thumbRowPixels
        val colMap = thumbColMap
        val rSum = thumbColR
        val gSum = thumbColG
        val bSum = thumbColB
        val count = thumbColCount
        // r18.3: 自身弹幕已在 maskOwnDanmaku 中抹掉，不再粗暴屏蔽顶部 45%，
        // 让画面中上部的场景变化也能触发采样。
        // r18.4: 直接对原帧做 16x16 网格采样（每格取 3 行、整行一次 getPixels），
        // 结果与原 createScaledBitmap(16,16,filter=true) 的平均亮度近似；全程复用缓冲。
        for (ty in 0 until THUMB_SIZE) {
            rSum.fill(0)
            gSum.fill(0)
            bSum.fill(0)
            count.fill(0)
            val y0 = (ty.toLong() * h / THUMB_SIZE).toInt().coerceIn(0, h - 1)
            val y1 = (((ty + 1).toLong() * h + THUMB_SIZE - 1) / THUMB_SIZE)
                .toInt().coerceIn(y0 + 1, h)
            for (sample in 0 until 3) {
                val sy = when (sample) {
                    0 -> y0
                    1 -> (y0 + y1 - 1) / 2
                    else -> y1 - 1
                }
                frame.getPixels(row, 0, w, 0, sy, w, 1)
                for (x in 0 until w) {
                    val tx = colMap[x]
                    val p = row[x]
                    rSum[tx] += (p shr 16) and 0xFF
                    gSum[tx] += (p shr 8) and 0xFF
                    bSum[tx] += p and 0xFF
                    count[tx]++
                }
            }
            val base = ty * THUMB_SIZE
            for (tx in 0 until THUMB_SIZE) {
                val c = count[tx].coerceAtLeast(1)
                val r = rSum[tx] / c
                val g = gSum[tx] / c
                val b = bSum[tx] / c
                out[base + tx] = (r * 77 + g * 150 + b * 29) shr 8
            }
        }
        return out
    }

    private fun computeDiff(thumb: IntArray): Float {
        val previous = previousThumb
        if (previous == null || previous.size != thumb.size) {
            previousThumb = thumb.copyOf()
            return 255f
        }
        var sum = 0
        for (i in thumb.indices) {
            sum += kotlin.math.abs(thumb[i] - previous[i])
        }
        // thumb 是复用的 currentThumb，必须把像素拷进独立的 previousThumb 再返回
        System.arraycopy(thumb, 0, previous, 0, thumb.size)
        return sum.toFloat() / thumb.size
    }

    private suspend fun ocrFrame(frame: Bitmap): String {
        val textRecognizer = recognizer ?: return ""
        val crop = cropForOcr(frame) ?: return ""
        try {
            val input = InputImage.fromBitmap(crop, 0)
            val result = withContext(Dispatchers.Main) {
                textRecognizer.process(input).awaitTask()
            }
            return result.text.replace(Regex("\\s+"), " ").trim().take(OCR_MAX_CHARS)
        } finally {
            if (!crop.isRecycled) crop.recycle()
        }
    }

    private fun cropForOcr(frame: Bitmap): Bitmap? {
        val left = (frame.width * 0.02f).toInt()
        val top = (frame.height * 0.46f).toInt()
        val right = (frame.width * 0.98f).toInt()
        val bottom = (frame.height * 0.90f).toInt()
        val w = (right - left).coerceAtLeast(1)
        val h = (bottom - top).coerceAtLeast(1)
        if (left < 0 || top < 0 || left + w > frame.width || top + h > frame.height) return null
        val cropped = Bitmap.createBitmap(frame, left, top, w, h)
        val maxSide = 1400
        val scale = minOf(1f, maxSide.toFloat() / max(w, h))
        if (scale >= 0.99f) return cropped
        val scaled = Bitmap.createScaledBitmap(
            cropped,
            (w * scale).toInt().coerceAtLeast(1),
            (h * scale).toInt().coerceAtLeast(1),
            true,
        )
        cropped.recycle()
        return scaled
    }

    private suspend fun requestObservation(
        frame: Bitmap,
        ocrText: String,
        token: Int,
    ): CompanionObservation? {
        val settings = try {
            settingsStore.awaitLoaded()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            settingsStore.settingsFlow.value
        }
        val model = settings.getCurrentChatModel()
        if (model == null) {
            Log.w(TAG, "no chat model available")
            return null
        }
        if (!model.inputModalities.contains(Modality.IMAGE)) {
            Log.w(TAG, "current model does not support image input: ${model.modelId}")
            return null
        }
        val providerSetting = model.findProvider(settings.providers) ?: run {
            Log.w(TAG, "no provider found for model: ${model.modelId}")
            return null
        }
        val provider = usageRecorder.wrap(
            providerManager.getProviderByType(providerSetting),
            UsageTag(UsageSource.CHAT),
        )
        val imageDataUrl = frameToDataUrl(frame) ?: return null
        val currentConfig = config
        // MOD r17: 人格只取当前助手 systemPrompt 原文，任务与示例库由 CompanionPrompt 拼在后面
        val assistantPrompt = settings.getCurrentAssistant().systemPrompt
        var previousOcr = emptyList<String>()
        var watchSnapshot = emptyList<CompanionWatchEntry>()
        var commentSnapshot = emptyList<String>()
        val sessionStillActive = synchronized(stateLock) {
            if (token != sessionToken || !running) {
                false
            } else {
                previousOcr = if (ocrText.isNotBlank()) recentOcr.dropLast(1) else recentOcr.toList()
                watchSnapshot = watchEntries.toList()
                commentSnapshot = recentComments.toList()
                true
            }
        }
        if (!sessionStillActive) return null
        val userText = CompanionPrompt.buildUserPrompt(
            style = currentConfig.style,
            ocrText = ocrText,
            previousOcr = previousOcr,
            watchEntries = watchSnapshot,
            recentComments = commentSnapshot,
            nowElapsedMs = SystemClock.uptimeMillis(),
        )
        val messages = listOf(
            UIMessage.system(CompanionPrompt.buildSystemPrompt(assistantPrompt, currentConfig.style)),
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Image(url = imageDataUrl),
                    UIMessagePart.Text(userText),
                ),
            ),
        )
        val params = TextGenerationParams(
            model = model,
            temperature = 0.85f,
            maxTokens = 320,
            customHeaders = model.customHeaders,
            customBody = model.customBodies,
        )
        val result = try {
            withTimeoutOrNull(LLM_TIMEOUT_MS) {
                provider.generateText(
                    providerSetting = providerSetting,
                    messages = messages,
                    params = params,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RedactedLog.w(TAG, "llm request failed", e)
            null
        }
        val raw = result?.message?.toText()?.trim().orEmpty()
        if (raw.isBlank()) {
            Log.w(TAG, "empty llm response")
            return null
        }
        return CompanionPrompt.parseObservation(raw)
    }

    private suspend fun generateSummary(
        entries: List<CompanionWatchEntry>,
        comments: List<String>,
        startElapsedMs: Long,
        endElapsedMs: Long,
    ): String? {
        val settings = settingsStore.awaitLoaded()
        val model = settings.getCurrentChatModel() ?: return null
        val providerSetting = model.findProvider(settings.providers) ?: return null
        val provider = usageRecorder.wrap(
            providerManager.getProviderByType(providerSetting),
            UsageTag(UsageSource.CHAT),
        )
        val messages = listOf(
            UIMessage.system(CompanionPrompt.buildSummarySystemPrompt(settings.getCurrentAssistant().systemPrompt)),
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text(
                        CompanionPrompt.buildSummaryUserPrompt(
                            entries = entries,
                            comments = comments,
                            startElapsedMs = startElapsedMs,
                            endElapsedMs = endElapsedMs,
                        )
                    )
                ),
            ),
        )
        val params = TextGenerationParams(
            model = model,
            temperature = 0.7f,
            maxTokens = 500,
            customHeaders = model.customHeaders,
            customBody = model.customBodies,
        )
        val result = try {
            withTimeoutOrNull(SUMMARY_TIMEOUT_MS) {
                provider.generateText(
                    providerSetting = providerSetting,
                    messages = messages,
                    params = params,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RedactedLog.w(TAG, "summary request failed", e)
            null
        }
        val raw = result?.message?.toText()?.trim().orEmpty()
        if (raw.isBlank()) return null
        return CompanionPrompt.cleanSummary(raw).takeIf { it.isNotBlank() }
    }

    private fun frameToDataUrl(frame: Bitmap): String? {
        val maxSide = 1024
        val scale = minOf(1f, maxSide.toFloat() / max(frame.width, frame.height))
        val bmp = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(
                frame,
                (frame.width * scale).toInt().coerceAtLeast(1),
                (frame.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            frame
        }
        return try {
            jpegOut.reset()
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, 82, jpegOut)) return null
            val encoded = Base64.encodeToString(jpegOut.toByteArray(), Base64.NO_WRAP)
            "data:image/jpeg;base64,$encoded"
        } finally {
            if (bmp !== frame && !bmp.isRecycled) bmp.recycle()
        }
    }

    private fun releaseSession(hideOverlay: Boolean) {
        running = false
        RUNNING.set(false)
        mainHandler.removeCallbacks(displayChangeRunnable)
        captureJob?.cancel()
        captureJob = null
        shareSession?.ended()
        shareSession = null
        shareId = null
        assistantSharing = false
        if (displayListenerRegistered) {
            runCatching { getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener) }
            displayListenerRegistered = false
        }
        synchronized(captureLock) {
            virtualDisplay?.release()
            virtualDisplay = null
            imageReader?.close()
            imageReader = null
        }
        val p = projection
        val callback = projectionCallback
        projection = null
        projectionCallback = null
        if (p != null) {
            if (callback != null) runCatching { p.unregisterCallback(callback) }
            runCatching { p.stop() }
        }
        if (hideOverlay) {
            overlay?.hide()
        } else {
            overlay?.clear()
        }
    }

    /**
     * MOD r17: 停止陪看时先释放画面与弹幕，保留前台服务直到总结写完（最多 20 秒），
     * 生成失败用本地模板兜底，并把总结作为助手消息写入当前助手的「AI 陪看」会话。
     */
    private fun requestStopWithSummary(reason: String) {
        if (stopping) return
        if (!running) {
            stopSelfCleanly()
            return
        }
        val startElapsed = sessionStartedAtElapsed
        val endElapsed = SystemClock.uptimeMillis()
        val token = sessionToken
        stopping = true
        releaseSession(hideOverlay = true)
        val (entries, comments) = synchronized(stateLock) {
            watchEntries.toList() to recentComments.toList()
        }
        Log.i(TAG, "stop with summary reason=$reason entries=${entries.size} comments=${comments.size}")
        if (entries.isEmpty()) {
            finishStop(token)
            return
        }
        updateNotification()
        summaryJob = serviceScope.launch(Dispatchers.IO) {
            try {
                val generated = try {
                    generateSummary(entries, comments, startElapsed, endElapsed)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    RedactedLog.w(TAG, "summary generation failed", e)
                    null
                }
                val finalText = generated?.takeIf { it.isNotBlank() }
                    ?: CompanionPrompt.buildFallbackSummary(entries, comments, endElapsed - startElapsed)
                try {
                    val settings = settingsStore.awaitLoaded()
                    val assistantId = settings.getCurrentAssistant().id
                    val conversationId = CompanionPrefs.companionConversationId(
                        this@CompanionDanmakuService,
                        assistantId,
                    )
                    chatService.appendCompanionSummary(conversationId, finalText)
                    Log.i(TAG, "watch summary written to $conversationId (${finalText.length} chars)")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "write companion summary failed", e)
                }
            } finally {
                if (isActive) {
                    mainHandler.post { finishStop(token) }
                }
            }
        }
    }

    private fun finishStop(token: Int) {
        if (token != sessionToken || running) return
        stopSelfCleanly()
    }

    private fun stopSelfCleanly() {
        releaseSession(hideOverlay = true)
        if (foregroundStarted) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        stopSelf()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "AI 陪看弹幕", NotificationManager.IMPORTANCE_LOW).apply {
                description = "AI 陪看时的常驻控制条，可暂停或停止"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
    }

    private fun buildNotification(): Notification {
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.let { intent ->
            PendingIntent.getActivity(
                this,
                10,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val stopIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, CompanionDanmakuService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val toggleIntent = PendingIntent.getService(
            this,
            12,
            Intent(this, CompanionDanmakuService::class.java).apply {
                action = if (paused) ACTION_RESUME else ACTION_PAUSE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkahub)
            .setContentTitle(
                when {
                    stopping -> "正在整理陪看总结…"
                    paused -> "AI 陪看已暂停"
                    else -> "千千 AI 陪看中"
                }
            )
            .setContentText(
                if (stopping) {
                    "马上写入「AI 陪看」对话"
                } else {
                    "${config.style.label} · ${config.density.label}"
                }
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
        if (!stopping) {
            builder
                .addAction(0, if (paused) "继续" else "暂停", toggleIntent)
                .addAction(0, "停止", stopIntent)
        }
        return builder
            .apply { if (launch != null) setContentIntent(launch) }
            .build()
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        runCatching {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification())
        }.onFailure { Log.w(TAG, "update notification failed", it) }
    }

    private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result -> if (cont.isActive) cont.resume(result) }
        addOnFailureListener { error -> if (cont.isActive) cont.resumeWithException(error) }
        addOnCanceledListener { if (cont.isActive) cont.cancel() }
    }
}
