package me.rerere.rikkahub.ui.assistant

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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

@Composable
internal fun Modifier.geminiGlow(radius: Dp, state: GeminiAssistantUiState): Modifier {
    val phase by rememberInfiniteTransition(label = "spectrum").animateFloat(
        0f, 1f, infiniteRepeatable(tween(5400, easing = LinearEasing)), label = "shimmer",
    )
    val strength by animateFloatAsState(
        when {
            state.phase == AssistantPhase.LISTENING -> 0.35f + 0.65f * state.audioLevel.coerceIn(0f, 1f)
            state.generating -> 0.65f
            else -> 0.25f
        }, spring(stiffness = 360f), label = "voice glow",
    )
    return drawWithCache {
        val corner = CornerRadius(radius.toPx().coerceAtMost(size.minDimension / 2))
        val span = size.width.coerceAtLeast(1f)
        val brush = Brush.linearGradient(
            colors = listOf(Color(0xFF548CFF), Color(0xFFB482FF), Color(0xFFFF87B6), Color(0xFF64DED8), Color(0xFF548CFF)),
            start = Offset.Zero, end = Offset(span, 0f), tileMode = TileMode.Repeated,
        )
        val halo = (1..6).map { Stroke((it * 3).dp.toPx()) }
        val edge = Stroke(1.6.dp.toPx())
        onDrawWithContent {
            val shift = span * phase
            val breath = sin(phase * 4 * PI).toFloat()
            val intensity = (0.44f + strength * 0.42f + breath * 0.14f).coerceIn(0f, 1f)
            // Translate the shader, not the card; the cached brush tiles seamlessly.
            translate(left = shift) {
                halo.forEach { stroke ->
                    drawRoundRect(brush, Offset(-shift, 0f), size, corner, intensity * 0.085f, stroke)
                }
            }
            drawContent()
            translate(left = shift) {
                drawRoundRect(brush, Offset(-shift, 0f), size, corner, intensity, edge)
            }
        }
    }
}
