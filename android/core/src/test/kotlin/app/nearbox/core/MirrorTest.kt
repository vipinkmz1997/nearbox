package app.nearbox.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MirrorTest {
    private fun pic(key: Boolean, n: Int = 1000) = MirrorPacket(MirrorWire.KIND_VIDEO, key, 0, ByteArray(n))
    private fun snd(n: Int = 3840) = MirrorPacket(MirrorWire.KIND_AUDIO, false, 0, ByteArray(n))

    @Test
    fun aSlowNetworkDropsPicturesAndAsksForAKeyFrame() {
        val q = MirrorQueue(maxVideoFrames = 3)
        var asked = 0
        q.onNeedKey = { asked++ }
        assertTrue(q.offer(MirrorPacket(MirrorWire.KIND_CONFIG, false, 0, ByteArray(20))))
        assertTrue(q.offer(pic(true)))
        assertTrue(q.offer(pic(false)))
        assertTrue(q.offer(pic(false)))
        // Three pictures waiting: the next one is dropped and a key frame is asked for once.
        assertFalse(q.offer(pic(false)))
        assertFalse(q.offer(pic(false)))
        assertEquals(1, asked)
        // The key frame replaces the pictures still waiting and goes out right after the parameter sets.
        assertTrue(q.offer(pic(true)))
        assertEquals(MirrorWire.KIND_CONFIG, q.take(10)!!.kind)
        val k = q.take(10)!!
        assertTrue(k.key)
        assertNull(q.take(10))
        // Pictures flow again after it.
        assertTrue(q.offer(pic(false)))
        assertEquals(5L, q.dropped)
    }

    @Test
    fun soundKeepsOnlyTheNewestPart() {
        val q = MirrorQueue(maxAudioBytes = 3840 * 3)
        repeat(10) { assertTrue(q.offer(snd())) }
        assertEquals(3, q.size)
        assertEquals(7L, q.dropped)
        q.close()
        assertFalse(q.offer(snd()))
        assertNull(q.take(10))
    }
}
