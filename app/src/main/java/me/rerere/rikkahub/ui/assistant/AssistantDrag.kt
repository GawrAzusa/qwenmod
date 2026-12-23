package me.rerere.rikkahub.ui.assistant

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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/** One gesture owner per surface. Insets, streaming and layout changes must not restart a drag. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun rememberAssistantDrag(
    availableHeight: Dp,
    position: (IntSize) -> IntOffset,
    onMove: (IntOffset, IntSize) -> Unit,
    onRelease: () -> Unit = {},
    onTap: (() -> Unit)? = null,
): Modifier {
    val viewportHeight by rememberUpdatedState(availableHeight)
    val currentPosition by rememberUpdatedState(position)
    val move by rememberUpdatedState(onMove)
    val release by rememberUpdatedState(onRelease)
    val tap by rememberUpdatedState(onTap)
    return remember {
        // The WM window itself moves on FloatingX. Observe the physical point before any
        // child dispatch; neither the current nor the previous local origin is stable.
        var pointer = Offset.Zero
        Modifier.motionEventSpy { pointer = Offset(it.rawX, it.rawY) }.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val start = pointer
                // Prioritize the handle + header, or the compact input strip, after slop only.
                // Elsewhere scrollable replies, the overflow tray and text selection go first.
                val chrome = if (viewportHeight < 240.dp) 14.dp else 60.dp
                val pass = if (tap != null || down.position.y < chrome.toPx()) {
                    PointerEventPass.Initial
                } else {
                    PointerEventPass.Main
                }
                val origin = AssistantDragOrigin(currentPosition(size), start)
                var dragging = false
                try {
                    while (true) {
                        val change = awaitPointerEvent(pass).changes.singleOrNull() ?: break
                        if (change.id != down.id || change.isConsumed) break
                        if (!dragging && (pointer - start).getDistance() > viewConfiguration.touchSlop) {
                            dragging = true
                        }
                        if (dragging) {
                            change.consume()
                            move(origin.position(pointer), size)
                        }
                        if (!change.pressed) {
                            if (!dragging) tap?.invoke()
                            break
                        }
                    }
                } finally {
                    // Retain the last accepted point even on ACTION_CANCEL.
                    if (dragging) release()
                }
            }
        }
    }
}
