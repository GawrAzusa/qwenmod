package me.rerere.rikkahub.ui.assistant

import android.service.voice.VoiceInteractionSession
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import me.rerere.rikkahub.service.WakeSessionToken
import me.rerere.rikkahub.service.isLightLuminanceSample
import me.rerere.rikkahub.service.sampleBarLuminance
import me.rerere.rikkahub.service.shouldAwaitWakeScreenshot
import me.rerere.rikkahub.service.shouldDismissWakeOnSystemClose
import me.rerere.rikkahub.service.shouldReuseOpenWakeSession
import me.rerere.rikkahub.service.shouldWakeVoiceOnReuse
import me.rerere.rikkahub.service.wakeWindowTakesKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerAssistantOverlayTest {
    @Test
    fun onlyAnOpenUnlockedSessionCanHandlePowerWithoutAnotherEntrance() {
        fun reuse(
            scope: Boolean = true, driver: Boolean = true, maximizing: Boolean = false,
            pickingAttachment: Boolean = false, stash: Boolean = false, keyguard: Boolean = false, locked: Boolean = false,
        ) = shouldReuseOpenWakeSession(scope, driver, maximizing, pickingAttachment, stash, keyguard, locked)

        assertTrue(reuse())
        assertFalse(reuse(scope = false))
        assertFalse(reuse(driver = false))
        assertFalse(reuse(maximizing = true))
        assertFalse(reuse(pickingAttachment = true))
        assertFalse(reuse(stash = true))
        assertFalse(reuse(keyguard = true))
        assertFalse(reuse(locked = true))
    }

    @Test
    fun onlyVisibleReusedWindowsCanWakeTheMicrophone() {
        assertTrue(shouldWakeVoiceOnReuse(captureHidden = false, pickingAttachment = false))
        assertFalse(shouldWakeVoiceOnReuse(captureHidden = true, pickingAttachment = false))
        assertFalse(shouldWakeVoiceOnReuse(captureHidden = false, pickingAttachment = true))
        assertFalse(shouldWakeVoiceOnReuse(captureHidden = true, pickingAttachment = true))
    }

    @Test
    fun screenshotRimStopsAtReboundOrEndOfSurgeEvenForLateScreenshots() {
        assertEquals(0.78f, wakeZoomRimIntensity(WakeZoomSqueezeScale, glow = 1f), 0f)
        assertEquals(0f, wakeZoomRimIntensity(1f, glow = 1f), 0f)
        assertEquals(0f, wakeZoomRimIntensity(1.01f, glow = 1f), 0f)
        val finished = edgeAuroraIntensity(WakeSurgeMs.toFloat())
        assertEquals(0f, wakeZoomRimIntensity(WakeZoomSqueezeScale, glow = finished), 0f)
    }

    @Test
    fun wakeZoomReboundsFromRestOvershootsAndSettlesBeforeHandoff() {
        assertEquals(0.935f, WakeZoomSqueezeScale, 0f)
        assertEquals(240, WakeZoomSqueezeDurationMs)
        assertTrue(WakeZoomSqueezeDurationMs in 220..280)
        assertEquals(80, WakeZoomHandoffDurationMs)
        assertEquals(0.62f, WakeZoomRebound.dampingRatio, 0f)
        assertEquals(135f, WakeZoomRebound.stiffness, 0f)
        assertEquals(0.0005f, WakeZoomRebound.visibilityThreshold)
        val rebound = TargetBasedAnimation(
            animationSpec = WakeZoomRebound,
            typeConverter = Float.VectorConverter,
            initialValue = WakeZoomSqueezeScale,
            targetValue = 1f,
        )
        assertEquals(0f, rebound.getVelocityVectorFromNanos(0L).value, 0.0001f)
        val peak = (0L..rebound.durationNanos step 8_333_333L).maxOf { rebound.getValueFromNanos(it) }
        assertTrue(peak > 1f && peak < 1.015f)
        val durationMs = rebound.durationNanos / 1_000_000L
        assertTrue("Rebound took $durationMs ms", durationMs in 600L..1050L)
        assertEquals(1f, rebound.getValueFromNanos(rebound.durationNanos), 0.0005f)
    }

    @Test
    fun draggingMovesBothAxesButReleaseReturnsOnlyXAndKeepsHitAndChatBoundsTogether() {
        val window = IntSize(1080, 1920)
        val bars = IntRect(30, 72, 20, 90)
        val space = AssistantDragPhysics.fromInsets(window, bars, imeBottom = 0, density = 3f)
        val size = IntSize(880, 480)
        val start = space.bottomCenter(size)
        val drag = AssistantDragOrigin(start, Offset(540f, 1380f))
        val moved = space.clamp(drag.position(Offset(600f, 1020f)), size)
        assertEquals(start + IntOffset(60, -360), moved)
        assertEquals(IntOffset(30, 72), space.clamp(IntOffset(-80, -50), size))
        val bottom = space.clamp(IntOffset(2000, 2000), size)
        assertEquals(180, bottom.x)
        assertEquals(bars.bottom + 24 * 3, window.height - bottom.y - size.height)
        for (point in listOf(moved, bottom, IntOffset(30, 300))) {
            val target = space.release(point, size, minimized = false)
            assertEquals(IntOffset(start.x, point.y), target)
            val spring = TargetBasedAnimation(CardReturnSpring, Float.VectorConverter, (point.x - target.x).toFloat(), 0f)
            val half = spring.getValueFromNanos(spring.durationNanos / 2)
            assertTrue(kotlin.math.abs(half) < kotlin.math.abs(point.x - target.x))
            assertEquals(0f, spring.getValueFromNanos(spring.durationNanos), 0f)
            for (x in listOf(point.x, target.x + half.toInt(), target.x)) with(Density(3f)) {
                val live = IntRect(IntOffset(x, point.y), size)
                val origin = assistantCardSurfaceRect(live, AssistantHandleSpacerHeight.roundToPx())
                assertEquals(origin, assistantCardTouchableRects(live).first())
                assertEquals(point.y + size.height, origin.bottom)
            }
        }
    }

    @Test
    fun cardGlidesInAfterTheWakeOnlyLeadIn() {
        assertEquals(55L, WakeCardEntranceLeadInMs)
        assertEquals(55L, wakeCardEntranceDelayMs(1))
        assertEquals(0L, wakeCardEntranceDelayMs(0))
        assertEquals(0L, wakeCardEntranceDelayMs(-1))
        assertEquals(0.76f, WakeCardEntranceSpring.dampingRatio, 0f)
        assertEquals(175f, WakeCardEntranceSpring.stiffness, 0f)
        val entrance = TargetBasedAnimation(WakeCardEntranceSpring, Float.VectorConverter, 0f, 1f)
        val durationMs = entrance.durationNanos / 1_000_000L
        assertTrue("Card entrance took $durationMs ms", durationMs in 400L..700L)
    }

    @Test
    fun voiceServiceOptsIntoAndroid17AssistContext() {
        val service = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File("src/main/res/xml/voice_interaction_service.xml")).documentElement
        for (attribute in listOf("usesAssistScreenshots", "usesAssistData", "usesAssistStructureScreenContent")) {
            assertEquals(attribute, "true", service.getAttributeNS("http://schemas.android.com/apk/res/android", attribute))
        }
    }

    @Test
    fun powerWakeWaitsOnlyForRequestedAndEnabledScreenshots() {
        val screenshot = VoiceInteractionSession.SHOW_WITH_SCREENSHOT
        val assist = VoiceInteractionSession.SHOW_WITH_ASSIST
        assertTrue(shouldAwaitWakeScreenshot(false, false, screenshot, 0, 0, false))
        assertTrue(shouldAwaitWakeScreenshot(false, false, screenshot or assist, assist, 0, false))
        assertFalse(shouldAwaitWakeScreenshot(false, false, assist, 0, 0, false))
        assertFalse(shouldAwaitWakeScreenshot(false, false, screenshot, screenshot, 0, false))
        assertFalse(shouldAwaitWakeScreenshot(false, false, screenshot, 0, screenshot, false))
    }

    @Test
    fun earlyDeliveryAttachmentResumeAndKeyguardNeverWaitForScreenshots() {
        val screenshot = VoiceInteractionSession.SHOW_WITH_SCREENSHOT
        assertFalse(shouldAwaitWakeScreenshot(false, false, screenshot, 0, 0, alreadyDelivered = true))
        assertFalse(shouldAwaitWakeScreenshot(true, false, screenshot, 0, 0, false))
        assertFalse(shouldAwaitWakeScreenshot(false, true, screenshot, 0, 0, false))
    }

    @Test
    fun systemCloseOnlyDismissesAnExpandedSessionOutsidePicker() {
        assertTrue(shouldDismissWakeOnSystemClose(minimized = false, pickingAttachment = false))
        assertFalse(shouldDismissWakeOnSystemClose(minimized = true, pickingAttachment = false))
        assertFalse(shouldDismissWakeOnSystemClose(minimized = false, pickingAttachment = true))
        assertFalse(shouldDismissWakeOnSystemClose(minimized = true, pickingAttachment = true))
    }

    @Test
    fun backSupersedesPowerBeforeTheFirstExpandedFrameWithoutTakingKeys() {
        val token = WakeSessionToken()
        val state = GeminiAssistantUiState()
        fun commitFrame(): Boolean {
            val command = requireNotNull(token.displayCommand)
            val pill = state.mode("", false, command.minimized) == AssistantMode.MINIMIZED_PILL
            token.onMinimizedChanged(command, pill)
            return pill
        }
        token.onMinimizedChanged(null, pill = true)
        assertFalse(token.requestBack(passThrough = false))
        token.reinvoke()
        assertTrue(token.sessionMinimized)
        assertFalse(wakeWindowTakesKeys(token.sessionMinimized, passThrough = false))
        assertFalse(token.requestBack(passThrough = true))
        assertTrue(token.requestBack(passThrough = false))
        assertTrue(commitFrame())
        assertTrue(token.sessionMinimized)
        assertFalse(wakeWindowTakesKeys(token.sessionMinimized, passThrough = false))
        token.reinvoke()
        assertFalse(commitFrame())
        assertTrue(wakeWindowTakesKeys(token.sessionMinimized, passThrough = false))
        token.onMinimizedChanged(token.displayCommand, pill = true)
        assertFalse(token.requestBack(passThrough = false))
    }

    @Test
    fun onlyAVisibleExpandedWindowTakesKeys() {
        assertTrue(wakeWindowTakesKeys(minimized = false, passThrough = false))
        assertFalse(wakeWindowTakesKeys(minimized = true, passThrough = false))
        assertFalse(wakeWindowTakesKeys(minimized = false, passThrough = true))
        assertFalse(wakeWindowTakesKeys(minimized = true, passThrough = true))
    }

    @Test
    fun barAppearanceWeightsChannelsAndAveragesTheWholeStrip() {
        assertTrue(isLightLuminanceSample(intArrayOf(0xff00ff00.toInt())))
        assertFalse(isLightLuminanceSample(intArrayOf(0xffff00ff.toInt())))
        assertFalse(isLightLuminanceSample(intArrayOf(0x8c8c8c)))
        assertTrue(isLightLuminanceSample(intArrayOf(0x8d8d8d)))
        assertFalse(isLightLuminanceSample(intArrayOf(0, -1)))
        assertTrue(isLightLuminanceSample(intArrayOf(-1, 0, -1)))
        assertFalse(isLightLuminanceSample(intArrayOf()))
    }

    @Test
    fun barSamplesReadOnlyEightFractionalCentersPerEdge() {
        val points = mutableListOf<Pair<Int, Int>>()
        val bars = sampleBarLuminance(160, 320) { x, y ->
            points.add(x to y)
            if (y == 20) -1 else 0
        }
        assertEquals(true to false, bars)
        assertEquals(listOf(20, 300).flatMap { y -> (10..150 step 20).map { x -> x to y } }, points)
    }

    @Test
    fun barSamplesStayInsideASinglePixelBitmap() {
        assertEquals(true to true, sampleBarLuminance(1, 1) { x, y ->
            assertEquals(0 to 0, x to y)
            -1
        })
    }

    @Test
    fun maximizeExpandsFromVisibleCardWithoutHandleToEveryDisplayEdge() {
        val card = IntRect(16, 480, 384, 680)
        val origin = assistantCardSurfaceRect(card, 14)
        assertEquals(IntRect(16, 494, 384, 680), origin)
        assertEquals(card.bottom, assistantCardSurfaceRect(card, 220).top)
        val window = IntSize(400, 800)
        assertEquals(origin, lerpMaximizeContainerRect(origin, window, 0f))
        assertEquals(IntRect(8, 247, 392, 740), lerpMaximizeContainerRect(origin, window, 0.5f))
        assertEquals(IntRect(0, 0, 400, 800), lerpMaximizeContainerRect(origin, window, 1f))
        val layer = object : GraphicsLayerScope by GraphicsLayerScope() {
            override val size = Size(card.width.toFloat(), card.height.toFloat())
        }
        for (progress in listOf(0f, 0.25f, 0.5f, 0.55f, 1f)) {
            layer.applyMaximizeTransform(origin, card.topLeft, 14, window, progress)
            val rect = lerpMaximizeContainerRect(origin, window, progress)
            assertEquals(TransformOrigin(0f, 0f), layer.transformOrigin)
            assertTrue(layer.clip)
            val left = card.left + layer.translationX
            val top = card.top + layer.translationY + 14 * layer.scaleY
            assertEquals(rect.left.toFloat(), left, 0.001f)
            assertEquals(rect.top.toFloat(), top, 0.001f)
            assertEquals(rect.right.toFloat(), left + origin.width * layer.scaleX, 0.001f)
            assertEquals(rect.bottom.toFloat(), top + origin.height * layer.scaleY, 0.001f)
            if (progress == 0.5f) assertTrue(layer.alpha in 0.08f..0.10f)
            if (progress >= 0.55f) assertEquals(0f, layer.alpha, 0f)
        }
    }

    @Test
    fun maximizeMapsLiveSurfaceCornersAfterDrawerOrStreamResizesCard() {
        val card = IntRect(16, 480, 384, 680)
        val spacer = 14
        val origin = assistantCardSurfaceRect(card, spacer)
        val window = IntSize(400, 800)
        for (live in listOf(IntSize(368, 142), IntSize(368, 270), IntSize(320, 526))) {
            for (progress in listOf(0f, 0.25f, 0.5f, 1f)) {
                val rect = lerpMaximizeContainerRect(origin, window, progress)
                val transform = computeMaximizeLayerTransform(origin, card.topLeft, live, spacer, window, progress)
                val x = card.left + transform.translationX
                val y = card.top + transform.translationY
                assertEquals(rect.left.toFloat(), x, 0f)
                assertEquals(rect.top.toFloat(), y + spacer * transform.scaleY, 0f)
                assertEquals(rect.right.toFloat(), x + live.width * transform.scaleX, 0f)
                assertEquals(rect.bottom.toFloat(), y + live.height * transform.scaleY, 0f)
            }
        }
    }

    @Test
    fun animationAndWatchdogCanOnlyFinishTheirOwnWakeOnce() {
        val previous = WakeSessionToken()
        assertFalse(previous.consumeOpenChat(previous))
        previous.openingFullChat = true
        assertTrue(previous.consumeOpenChat(previous))
        assertFalse(previous.consumeOpenChat(previous))
        val current = WakeSessionToken()
        assertFalse(current.openingFullChat)
        current.openingFullChat = true
        assertFalse(current.consumeOpenChat(previous))
        assertTrue(current.consumeOpenChat(current))
        assertFalse(current.consumeOpenChat(current))
    }

    @Test
    fun orbAndCardShareEndpointsAndMidpointInBothDirections() {
        val orb = IntRect(320, 100, 380, 160)
        val card = IntRect(16, 480, 384, 680)
        assertEquals(orb, lerpIntRect(orb, card, 0f))
        assertEquals(card, lerpIntRect(orb, card, 1f))
        assertEquals(IntRect(168, 290, 382, 420), lerpIntRect(orb, card, 0.5f))
        assertEquals(lerpIntRect(orb, card, 0.25f), lerpIntRect(card, orb, 0.75f))
    }

    @Test
    fun touchRegionExcludesTheSpaceBesideTheHandle() {
        val rects = with(Density(1f)) { assistantCardTouchableRects(IntRect(16, 480, 384, 680)) }
        assertEquals(listOf(IntRect(16, 494, 384, 680), IntRect(184, 485, 216, 489)), rects)
    }

    @Test
    fun dismissTargetRespectsAsymmetricInsetsKeyboardAndNavigationClearance() {
        val window = IntSize(1080, 2400)
        val bars = IntRect(60, 128, 24, 90)
        for (density in listOf(1f, 2.625f, 3f)) {
            for (ime in listOf(0, 820)) {
                val space = AssistantDragPhysics.fromInsets(window, bars, ime, density)
                val target = space.orbDismissTargetCenter(density)
                assertEquals(558f, target.x, 0f)
                assertEquals(bars.top + space.height - 36f * density, target.y, 0f)
                assertTrue(window.height - bars.bottom - (target.y + 28f * density) >= 32f * density)
                assertTrue(window.height - bars.bottom - (target.y + 34f * density) >= 24f * density)
            }
        }
        val short = AssistantDragPhysics.fromInsets(window, bars, 2220, 2f)
        assertEquals(200f, short.orbDismissTargetCenter(2f).y, 0f)
    }

    @Test
    fun magneticCaptureIsCircularAndIncludesTheBoundary() {
        val target = Offset(100f, 400f)
        assertTrue(isWithinOrbDismissZone(target, target, 74f))
        assertTrue(isWithinOrbDismissZone(Offset(26f, 400f), target, 74f))
        assertFalse(isWithinOrbDismissZone(Offset(26f, 401f), target, 74f))
        assertFalse(isWithinOrbDismissZone(Offset(160f, 460f), target, 74f))
    }
}