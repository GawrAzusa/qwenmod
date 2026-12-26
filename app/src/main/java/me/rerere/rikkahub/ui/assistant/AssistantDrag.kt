package me.rerere.rikkahub.ui.assistant

import android.view.MotionEvent
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.motionEventSpy
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One gesture owner per surface. Insets, streaming and layout changes must not restart a drag. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun rememberAssistantDrag(
    position: (IntSize) -> IntOffset,
    onMove: (IntOffset, IntSize) -> Unit,
    onRelease: () -> Unit = {},
    onTap: (() -> Unit)? = null,
    onHold: () -> Unit = {},
    onDrop: (IntOffset, IntSize, Boolean) -> Unit = { _, _, _ -> },
): Modifier {
    val currentPosition by rememberUpdatedState(position)
    val move by rememberUpdatedState(onMove)
    val release by rememberUpdatedState(onRelease)
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onHold)
    val drop by rememberUpdatedState(onDrop)
    return remember {
        // Track physical displacement, not local coordinates on the moving card.
        var pointer = Offset.Zero
        var cancelledEvent = false
        Modifier.motionEventSpy {
            pointer = Offset(it.rawX, it.rawY)
            cancelledEvent = it.actionMasked == MotionEvent.ACTION_CANCEL
        }.pointerInput(Unit) {
            coroutineScope {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val start = pointer
                    // Let the field and scrolling content own gestures outside the handle/header.
                    if (tap == null && down.position.y >= AssistantDragChromeHeight.toPx()) return@awaitEachGesture
                    val origin = AssistantDragOrigin(currentPosition(size), start)
                    var point = origin.position(start)
                    var dragging = false
                    var held = false
                    var cancelled = true
                    val timer = if (tap != null) launch {
                        delay(140)
                        held = true
                        hold()
                    } else null
                    try {
                        while (true) {
                            val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                            if (change.id != down.id || change.isConsumed || cancelledEvent) break
                            if (!dragging && (pointer - start).getDistance() > viewConfiguration.touchSlop) {
                                timer?.cancel()
                                dragging = true
                            }
                            if (dragging) {
                                change.consume()
                                point = origin.position(pointer)
                                move(point, size)
                            }
                            if (!change.pressed) {
                                cancelled = false
                                if (!dragging && !held) tap?.invoke()
                                break
                            }
                        }
                    } finally {
                        timer?.cancel()
                        if (dragging || held) drop(point, size, cancelled)
                        if (dragging) release()
                    }
                }
            }
        }
    }
}