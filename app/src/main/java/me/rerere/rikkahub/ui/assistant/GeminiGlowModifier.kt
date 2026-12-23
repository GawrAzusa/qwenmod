package me.rerere.rikkahub.ui.assistant

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sin

internal fun glowStrength(listening: Boolean, generating: Boolean, audioLevel: Float): Float = when {
    listening -> 0.55f + 0.30f * audioLevel.coerceIn(0f, 1f)
    generating -> 0.65f
    else -> 0f
}

/** Outer halo and inner wash (8-bit opacity). At rest only the 6% wash remains. */
internal fun computeGlowAlphas(strength: Float, phase: Float): Pair<Int, Int> {
    if (strength <= 0f) return 0 to (0.06f * 255).roundToInt()
    val breath = 0.82f + 0.18f * sin(phase * 4.0 * PI).toFloat()
    val modulated = strength.coerceAtMost(1f) * breath
    return (modulated * 0.32f * 255).roundToInt() to ((0.08f + 0.16f * modulated) * 255).roundToInt()
}

@Composable
internal fun rememberGlowAlphas(listening: Boolean, generating: Boolean, audioLevel: Float): () -> Pair<Int, Int> {
    if (!listening && !generating) return { computeGlowAlphas(0f, 0f) }
    val phase by rememberInfiniteTransition(label = "breath").animateFloat(
        0f, 1f, infiniteRepeatable(tween(5400, easing = LinearEasing)), label = "illumination",
    )
    val strength by animateFloatAsState(
        glowStrength(listening, generating, audioLevel), spring(stiffness = 360f), label = "voice glow",
    )
    return remember { { computeGlowAlphas(strength, phase) } }
}

/** Blend the wash over the opaque card, behind its content. Never fade the Surface layer. */
@Composable
internal fun Modifier.geminiIllumination(alphas: () -> Pair<Int, Int>): Modifier {
    val colors = MaterialTheme.colorScheme
    return drawWithCache {
        val wash = Brush.verticalGradient(
            listOf(colors.surfaceContainer, colors.primaryContainer, colors.tertiaryContainer, colors.primary),
            startY = size.height * 0.62f, endY = size.height.coerceAtLeast(1f),
        )
        onDrawBehind { drawRect(wash, alpha = alphas().second / 255f) }
    }
}

/** Outside the Surface clip. Do not cache a new bitmap on every audio or animation frame. */
@Composable
internal fun Modifier.geminiGlow(radius: Dp, active: Boolean, alphas: () -> Pair<Int, Int>): Modifier {
    if (!active) return this
    val colors = MaterialTheme.colorScheme
    val glow = remember(radius, colors, alphas) {
        Modifier.drawWithCache {
            val corner = radius.toPx().coerceAtMost(size.minDimension / 2)
            val halo = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                shader = LinearGradient(
                    0f, 0f, size.width.coerceAtLeast(1f), 0f,
                    intArrayOf(colors.primary.toArgb(), colors.tertiary.toArgb(), colors.secondary.toArgb()),
                    null, Shader.TileMode.CLAMP,
                )
            }
            // Hardware canvases can ignore mask filters; keep one low-resolution software mask.
            val blurPx = 10.dp.toPx()
            val pad = 2 * blurPx
            val bounds = RectF(-pad, -pad, size.width + pad, size.height + pad)
            val width = ceil(bounds.width() / density).toInt()
            val height = ceil(bounds.height() / density).toInt()
            val mask = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.OUTER)
            }
            Canvas(mask).apply {
                scale(width / bounds.width(), height / bounds.height())
                translate(pad, pad)
                drawRoundRect(0f, 0f, size.width, size.height, corner, corner, paint)
            }
            onDrawBehind {
                halo.alpha = alphas().first
                drawIntoCanvas { it.nativeCanvas.drawBitmap(mask, null, bounds, halo) }
            }
        }
    }
    return then(glow)
}
