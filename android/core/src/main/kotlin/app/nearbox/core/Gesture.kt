package app.nearbox.core

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Gesture sharing: turns hand landmarks (21 points per hand, as MediaPipe's hand tracker gives them,
 * x and y from 0 to 1) into grab, swipe, drop and let-go events. Pure Kotlin so it can be tested
 * without a camera; the PC's webcam catch uses the same rules (windows/ui/gesture.js).
 *
 * Coordinates are in the user's view: x grows towards the user's right, as in a mirror. The front
 * camera's picture must be flipped before it gets here.
 */
object HandPose {
    enum class Pose { OPEN, FIST, OTHER }

    private val TIPS = intArrayOf(8, 12, 16, 20)
    private val PIPS = intArrayOf(6, 10, 14, 18)

    /** [pts] holds 21 points, each (x, y). */
    fun classify(pts: List<FloatArray>): Pose {
        if (pts.size < 21) return Pose.OTHER
        val w = pts[0]
        fun d(a: FloatArray, b: FloatArray) = hypot((a[0] - b[0]).toDouble(), (a[1] - b[1]).toDouble())
        val palm = d(w, pts[9])
        if (palm < 1e-4) return Pose.OTHER
        var extended = 0
        var curled = 0
        for (k in TIPS.indices) {
            // How far the fingertip is from the wrist, compared with the finger's middle joint.
            val r = d(w, pts[TIPS[k]]) / maxOf(d(w, pts[PIPS[k]]), 1e-6)
            if (r > 1.25) extended++ else if (r < 1.05) curled++
        }
        return when {
            extended == 4 || (extended == 3 && curled == 0) -> Pose.OPEN
            curled >= 3 && extended == 0 -> Pose.FIST
            else -> Pose.OTHER
        }
    }

    /** Middle of the palm (wrist and the four knuckles), which moves with the whole hand. */
    fun center(pts: List<FloatArray>): FloatArray {
        val ids = intArrayOf(0, 5, 9, 13, 17)
        var x = 0f; var y = 0f
        for (i in ids) { x += pts[i][0]; y += pts[i][1] }
        return floatArrayOf(x / ids.size, y / ids.size)
    }
}

/**
 * Follows one hand over time.
 *
 * Sending: an open hand, then a fist, is a **grab**. While holding, moving the fist sideways fast and
 * far (a third of the picture within half a second) is a **swipe** towards that side; opening the hand
 * or moving it out of the picture right after the swipe **drops** the file there. Opening the hand
 * without a swipe **lets go** (cancel).
 *
 * Catching: an open hand held for a moment is a **catch**, when [catching] is on.
 */
class GestureTracker(
    /** How long a pose must be seen before it counts, in ms. */
    private val steadyMs: Long = 150,
    /** Sideways distance (share of the picture's width) and time for a swipe. */
    private val swipeDistance: Float = 0.33f,
    private val swipeMs: Long = 500,
) {
    enum class Side { LEFT, RIGHT }

    sealed class Event {
        object HandSeen : Event()
        object Grab : Event()
        data class Swipe(val side: Side) : Event()
        data class Drop(val side: Side) : Event()
        object LetGo : Event()
        object Catch : Event()
    }

    enum class State { IDLE, READY, HOLDING, SWIPED }

    var state = State.IDLE; private set
    /** Catch mode: an open palm claims a file another device is holding. */
    var catching = false

    private var pose = HandPose.Pose.OTHER
    private var poseSince = 0L
    private var lastSeen = 0L
    private var openSeen = 0L
    private var swipeSide = Side.RIGHT
    private var swipedAt = 0L
    private var caught = false
    private val track = ArrayDeque<Triple<Long, Float, Float>>()

    /** Ends a grab from outside (sent, cancelled or timed out). */
    fun reset() { state = State.IDLE; track.clear(); caught = false }

    /** Feeds one camera frame. [pts] is null when no hand is in the picture. Returns what happened. */
    fun update(t: Long, pts: List<FloatArray>?): Event? {
        if (pts == null || pts.size < 21) return noHand(t)
        lastSeen = t
        val p = HandPose.classify(pts)
        if (p != pose) { pose = p; poseSince = t }
        val steady = t - poseSince >= steadyMs
        val c = HandPose.center(pts)
        when (state) {
            State.IDLE -> if (steady && pose == HandPose.Pose.OPEN) {
                state = State.READY; openSeen = t
                if (catching && !caught) { caught = true; return Event.Catch }
                return Event.HandSeen
            }
            State.READY -> {
                if (pose == HandPose.Pose.OPEN) openSeen = t
                if (catching && !caught && steady && pose == HandPose.Pose.OPEN) { caught = true; return Event.Catch }
                // A fist that closes soon after an open hand: picked up.
                if (steady && pose == HandPose.Pose.FIST && t - openSeen < 1500) {
                    state = State.HOLDING; track.clear(); track.addLast(Triple(t, c[0], c[1]))
                    return Event.Grab
                }
            }
            State.HOLDING -> {
                track.addLast(Triple(t, c[0], c[1]))
                while (track.size > 2 && t - track.first().first > swipeMs) track.removeFirst()
                val dx = c[0] - track.first().second
                if (abs(dx) >= swipeDistance && t - track.first().first <= swipeMs) {
                    swipeSide = if (dx > 0) Side.RIGHT else Side.LEFT
                    state = State.SWIPED; swipedAt = t
                    return Event.Swipe(swipeSide)
                }
                if (steady && pose == HandPose.Pose.OPEN) { reset(); state = State.READY; openSeen = t; return Event.LetGo }
            }
            State.SWIPED -> {
                if (pose == HandPose.Pose.OPEN && t - poseSince >= steadyMs / 2) { reset(); return Event.Drop(swipeSide) }
                // Still a fist a while after the swipe: carry on holding.
                if (t - swipedAt > 1200) { state = State.HOLDING; track.clear(); track.addLast(Triple(t, c[0], c[1])) }
            }
        }
        return null
    }

    private fun noHand(t: Long): Event? {
        val gone = t - lastSeen
        return when {
            // The hand flew out of the picture right after a swipe: that is the toss.
            state == State.SWIPED && gone >= 250 -> { reset(); Event.Drop(swipeSide) }
            state == State.SWIPED && t - swipedAt > 1200 -> { state = State.HOLDING; track.clear(); null }
            state == State.READY && gone > 1000 -> { state = State.IDLE; caught = false; null }
            state == State.IDLE && gone > 1000 -> { caught = false; null }
            else -> null
        }
    }
}
