package me.rerere.rikkahub.ui.assistant

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import kotlin.math.PI
import kotlin.math.sin

@Composable
internal fun GeminiWaveform(
    audioLevel: Float,
    modifier: Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    bars: Int = 9,
) {
    val level by animateFloatAsState(audioLevel.coerceIn(0f, 1f), spring(stiffness = 480f), label = "audio")
    val time by rememberInfiniteTransition(label = "wave").animateFloat(
        0f, (2 * PI).toFloat(), infiniteRepeatable(tween(850, easing = LinearEasing)), label = "ripple",
    )
    Canvas(modifier) {
        val step = size.width / bars
        val stroke = minOf(step * 0.57f, size.height * 0.16f)
        repeat(bars) { i ->
            val x = (i + 0.5f) * step
            val amplitude = 0.65f + 0.35f * sin(time + i * 1.4f)
            val h = center.y * (0.09f + (0.13f + 0.62f * level) * amplitude)
            drawLine(color, Offset(x, center.y - h), Offset(x, center.y + h), stroke, StrokeCap.Round)
        }
    }
}
