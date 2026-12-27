package me.rerere.rikkahub.ui.assistant

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.sin

/** Display only: suppress room noise and expand syllables without changing ASR or VAD. */
internal fun speechVisualLevel(rawAudioLevel: Float, noiseFloor: Float = 0.24f, ceiling: Float = 0.80f): Float {
    if (!rawAudioLevel.isFinite() || rawAudioLevel <= noiseFloor) return 0f
    val x = ((rawAudioLevel - noiseFloor) / (ceiling - noiseFloor)).coerceIn(0f, 1f)
    return x * (2f - x)
}

internal const val SPEECH_CARRIER_EPSILON = 0.005f

internal fun speechCarrierActive(smoothedLevel: Float) = smoothedLevel > SPEECH_CARRIER_EPSILON

/** Fraction of available height, including the rounded caps. All harmonics loop at 2π. */
internal fun waveformBarHeight(level: Float, time: Float, index: Int, bars: Int): Float {
    val idle = 0.15f + 0.03f * sin(time + index * 0.7f)
    val weight = 0.55f + 0.45f * sin((PI * (index + 0.5) / bars).toFloat())
    val wave = 0.52f + 0.36f * sin(time * 4f + index * 1.15f) + 0.12f * sin(time * 7f - index * 0.8f)
    val peak = 0.20f + 0.72f * weight * wave
    return idle + (peak - idle) * level.coerceIn(0f, 1f)
}

@Composable
internal fun GeminiWaveform(
    audioLevel: Float,
    modifier: Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    bars: Int = 9,
) {
    val level by animateFloatAsState(
        speechVisualLevel(audioLevel), spring(dampingRatio = 0.62f, stiffness = 720f), label = "audio",
    )
    var time by remember { mutableFloatStateOf(0f) }
    val carrierActive = speechCarrierActive(level)
    LaunchedEffect(carrierActive) {
        if (!carrierActive) return@LaunchedEffect
        val twoPi = (2 * PI).toFloat()
        var lastFrameNanos = 0L
        while (isActive) {
            withFrameNanos { frameNanos ->
                if (lastFrameNanos != 0L) {
                    val deltaMs = ((frameNanos - lastFrameNanos) / 1_000_000f).coerceIn(0f, 64f)
                    time = (time + deltaMs / 2550f * twoPi) % twoPi
                }
                lastFrameNanos = frameNanos
            }
        }
    }
    Canvas(modifier) {
        val step = size.width / bars
        val stroke = minOf(step * 0.57f, size.height * 0.16f)
        repeat(bars) { i ->
            val x = (i + 0.5f) * step
            val h = (center.y * waveformBarHeight(level, time, i, bars) - stroke / 2f).coerceAtLeast(0f)
            drawLine(color, Offset(x, center.y - h), Offset(x, center.y + h), stroke, StrokeCap.Round)
        }
    }
}