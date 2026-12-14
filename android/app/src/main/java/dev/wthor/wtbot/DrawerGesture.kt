package dev.wthor.wtbot

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

// Normalized displacement of the chat surface. Both drawers share this single coordinate.
enum class ChatPane(val position: Float) {
    Conversations(1f), Chat(0f), Details(-1f);

    companion object {
        fun visible(position: Float) = when {
            position > 0f -> Conversations
            position < 0f -> Details
            else -> Chat
        }
    }
}

/** A drag owns one side until all fingers lift, even if it travels past the center. */
internal class DrawerDrag(start: Float, firstDx: Float, private val width: Float) {
    private val side = ChatPane.visible(if (start == 0f) firstDx else start)
    private var origin = abs(start)
    private var progress = origin

    fun move(dx: Float): Float {
        val travel = dx * side.position / width
        val position = origin + travel
        progress = position.coerceIn(0f, 1f)
        // A finger moving beyond the limit can reverse immediately without dead travel.
        if (position != progress) origin = progress - travel
        return progress * side.position
    }

    fun destination(velocityX: Float, fling: Float): ChatPane {
        val speed = velocityX * side.position
        return when {
            progress == 0f -> ChatPane.Chat
            progress == 1f -> side
            abs(speed) > fling -> if (speed > 0) side else ChatPane.Chat
            progress >= .5f -> side
            else -> ChatPane.Chat
        }
    }
}

@Stable
class DrawerMotion(private val scope: CoroutineScope, initial: ChatPane = ChatPane.Chat) {
    var fraction by mutableFloatStateOf(initial.position)
        private set
    internal var target by mutableStateOf(initial)
        private set
    private var settling: Job? = null
    internal var childPointer: PointerId? = null

    fun follow(position: Float) {
        settling?.cancel()
        settling = null
        fraction = position
    }

    fun slide(pane: ChatPane) {
        settling?.cancel()
        target = pane
        if (fraction == pane.position) return
        val duration = if (abs(fraction - pane.position) > 1f) 320 else 210
        settling = scope.launch {
            animate(fraction, pane.position, animationSpec = tween(duration)) { value, _ -> fraction = value }
        }
    }
}

@Composable
fun rememberDrawerMotion(scope: CoroutineScope) = rememberSaveable(
    saver = Saver<DrawerMotion, String>(
        save = { it.target.name },
        restore = { DrawerMotion(scope, ChatPane.valueOf(it)) },
    ),
) { DrawerMotion(scope) }

// Reserve the entire gesture, including drags at a scroll boundary where a child may
// stop consuming movement. Do not consume events here: the child still handles them.
@Composable
fun Modifier.keepHorizontalGestures(): Modifier {
    val drawer = LocalNav.current.drawer
    return pointerInput(drawer) {
        awaitEachGesture {
            val id = awaitFirstDown(requireUnconsumed = false).id
            drawer.childPointer = id
            try {
                while (awaitPointerEvent().changes.any { it.pressed }) { /* wait for release */ }
            } finally {
                if (drawer.childPointer == id) drawer.childPointer = null
            }
        }
    }
}

// Observe the main pass after the children. Use absolute displacement, including the
// final up event, so coalesced events don't shorten fast swipes.
fun Modifier.slideDrawer(drawer: DrawerMotion, width: Float, enabled: Boolean) =
    pointerInput(drawer, width, enabled) {
        if (!enabled || width <= 0f) return@pointerInput
        val fling = 320.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (down.id == drawer.childPointer) return@awaitEachGesture
            val tracker = VelocityTracker()
            tracker.addPosition(down.uptimeMillis, down.position)
            var drag: DrawerDrag? = null
            var destination: ChatPane? = null
            try {
                while (true) {
                    val point = awaitPointerEvent().changes.singleOrNull() ?: break
                    if (point.id != down.id || point.isConsumed) break
                    val delta = point.position - down.position
                    tracker.addPosition(point.uptimeMillis, point.position)
                    if (drag == null) {
                        if (abs(delta.y) > viewConfiguration.touchSlop && abs(delta.y) >= abs(delta.x)) break
                        if (abs(delta.x) <= viewConfiguration.touchSlop) {
                            if (!point.pressed) break
                            continue
                        }
                        val start = drawer.fraction
                        if (start * delta.x > 0 && abs(start) == 1f) break
                        drag = DrawerDrag(start, delta.x, width)
                    }
                    point.consume()
                    drawer.follow(drag.move(delta.x))
                    if (!point.pressed) {
                        destination = drag.destination(tracker.calculateVelocity().x, fling)
                        break
                    }
                }
            } finally {
                // Cancellation, a second finger, or a size change should never strand a partial drawer.
                if (drag != null) drawer.slide(destination ?: drawer.target)
            }
        }
    }
