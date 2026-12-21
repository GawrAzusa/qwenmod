package me.rerere.rikkahub.companion

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max

private const val TAG = "CompanionOverlay"

/** MOD r18.1: 弹幕层当前可见弹幕的屏幕坐标快照，用于抽帧后把自身弹幕从模型输入里抹掉 */
data class DanmakuMaskSnapshot(
    val viewWidth: Int,
    val viewHeight: Int,
    val originX: Int,
    val originY: Int,
    val rects: List<RectF>,
)

/**
 * MOD r16: 全屏透明弹幕层。
 * 只画在画面上半区（12%~45%），不拦截触摸；白字黑描边 + 小「千」徽标，从右往左匀速滚动。
 */
class CompanionDanmakuOverlay(context: Context) {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var view: DanmakuView? = null

    fun show(): Boolean {
        if (view != null) return true
        val danmakuView = DanmakuView(appContext)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // MOD r25 (审计一类)：全屏悬浮层原来 alpha=1.0，能把用户当前界面完全盖住做钓鱼
            // （"看起来还是原 app，其实点的是弹幕层"）。压到系统触摸遮蔽上限（Android 默认 0.8），
            // 保证底下内容始终可见；上层 API 拿不到真实上限时按 0.8 兜底。
            alpha = 0.8f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        return runCatching {
            windowManager.addView(danmakuView, params)
            view = danmakuView
            true
        }.onFailure {
            Log.w(TAG, "add overlay view failed", it)
        }.getOrDefault(false)
    }

    fun addDanmaku(text: String) {
        val current = view ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            current.addDanmaku(text)
        } else {
            current.post { current.addDanmaku(text) }
        }
    }

    fun clear() {
        val current = view ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) current.clear() else current.post { current.clear() }
    }

    /**
     * MOD r18.1: 取当前所有可见弹幕的精确包围框（主线程计算，最多等 150ms）。
     * 抽帧后按快照把模型输入里的自身弹幕抹掉，彻底避免模型识别/吐槽自己的弹幕，不依赖系统单应用采集。
     */
    fun snapshotMaskSnapshot(): DanmakuMaskSnapshot? {
        val current = view ?: return null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return current.snapshotMaskSnapshot()
        }
        val latch = CountDownLatch(1)
        var result: DanmakuMaskSnapshot? = null
        val posted = mainHandler.post {
            result = current.snapshotMaskSnapshot()
            latch.countDown()
        }
        if (!posted) return null
        return try {
            if (latch.await(150, TimeUnit.MILLISECONDS)) result else null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    fun hide() {
        val current = view ?: return
        view = null
        runCatching { windowManager.removeView(current) }
            .onFailure { Log.w(TAG, "remove overlay view failed", it) }
    }
}

private class DanmakuView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private val mainTextSize = 16f * scaledDensity
    private val badgeHeight = 18f * density
    private val badgeGap = 6f * density
    private val badgePadH = 4f * density
    private val rightGap = 24f * density
    private val fadePx = 40f * density
    private val badgeCorner = 5f * density

    private val mainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xF2FFFFFF.toInt()
        textSize = mainTextSize
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.LEFT
    }
    private val strokePaint = Paint(mainPaint).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeJoin = Paint.Join.ROUND
        color = 0xCC000000.toInt()
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6505BD6.toInt()
        style = Paint.Style.FILL
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 10f * scaledDensity
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.LEFT
    }

    private data class Item(
        val text: String,
        val lane: Int,
        val startMs: Long,
        val badgeWidth: Float,
        val mainWidth: Float,
        val totalWidth: Float,
        val speedPxPerSec: Float,
    )

    private val items = ArrayList<Item>(4)
    private val recentTexts = ArrayDeque<String>()
    private var nextLane = 0

    fun addDanmaku(text: String) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        if (width <= 0 || height <= 0) {
            post { addDanmaku(cleaned) }
            return
        }
        if (recentTexts.takeLast(4).any { it == cleaned }) return

        val now = SystemClock.uptimeMillis()
        val badgeTextWidth = badgeTextPaint.measureText("千")
        val badgeWidth = badgeTextWidth + badgePadH * 2f
        val mainWidth = max(mainPaint.measureText(cleaned), 0f)
        val totalWidth = badgeWidth + badgeGap + mainWidth

        var chosenLane = -1
        for (offset in 0 until LANE_COUNT) {
            val lane = (nextLane + offset) % LANE_COUNT
            val busy = items.any { item ->
                item.lane == lane &&
                    (width - item.speedPxPerSec * (now - item.startMs) / 1000f + item.totalWidth) > width - rightGap
            }
            if (!busy) {
                chosenLane = lane
                break
            }
        }
        if (chosenLane < 0) {
            Log.d(TAG, "all lanes busy, drop: $cleaned")
            return
        }

        nextLane = (chosenLane + 1) % LANE_COUNT
        val speed = max(width / 8.5f, 60f * density)
        items.add(
            Item(
                text = cleaned,
                lane = chosenLane,
                startMs = now,
                badgeWidth = badgeWidth,
                mainWidth = mainWidth,
                totalWidth = totalWidth,
                speedPxPerSec = speed,
            )
        )
        while (recentTexts.size >= 20) recentTexts.removeFirst()
        recentTexts.addLast(cleaned)
        invalidate()
    }

    fun clear() {
        items.clear()
        invalidate()
    }

    fun snapshotMaskSnapshot(): DanmakuMaskSnapshot? {
        val viewWidth = width
        val viewHeight = height
        if (viewWidth <= 0 || viewHeight <= 0) return null
        val location = IntArray(2)
        getLocationOnScreen(location)
        if (items.isEmpty()) {
            return DanmakuMaskSnapshot(viewWidth, viewHeight, location[0], location[1], emptyList())
        }
        val now = SystemClock.uptimeMillis()
        val w = viewWidth.toFloat()
        val h = viewHeight.toFloat()
        val bandTop = h * 0.12f
        val bandBottom = h * 0.45f
        val laneHeight = ((bandBottom - bandTop).coerceAtLeast(1f)) / LANE_COUNT
        val pad = 4f * density
        val strokePad = strokePaint.strokeWidth + pad
        val rects = ArrayList<RectF>(items.size)
        for (item in items) {
            val x = w - item.speedPxPerSec * (now - item.startMs) / 1000f
            if (x + item.totalWidth < 0f || x > w) continue
            val centerY = bandTop + item.lane * laneHeight + laneHeight / 2f
            // 与 drawItem 保持同一套几何：按徽标和文字真实上下边界收紧遮罩，减少修补面积
            val baseline = centerY - (mainPaint.ascent() + mainPaint.descent()) / 2f
            val badgeTop = centerY - badgeHeight / 2f
            val badgeBottom = centerY + badgeHeight / 2f
            val top = (minOf(badgeTop, baseline + mainPaint.ascent()) - strokePad).coerceAtLeast(0f)
            val bottom = (maxOf(badgeBottom, baseline + mainPaint.descent()) + strokePad).coerceAtMost(h)
            val left = (x - pad).coerceAtLeast(0f)
            val right = (x + item.totalWidth + pad).coerceAtMost(w)
            if (right > left && bottom > top) {
                rects.add(RectF(left, top, right, bottom))
            }
        }
        return DanmakuMaskSnapshot(viewWidth, viewHeight, location[0], location[1], rects)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) {
            items.clear()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (items.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        val w = width.toFloat()
        if (w <= 0f || height <= 0) return

        val bandTop = height * 0.12f
        val bandBottom = height * 0.45f
        val laneHeight = ((bandBottom - bandTop).coerceAtLeast(1f)) / LANE_COUNT

        val iterator = items.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            val x = w - item.speedPxPerSec * (now - item.startMs) / 1000f
            if (x + item.totalWidth < 0f) {
                iterator.remove()
                continue
            }
            drawItem(canvas, item, x, bandTop, laneHeight, w)
        }
        if (items.isNotEmpty()) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawItem(
        canvas: Canvas,
        item: Item,
        x: Float,
        bandTop: Float,
        laneHeight: Float,
        screenWidth: Float,
    ) {
        val centerY = bandTop + item.lane * laneHeight + laneHeight / 2f
        val baseline = centerY - (mainPaint.ascent() + mainPaint.descent()) / 2f
        val fade = when {
            x > screenWidth - fadePx -> ((screenWidth - x) / fadePx).coerceIn(0f, 1f)
            x + item.totalWidth < fadePx -> ((x + item.totalWidth) / fadePx).coerceIn(0f, 1f)
            else -> 1f
        }
        val alpha = (fade * 255f).toInt().coerceIn(0, 255)

        val badgeLeft = x
        val badgeTop = centerY - badgeHeight / 2f
        val badgeRight = badgeLeft + item.badgeWidth
        badgeBgPaint.alpha = (alpha * 0.82f).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(
            badgeLeft,
            badgeTop,
            badgeRight,
            badgeTop + badgeHeight,
            badgeCorner,
            badgeCorner,
            badgeBgPaint,
        )
        badgeTextPaint.alpha = alpha
        val badgeBaseline = centerY - (badgeTextPaint.ascent() + badgeTextPaint.descent()) / 2f
        canvas.drawText("千", badgeLeft + badgePadH, badgeBaseline, badgeTextPaint)

        val textX = badgeRight + badgeGap
        strokePaint.alpha = (alpha * 0.86f).toInt().coerceIn(0, 255)
        mainPaint.alpha = alpha
        canvas.drawText(item.text, textX, baseline, strokePaint)
        canvas.drawText(item.text, textX, baseline, mainPaint)
    }

    companion object {
        private const val LANE_COUNT = 4
    }
}