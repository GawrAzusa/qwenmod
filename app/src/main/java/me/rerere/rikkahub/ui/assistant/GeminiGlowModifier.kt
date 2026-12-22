package me.rerere.rikkahub.ui.assistant

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sin

internal val GeminiAssistantUiState.glowAlpha: Float
    get() = when {
        phase == AssistantPhase.LISTENING -> 0.55f + 0.30f * audioLevel.coerceIn(0f, 1f)
        generating -> 0.65f
        else -> 0.21f
    }

internal fun computeGlowAlphas(strength: Float, phase: Float): Pair<Int, Int> {
    // Two breaths per gradient orbit; keep the border visible at the trough.
    val breath = 0.82f + 0.18f * sin(phase * 4.0 * PI).toFloat()
    val modulated = (strength * breath).coerceIn(0f, 1f)
    val edge = (0.46f + modulated * 0.54f).coerceIn(0f, 1f)
    return (modulated * 255f).roundToInt() to (edge * 255f).roundToInt()
}

@Composable
internal fun Modifier.geminiGlow(radius: Dp, state: GeminiAssistantUiState): Modifier {
    val phase by rememberInfiniteTransition(label = "spectrum").animateFloat(
        0f, 1f, infiniteRepeatable(tween(5400, easing = LinearEasing)), label = "shimmer",
    )
    val strength by animateFloatAsState(state.glowAlpha, spring(stiffness = 360f), label = "voice glow")
    return drawWithCache {
        val corner = radius.toPx().coerceAtMost(size.minDimension / 2)
        val span = size.width.coerceAtLeast(1f)
        val gradient = LinearGradient(
            0f, 0f, span, 0f,
            intArrayOf(0xFF548CFF.toInt(), 0xFFB482FF.toInt(), 0xFFFF87B6.toInt(), 0xFF64DED8.toInt(), 0xFF548CFF.toInt()),
            null, Shader.TileMode.REPEAT,
        )
        val shift = Matrix()
        val halo = Paint(Paint.FILTER_BITMAP_FLAG).apply { shader = gradient }
        val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = gradient
            style = Paint.Style.STROKE
            strokeWidth = 1.5.dp.toPx()
        }
        // Hardware canvases can ignore mask filters. Blur a small software alpha mask once
        // per size, then animate only the shared shader and opacity on the window canvas.
        val blurPx = 8.dp.toPx()
        val pad = 2 * blurPx
        val bounds = RectF(-pad, -pad, size.width + pad, size.height + pad)
        val mask = if (blurPx > 0f && !size.isEmpty()) {
            val width = ceil(bounds.width() / density).toInt()
            val height = ceil(bounds.height() / density).toInt()
            Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8).also { bitmap ->
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL)
                }
                val canvas = Canvas(bitmap)
                canvas.scale(width / bounds.width(), height / bounds.height())
                canvas.translate(pad, pad)
                canvas.drawRoundRect(0f, 0f, size.width, size.height, corner, corner, paint)
            }
        } else null
        onDrawWithContent {
            shift.setTranslate(span * phase, 0f)
            gradient.setLocalMatrix(shift)
            val (haloAlpha, edgeAlpha) = computeGlowAlphas(strength, phase)
            if (mask != null) {
                halo.alpha = haloAlpha
                drawIntoCanvas { it.nativeCanvas.drawBitmap(mask, null, bounds, halo) }
            }
            drawContent()
            edge.alpha = edgeAlpha
            drawIntoCanvas {
                it.nativeCanvas.drawRoundRect(0f, 0f, size.width, size.height, corner, corner, edge)
            }
        }
    }
}
