package me.rerere.rikkahub.ui.assistant

import android.graphics.RuntimeShader
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

internal data class AuroraUniforms(val angle: Float, val amplitude: Float, val intensity: Float)

/** One periodic cycle drives both renderers. Never pass non-finite audio samples to the GPU. */
internal fun auroraUniforms(phase: AssistantPhase, audioLevel: Float, progress: Float): AuroraUniforms =
    auroraUniformsFromVisualLevel(phase, visualAudioLevel(phase, audioLevel), progress)

internal fun auroraUniformsFromVisualLevel(phase: AssistantPhase, level: Float, progress: Float): AuroraUniforms {
    val angle = (progress * 2.0 * PI).toFloat()
    val breath = 0.88f + 0.12f * sin(angle * 2f)
    val strength = when (phase) {
        AssistantPhase.IDLE -> 0f
        AssistantPhase.LISTENING -> 0.28f + 0.72f * level
        AssistantPhase.THINKING -> 0.56f
        AssistantPhase.STREAMING -> 0.68f
        AssistantPhase.SPEAKING -> 0.70f + 0.18f * level
    }
    return AuroraUniforms(angle, level, strength * breath)
}

private const val AURORA = """
    uniform float2 resolution;
    uniform float band;
    uniform float angle;
    uniform float amplitude;
    uniform float intensity;

    half4 main(float2 p) {
        float x = p.x / resolution.x;
        float edge = abs(2.0 * x - 1.0);
        float corners = smoothstep(0.68, 1.0, edge);
        float wave = 0.50 + 0.26 * sin(x * 14.0 + 2.0 * angle)
                          + 0.24 * sin(x * 21.0 - 3.0 * angle);
        float rise = 0.14 + 0.38 * corners + wave * (0.14 + 0.62 * amplitude);
        float y = (resolution.y - p.y) / band;
        float light = 1.0 - smoothstep(0.0, rise, y);
        float rim = 1.0 - smoothstep(0.0, 0.10 + corners * 0.3, y);
        float hue = 0.5 + 0.5 * sin(x * 6.283185 + angle);
        float3 rgb = mix(float3(0.12, 0.74, 1.0), float3(0.46, 0.32, 1.0), hue);
        rgb = mix(rgb, float3(1.0, 0.34, 0.68), wave * hue);
        float a = intensity * (0.39 * light * light + 0.36 * rim);
        return half4(rgb * a, a);
    }
"""

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class AuroraShader {
    private val shader = RuntimeShader(AURORA)
    private val brush = ShaderBrush(shader)

    fun draw(scope: DrawScope, uniforms: AuroraUniforms, band: Float) = with(scope) {
        shader.setFloatUniform("resolution", size.width, size.height)
        shader.setFloatUniform("band", band)
        shader.setFloatUniform("angle", uniforms.angle)
        shader.setFloatUniform("intensity", uniforms.intensity)
        shader.setFloatUniform("amplitude", uniforms.amplitude)
        drawRect(brush)
    }
}

private val auroraColors = listOf(Color(0xFF21BCFF), Color(0xFF7452FF), Color(0xFFFF57AF))

private fun DrawScope.brushGlow(u: AuroraUniforms, band: Float) {
    val wash = Brush.verticalGradient(
        listOf(Color.Transparent, auroraColors[1]),
        startY = size.height - band * (0.32f + 0.52f * u.amplitude), endY = size.height,
    )
    drawRect(wash, alpha = (0.16f + 0.18f * u.amplitude) * u.intensity)
    auroraColors.forEachIndexed { index, color ->
        val drift = sin(u.angle + 2f * index)
        val center = Offset(size.width * (0.08f + 0.42f * index + 0.09f * drift), size.height + band * 0.2f)
        val radius = band * (0.68f + 0.52f * u.amplitude + 0.12f * drift)
        drawRect(Brush.radialGradient(listOf(color, Color.Transparent), center, radius), alpha = 0.62f * u.intensity)
    }
}

internal fun shouldAnimateGlow(phase: AssistantPhase, smoothedLevel: Float, pausedForUser: Boolean): Boolean =
    !pausedForUser && when (phase) {
        AssistantPhase.IDLE -> false
        AssistantPhase.LISTENING -> speechCarrierActive(smoothedLevel)
        AssistantPhase.THINKING, AssistantPhase.STREAMING, AssistantPhase.SPEAKING -> true
    }

/** Attach inside the opaque Surface: its shape clips all light, including the two lower corners. */
@Composable
internal fun Modifier.geminiGlow(phase: AssistantPhase, audioLevel: Float, pausedForUser: Boolean): Modifier {
    if (phase == AssistantPhase.IDLE) return this
    val level = rememberSmoothedSpeechLevel(audioLevel, phase, attack = 190f, release = 80f)
    val animateWave = remember(phase, level, pausedForUser) {
        derivedStateOf { shouldAnimateGlow(phase, level.value, pausedForUser) }
    }
    val progress = if (animateWave.value) {
        rememberInfiniteTransition(label = "aurora").animateFloat(
            0f, 1f, infiniteRepeatable(tween(5200, easing = LinearEasing)), label = "aurora phase",
        )
    } else null
    val renderer = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { AuroraShader() }.onFailure { Log.w("AssistantGlow", "AGSL unavailable", it) }.getOrNull()
        } else null
    }
    return drawBehind {
        if (size.isEmpty()) return@drawBehind
        val u = auroraUniformsFromVisualLevel(phase, level.value.coerceIn(0f, 1f), progress?.value ?: 0f)
        val band = minOf(112.dp.toPx(), size.height * 0.78f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && renderer != null && drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
            renderer.draw(this, u, band)
        } else {
            brushGlow(u, band)
        }
    }
}
