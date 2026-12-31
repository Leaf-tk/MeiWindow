package com.repl.bubbledrawer.contactbar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HandlePlacementTest {
    @Test fun touchExtendsBeyondBothEndsAndBelowLine() = assertEquals(
        HandlePlacement.HitBox(30, 500, 170, 532),
        HandlePlacement.hitBox(42, 158, 500, 200, 800, 12, 32))
    @Test fun touchAvoidsAvatarRowAndKeyboard() = assertEquals(
        HandlePlacement.HitBox(0, 580, 120, 598),
        HandlePlacement.hitBox(2, 118, 580, 120, 598, 12, 32))
    @Test fun slowDragKeepsOneBuffer() {
        val preferred = 377
        assertEquals(false, HandlePlacement.needsBuffer(71, 71, preferred, 32, preferred, 32))
        assertEquals(true, HandlePlacement.needsBuffer(71, 72, preferred, 32, preferred, 32))
        assertEquals(true, HandlePlacement.needsBuffer(71, 71, preferred, 32, 400, 34))
    }
    @Test fun newGapBelowWindowOrRow() {
        assertEquals(506, HandlePlacement.top(500, null, 800, HandlePlacement.GAP_DP, 10))
        assertEquals(586, HandlePlacement.top(500, 580, 800, HandlePlacement.GAP_DP, 10))
    }
    @Test fun fullLengthOnNormalWindow() = assertEquals(377f, HandlePlacement.width(940f, 377), 0f)
    @Test fun shrinkOnNarrowWindow() = assertEquals(240f, HandlePlacement.width(400f, 377), 0.001f)
    @Test fun shrinkAndRestoreInSameFrame() {
        for (w in listOf(300f, 190.5f, 100f, 190.5f, 300f)) {
            val f = layout.frame(200f, 100f, 500f, w)!!
            val length = minOf(116f, w * 0.6f)
            assertEquals(length, f.scaleX * 116, 0.001f)
            assertEquals(200f, f.x + length / 2, 0.001f)
            assertEquals(606f, f.y, 0f)
            assertEquals(Math.round(f.x) - 12, f.hit.left)
            assertEquals(Math.round(f.x + length) + 12, f.hit.right)
        }
    }
    @Test fun invalidWidthIsIgnored() {
        assertNull(layout.frame(200f, 100f, 500f, Float.NaN))
        assertNull(layout.frame(200f, 100f, 500f, 0f))
    }
    private val layout = HandlePlacement.Layout(116, 10, 400, 800, 6, 0, 12, 32)
    @Test fun fractionalStepsFollowShellWithoutRounding() {
        for (i in 0..80) {
            val step = i * 0.25f
            val frame = layout.frame(200.25f, 100f, 500f - step, 300f)!!
            assertEquals(142.25f, frame.x, 0f)
            assertEquals(606f - step, frame.y, 0f)
        }
    }
    @Test fun rowOffsetMovesTouchAndPillTogether() {
        val frame = layout.copy(rowOffset = 80).frame(200f, 100f, 500f, 300f)!!
        assertEquals(686f, frame.y, 0f)
        assertEquals(680, frame.hit.top)
    }
    @Test fun rejectInvalidAnimationSamples() {
        assertNull(layout.frame(Float.NaN, 50f, 500f, 300f))
        assertNull(layout.frame(100f, 50f, 800f, 300f))
        assertNull(layout.frame(100f, 50f, 0f, 300f))
    }
    @Test fun resumeFallbackAfterAnimation() {
        assertEquals(false, HandlePlacement.ownsFrame(-1, 3))
        assertEquals(true, HandlePlacement.ownsFrame(100, 116))
        assertEquals(false, HandlePlacement.ownsFrame(100, 165))
    }
    @Test fun belowWindowWithoutContacts() = assertEquals(505, HandlePlacement.top(500, null, 800, 5, 8))
    @Test fun belowActualAvatarRow() = assertEquals(585, HandlePlacement.top(500, 580, 800, 5, 8))
    @Test fun rowMovedAboveWindow() = assertEquals(505, HandlePlacement.top(500, 100, 600, 5, 8))
    @Test fun reduceGapNearKeyboard() = assertEquals(582, HandlePlacement.top(500, 580, 590, 5, 8))
    @Test fun neverDrawOverKeyboard() = assertNull(HandlePlacement.top(500, 580, 587, 5, 8))
}
