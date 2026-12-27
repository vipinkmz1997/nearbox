package app.nearbox.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GestureTrackerTest {
    /** A made-up hand at (cx, cy): fingers straight out from the palm (open) or folded back (fist). */
    private fun hand(cx: Float, cy: Float, open: Boolean): List<FloatArray> {
        val pts = MutableList(21) { floatArrayOf(cx, cy) }
        pts[0] = floatArrayOf(cx, cy + 0.12f) // wrist below the palm
        val xs = floatArrayOf(-0.045f, -0.015f, 0.015f, 0.045f)
        for (f in 0 until 4) {
            val base = 5 + f * 4 // knuckle, middle joint, top joint, tip
            val x = cx + xs[f]
            pts[base] = floatArrayOf(x, cy)
            pts[base + 1] = floatArrayOf(x, cy - 0.05f)
            if (open) {
                pts[base + 2] = floatArrayOf(x, cy - 0.08f)
                pts[base + 3] = floatArrayOf(x, cy - 0.11f)
            } else {
                pts[base + 2] = floatArrayOf(x, cy - 0.02f)
                pts[base + 3] = floatArrayOf(x, cy + 0.02f) // tip folded back into the palm
            }
        }
        for (k in 1..4) pts[k] = floatArrayOf(cx - 0.06f, cy + 0.05f - k * 0.01f) // thumb, ignored
        return pts
    }

    @Test fun poses() {
        assertEquals(HandPose.Pose.OPEN, HandPose.classify(hand(0.5f, 0.5f, true)))
        assertEquals(HandPose.Pose.FIST, HandPose.classify(hand(0.5f, 0.5f, false)))
        assertEquals(HandPose.Pose.OTHER, HandPose.classify(emptyList()))
    }

    /** Runs frames 33 ms apart; returns the events in order. */
    private fun run(g: GestureTracker, frames: List<List<FloatArray>?>, start: Long = 0): List<GestureTracker.Event> {
        val out = ArrayList<GestureTracker.Event>()
        frames.forEachIndexed { i, f -> g.update(start + i * 33L, f)?.let { out.add(it) } }
        return out
    }

    @Test fun grabSwipeRightAndOpen() {
        val g = GestureTracker()
        val frames = ArrayList<List<FloatArray>?>()
        repeat(8) { frames.add(hand(0.5f, 0.5f, true)) }
        repeat(8) { frames.add(hand(0.5f, 0.5f, false)) }
        for (k in 1..10) frames.add(hand(0.5f + k * 0.04f, 0.5f, false)) // 0.4 of the width in 330 ms
        repeat(4) { frames.add(hand(0.9f, 0.5f, true)) }
        val ev = run(g, frames)
        assertEquals(listOf(GestureTracker.Event.HandSeen, GestureTracker.Event.Grab,
            GestureTracker.Event.Swipe(GestureTracker.Side.RIGHT), GestureTracker.Event.Drop(GestureTracker.Side.RIGHT)), ev)
    }

    @Test fun swipeLeftOutOfThePicture() {
        val g = GestureTracker()
        val frames = ArrayList<List<FloatArray>?>()
        repeat(8) { frames.add(hand(0.6f, 0.5f, true)) }
        repeat(8) { frames.add(hand(0.6f, 0.5f, false)) }
        for (k in 1..8) frames.add(hand(0.6f - k * 0.06f, 0.5f, false))
        repeat(12) { frames.add(null) } // gone off the left edge
        val ev = run(g, frames)
        assertEquals(GestureTracker.Event.Drop(GestureTracker.Side.LEFT), ev.last())
    }

    @Test fun slowDriftIsNotASwipeAndOpeningLetsGo() {
        val g = GestureTracker()
        val frames = ArrayList<List<FloatArray>?>()
        repeat(8) { frames.add(hand(0.3f, 0.5f, true)) }
        repeat(8) { frames.add(hand(0.3f, 0.5f, false)) }
        for (k in 1..60) frames.add(hand(0.3f + k * 0.006f, 0.5f, false)) // 0.36 over 2 s: a shaky hand
        repeat(8) { frames.add(hand(0.66f, 0.5f, true)) }
        val ev = run(g, frames)
        assertEquals(listOf(GestureTracker.Event.HandSeen, GestureTracker.Event.Grab, GestureTracker.Event.LetGo), ev)
    }

    @Test fun catchWithOpenPalm() {
        val g = GestureTracker().apply { catching = true }
        val ev = run(g, List(10) { hand(0.5f, 0.5f, true) })
        assertEquals(listOf(GestureTracker.Event.Catch), ev)
        // Only once per hand.
        assertTrue(run(g, List(10) { hand(0.5f, 0.5f, true) }, 400).isEmpty())
    }

    @Test fun aFistAloneDoesNothing() {
        val g = GestureTracker()
        assertTrue(run(g, List(20) { hand(0.5f, 0.5f, false) }).isEmpty())
        assertNull(g.update(10_000, null))
    }
}
