package me.rerere.rikkahub.ui.assistant

import android.graphics.Matrix
import android.graphics.RuntimeShader
import android.graphics.SweepGradient
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlinx.coroutines.launch

internal const val WakeRiseMs = 280
internal const val WakeCrestMs = 680
internal const val WakeFadeMs = 760
internal const val WakeSurgeMs = WakeRiseMs + WakeCrestMs + WakeFadeMs
private const val FlowPeriodMs = 4800
private const val Tau = (2.0 * PI).toFloat()

internal data class EdgeAuroraEnvelope(val amplitude: Float, val ambientTarget: Float)

internal fun edgeAuroraEnvelope(
    phase: AssistantPhase,
    listening: Boolean,
    audioLevel: Float,
    minimized: Boolean,
): EdgeAuroraEnvelope {
    val level = if (listening && audioLevel.isFinite()) audioLevel.coerceIn(0f, 1f) else 0f
    val target = when {
        minimized -> 0f
        listening -> 0.36f + 0.28f * level
        phase == AssistantPhase.THINKING -> 0.30f
        else -> 0f
    }
    return EdgeAuroraEnvelope(level, target)
}

internal fun edgeAuroraIntensity(wakeSurge: Float, ambient: Float, captureHidden: Boolean, maximizing: Boolean): Float =
    if (captureHidden || maximizing) 0f else maxOf(wakeSurge, ambient).coerceIn(0f, 1f)

/** Both rims sample one clock at draw time. The zoom slot stays mounted even before the first lit frame. */
@Composable
internal fun WakeScreenEdgeAurora(
    wakePulseId: Int,
    phase: AssistantPhase,
    listening: Boolean,
    audioLevel: Float,
    minimized: Boolean,
    maximizing: Boolean,
    captureHidden: Boolean,
    zoom: @Composable (pulse: Int, flowTurns: () -> Float) -> Unit,
) {
    var pulse by remember(wakePulseId) { mutableIntStateOf(wakePulseId) }
    if (captureHidden || maximizing) {
        // Removing the layers cancels both animations. Do not replay the wake after capture.
        SideEffect { pulse = 0 }
        return
    }
    val wakeSurge = remember(pulse) { Animatable(0f) }
    val wakeSpin = remember(pulse) { Animatable(0f) }
    LaunchedEffect(pulse) {
        if (pulse <= 0) return@LaunchedEffect
        launch {
            wakeSpin.animateTo(0.65f, tween(WakeSurgeMs, easing = CubicBezierEasing(0.18f, 0.9f, 0.32f, 1f)))
        }
        wakeSurge.animateTo(1f, tween(WakeRiseMs, easing = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)))
        wakeSurge.animateTo(0.82f, tween(WakeCrestMs, easing = FastOutSlowInEasing))
        wakeSurge.animateTo(0f, tween(WakeFadeMs, easing = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f)))
    }
    val envelope = edgeAuroraEnvelope(phase, listening, audioLevel, minimized)
    val ambient = animateFloatAsState(
        envelope.ambientTarget, tween(if (envelope.ambientTarget == 0f) 520 else 120), label = "edge light",
    )
    val intensity = remember(wakeSurge, ambient, captureHidden, maximizing) {
        derivedStateOf { edgeAuroraIntensity(wakeSurge.value, ambient.value, captureHidden, maximizing) }
    }
    val visible by remember(intensity) { derivedStateOf { intensity.value > 0.002f } }
    val transition = if (visible) rememberInfiniteTransition(label = "wake rim") else null
    val turns = transition?.animateFloat(
        0f, 1f, infiniteRepeatable(tween(FlowPeriodMs, easing = LinearEasing)), label = "edge flow",
    )
    val flowTurns = { (turns?.value ?: 0f) + wakeSpin.value }
    zoom(pulse, flowTurns)
    if (transition == null) return

    // The 1.4x counter-wave closes after seven cycles in five turns, not after one turn.
    val counter = transition.animateFloat(
        0f, 7f, infiniteRepeatable(tween(5 * FlowPeriodMs, easing = LinearEasing)), label = "edge counterflow",
    )
    val amplitude by animateFloatAsState(envelope.amplitude, tween(100), label = "edge voice")
    val renderer = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) EdgeShader() else null
    }
    Spacer(Modifier.fillMaxSize().drawWithCache {
        val rim = WakeSweepRim(size, density, 38.dp.toPx())
        onDrawBehind {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && renderer != null &&
                drawContext.canvas.nativeCanvas.isHardwareAccelerated
            ) {
                val counterAngle = (counter.value + 1.4f * wakeSpin.value) * Tau
                renderer.draw(this, flowTurns() * Tau, counterAngle, amplitude, intensity.value)
            } else {
                rim.draw(this, flowTurns(), intensity.value)
            }
        }
    })
}

/** Rotate only the shader matrix; the seven nested strokes keep their original bezel geometry. */
internal class WakeSweepRim(size: Size, density: Float, private val radius: Float) {
    private val center = size.center
    private val gradient = SweepGradient(
        center.x, center.y,
        intArrayOf(0xFF21BCFF.toInt(), 0xFF6A5BFF.toInt(), 0xFFFF57B2.toInt(), 0xFF9B5CFF.toInt(), 0xFF21BCFF.toInt()),
        null,
    )
    private val brush = ShaderBrush(gradient)
    private val matrix = Matrix()
    private val strokes = floatArrayOf(34f, 26f, 19f, 13f, 8f, 5f, 3f).map { Stroke(it * density) }
    private val alphas = floatArrayOf(0.015f, 0.03f, 0.055f, 0.09f, 0.16f, 0.28f, 0.65f)

    fun draw(scope: DrawScope, turns: Float, intensity: Float) = with(scope) {
        matrix.setRotate(turns * 360f, center.x, center.y)
        gradient.setLocalMatrix(matrix)
        strokes.forEachIndexed { index, stroke ->
            val inset = stroke.width / 2f
            drawRoundRect(
                brush, topLeft = Offset(inset, inset), size = Size(size.width - stroke.width, size.height - stroke.width),
                cornerRadius = CornerRadius(radius - inset), alpha = alphas[index] * intensity, style = stroke,
            )
        }
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class EdgeShader {
    private val shader = RuntimeShader(EdgeLight)
    private val brush = ShaderBrush(shader)

    fun draw(scope: DrawScope, angle: Float, counterAngle: Float, amplitude: Float, intensity: Float) = with(scope) {
        shader.setFloatUniform("resolution", size.width, size.height)
        shader.setFloatUniform("density", density)
        shader.setFloatUniform("flowAngle", angle)
        shader.setFloatUniform("counterAngle", counterAngle)
        shader.setFloatUniform("amplitude", amplitude)
        shader.setFloatUniform("intensity", intensity)
        drawRect(brush)
    }
}

private const val EdgeLight = """
    uniform float2 resolution;
    uniform float density;
    uniform float flowAngle;
    uniform float counterAngle;
    uniform float amplitude;
    uniform float intensity;

    float sdRoundBox(float2 p, float2 extent, float radius) {
        float2 q = abs(p) - extent + radius;
        return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - radius;
    }

    float3 palette(float hue) {
        float3 cyan = float3(33.0, 188.0, 255.0) / 255.0;
        float3 indigo = float3(106.0, 91.0, 255.0) / 255.0;
        float3 pink = float3(255.0, 87.0, 178.0) / 255.0;
        float3 violet = float3(155.0, 92.0, 255.0) / 255.0;
        float3 c = mix(cyan, indigo, smoothstep(0.0, 0.25, hue));
        c = mix(c, pink, smoothstep(0.25, 0.5, hue));
        c = mix(c, violet, smoothstep(0.5, 0.75, hue));
        return mix(c, cyan, smoothstep(0.75, 1.0, hue));
    }

    half4 main(float2 p) {
        float2 extent = resolution * 0.5;
        float2 v = p - extent;
        float d = -sdRoundBox(v, extent, 38.0 * density) / density;
        if (d > 44.0 || d < -1.0) return half4(0.0);
        float theta = atan(v.y, v.x);
        float2 relative = abs(v) / extent;
        float corners = smoothstep(0.55, 0.94, min(relative.x, relative.y));
        float wave = 0.55 * sin(3.0 * theta - 2.0 * flowAngle) + 0.45 * sin(5.0 * theta + counterAngle);
        float band = 26.0 * (1.0 + 0.28 * corners + 0.18 * wave + 0.22 * amplitude);
        float rim = 1.0 - smoothstep(0.0, 4.5, d);
        float bloom = 1.0 - smoothstep(0.0, band, d);
        float hue = fract((theta - flowAngle + 0.18 * wave) / 6.2831853);
        float3 rgb = palette(hue);
        float a = intensity * smoothstep(-1.0, 0.0, d) * (0.60 * rim + (0.32 + 0.08 * wave) * bloom * bloom);
        return half4(rgb * a, a);
    }
"""
