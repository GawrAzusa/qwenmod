package me.rerere.rikkahub.vscreen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.WindowManager
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * MOD 3.4.3 (r6): floating live preview of the background virtual screen.
 * Gestures: drag = move, pinch = resize (80-360dp wide), double-tap = toggle 120/220dp,
 * long-press = hide (preview_on brings it back). Only touches inside the window are consumed;
 * the main screen outside it is unaffected.
 *
 * MOD r12: all window/view state is touched only on the main thread (show/hide dispatch onto [scope]),
 * so tool threads destroying the screen can no longer race with the main thread's view operations.
 *
 * MOD r13: show/hide await the main-thread result so callers know whether the window really attached;
 * preview aspect ratio follows the actual virtual display instead of a hard-coded 20:9; frame
 * collector accepts sequenced frames whose Bitmap is reused.
 */
object VirtualScreenPreview {
    /** 仅主线程写；帧线程读它决定要不要生成缩略图 */
    @Volatile
    var isActive: Boolean = false
        private set

    // Main-thread only (access through show/hide which hop onto Main)
    private var view: ImageView? = null
    private var params: WindowManager.LayoutParams? = null
    private var wm: WindowManager? = null
    private var job: Job? = null
    private var widthPx = 0
    private var minWidthPx = 0
    private var maxWidthPx = 0
    private var smallPx = 0
    private var mediumPx = 0
    private var aspectRatio = 2400f / 1080f
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** r13: suspend 并返回窗口是否真的 addView 成功；失败时不会误报开启 */
    suspend fun show(
        context: Context,
        frames: StateFlow<VirtualScreenFrame?>,
        aspect: Float,
    ): Boolean {
        if (!Settings.canDrawOverlays(context)) return false
        val appContext = context.applicationContext
        return withContext(Dispatchers.Main.immediate) {
            hideLocked()
            val manager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val density = appContext.resources.displayMetrics.density
            minWidthPx = (80 * density).toInt()
            maxWidthPx = (360 * density).toInt()
            smallPx = (120 * density).toInt()
            mediumPx = (220 * density).toInt()
            widthPx = smallPx
            aspectRatio = aspect.takeIf { it.isFinite() && it > 0.05f } ?: (2400f / 1080f)
            val image = ImageView(appContext).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(Color.BLACK)
            }
            val lp = WindowManager.LayoutParams(
                widthPx, heightOf(widthPx),
                if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = (8 * density).toInt()
                y = (48 * density).toInt()
            }
            attachGestures(appContext, image, lp, manager)
            if (runCatching { manager.addView(image, lp) }.isFailure) return@withContext false
            view = image
            params = lp
            wm = manager
            isActive = true
            job = scope.launch {
                frames.collect { frame ->
                    if (frame != null) view?.setImageBitmap(frame.bitmap)
                }
            }
            true
        }
    }

    private fun heightOf(width: Int): Int = (width * aspectRatio).roundToInt().coerceAtLeast(1)

    private fun applySize(lp: WindowManager.LayoutParams, width: Int) {
        widthPx = width.coerceIn(minWidthPx, maxWidthPx)
        lp.width = widthPx
        lp.height = heightOf(widthPx)
        runCatching { view?.let { wm?.updateViewLayout(it, lp) } }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachGestures(
        context: Context,
        image: ImageView,
        lp: WindowManager.LayoutParams,
        manager: WindowManager,
    ) {
        val density = context.resources.displayMetrics.density
        val slop = (8 * density).toInt()
        var pinchStartWidth = 0
        val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    pinchStartWidth = widthPx
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    applySize(lp, (pinchStartWidth * detector.scaleFactor).roundToInt())
                    return true
                }
            },
        )
        val gestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    applySize(lp, if (widthPx > (smallPx + mediumPx) / 2) smallPx else mediumPx)
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    hide()
                }
            },
        )
        var lastRawX = 0f
        var lastRawY = 0f
        var dragging = false
        image.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    dragging = false
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!scaleDetector.isInProgress && event.pointerCount == 1) {
                        val dx = event.rawX - lastRawX
                        val dy = event.rawY - lastRawY
                        if (dragging || abs(dx) > slop || abs(dy) > slop) {
                            dragging = true
                            // gravity END: x is the offset from the right edge
                            lp.x = (lp.x - dx).roundToInt().coerceAtLeast(0)
                            lp.y = (lp.y + dy).roundToInt().coerceAtLeast(0)
                            runCatching { manager.updateViewLayout(image, lp) }
                            lastRawX = event.rawX
                            lastRawY = event.rawY
                        }
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
            }
            true
        }
    }

    /** r15: 虚拟屏旋转（横竖屏切换）时更新浮窗预览宽高比 */
    fun updateAspect(aspect: Float) {
        if (!aspect.isFinite() || aspect <= 0.05f) return
        scope.launch {
            if (view == null || params == null) return@launch
            aspectRatio = aspect
            val lp = params ?: return@launch
            lp.height = heightOf(lp.width)
            runCatching { wm?.updateViewLayout(view, lp) }
        }
    }

    /** 主线程上执行：移除预览窗并停止收帧 */
    private fun hideLocked() {
        isActive = false
        job?.cancel()
        job = null
        val v = view
        view = null
        params = null
        val manager = wm
        wm = null
        if (v != null) runCatching { manager?.removeViewImmediate(v) }
    }

    /** r13: 等待主线程真正移除窗口（destroy 时用），避免异步残留 */
    suspend fun hideAwait() {
        withContext(Dispatchers.Main.immediate) { hideLocked() }
    }

    /** 长按手势里调用（在主线程上会立即执行） */
    fun hide() {
        scope.launch { hideLocked() }
    }
}