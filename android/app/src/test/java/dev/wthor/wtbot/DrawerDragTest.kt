package dev.wthor.wtbot

import org.junit.Assert.assertEquals
import org.junit.Test

class DrawerDragTest {
    private val sides = listOf(ChatPane.Conversations, ChatPane.Details)

    @Test fun positionTracksFingerSymmetricallyAndUsesMidpointWhenSlow() {
        for (side in sides) {
            val sign = side.position
            val drag = DrawerDrag(0f, 10f * sign, 800f)
            assertEquals(.25f * sign, drag.move(200f * sign), .0001f)
            assertEquals(ChatPane.Chat, drag.destination(0f, 320f))
            assertEquals(.5f * sign, drag.move(400f * sign), .0001f)
            assertEquals(side, drag.destination(0f, 320f))
            assertEquals(side, ChatPane.visible(drag.move(470f * sign)))
        }
    }

    @Test fun directionOfFlingCanOverrideDistance() {
        for (side in sides) {
            val sign = side.position
            val drag = DrawerDrag(0f, 5f * sign, 900f)
            drag.move(115f * sign)
            assertEquals(side, drag.destination(580f * sign, 320f))
            drag.move(720f * sign)
            assertEquals(ChatPane.Chat, drag.destination(-540f * sign, 320f))
        }
    }

    @Test fun overshootingCannotOpenOppositeSideAndReversesWithoutDeadTravel() {
        for (side in sides) {
            val sign = side.position
            val drag = DrawerDrag(sign, -12f * sign, 500f)
            assertEquals(0f, drag.move(-800f * sign), .0001f)
            assertEquals(ChatPane.Chat, drag.destination(-1000f * sign, 320f))
            assertEquals(.1f * sign, drag.move(-750f * sign), .0001f)
            assertEquals(sign, drag.move(200f * sign), .0001f)
            assertEquals(.90f * sign, drag.move(150f * sign), .0001f)
        }
    }

    @Test fun regrabbingAnAnimationStartsAtTheCurrentOffset() {
        val drag = DrawerDrag(-.7f, 6f, 500f)
        assertEquals(-.6f, drag.move(50f), .0001f)
        assertEquals(-.1f, drag.move(300f), .0001f)
        assertEquals(ChatPane.Chat, drag.destination(0f, 320f))
        assertEquals(-.8f, drag.move(-50f), .0001f)
        assertEquals(ChatPane.Details, drag.destination(0f, 320f))
    }
}
