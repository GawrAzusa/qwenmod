package me.rerere.rikkahub.ui.assistant

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import kotlin.math.PI
import kotlin.math.sin

/** Display only: suppress room noise and expand syllables without changing ASR or VAD. */
internal fun speechVisualLevel(rawAudioLevel: Float, noiseFloor: Float = 0.26f, ceiling: Float = 0.82f): Float {
    if (!rawAudioLevel.isFinite() || rawAudioLevel <= noiseFloor) return 0f
    val x = ((rawAudioLevel - noiseFloor) / (ceiling - noiseFloor)).coerceIn(0f, 1f)
    return x * x * (3f - 2f * x)
}

private class SpeechEnvelope {
    var level: State<Float>? = null
}

@Composable
internal fun rememberSmoothedSpeechLevel(
    rawAudioLevel: Float,
    phase: AssistantPhase = AssistantPhase.LISTENING,
    attack: Float = 210f,
    release: Float = 85f,
): State<Float> {
    val target = visualAudioLevel(phase, rawAudioLevel)
    val envelope = remember { SpeechEnvelope() }
    // Sample the running spring only when retargeting, not on every draw frame.
    val spec = remember(target, attack, release) {
        val current = Snapshot.withoutReadObservation { envelope.level?.value ?: 0f }
        spring<Float>(Spring.DampingRatioNoBouncy, if (target >= current) attack else release)
    }
    val level = animateFloatAsState(target, spec, visibilityThreshold = 0.001f, label = "speech envelope")
    SideEffect { envelope.level = level }
    return level
}

internal fun visualAudioLevel(phase: AssistantPhase, raw: Float): Float = when {
    phase == AssistantPhase.LISTENING -> speechVisualLevel(raw)
    raw.isFinite() -> raw.coerceIn(0f, 1f)
    else -> 0f
}

internal fun speechCarrierActive(smoothedLevel: Float) = smoothedLevel > 0f

/** Fraction of available height, including the rounded caps. All harmonics loop at 2π. */
internal fun waveformBarHeight(level: Float, time: Float, index: Int, bars: Int): Float {
    val idle = 0.15f + 0.03f * sin(time + index * 0.7f)
    val weight = 0.55f + 0.45f * sin((PI * (index + 0.5) / bars).toFloat())
    val wave = 0.56f + 0.30f * sin(time * 2f + index * 0.9f) + 0.14f * sin(time * 3f - index * 0.6f)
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
    val level = rememberSmoothedSpeechLevel(audioLevel)
    val active = remember(level) { derivedStateOf { speechCarrierActive(level.value) } }
    val carrier = if (active.value) rememberInfiniteTransition(label = "wave").animateFloat(
        0f, (2 * PI).toFloat(), infiniteRepeatable(tween(3600, easing = LinearEasing)), label = "ripple",
    ) else null
    Canvas(modifier) {
        val time = carrier?.value ?: 0f
        val step = size.width / bars
        val stroke = minOf(step * 0.57f, size.height * 0.16f)
        repeat(bars) { i ->
            val x = (i + 0.5f) * step
            val h = (center.y * waveformBarHeight(level.value, time, i, bars) - stroke / 2f).coerceAtLeast(0f)
            drawLine(color, Offset(x, center.y - h), Offset(x, center.y + h), stroke, StrokeCap.Round)
        }
    }
}
