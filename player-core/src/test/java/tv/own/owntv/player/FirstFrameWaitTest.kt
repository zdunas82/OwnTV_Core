package tv.own.owntv.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstFrameWaitTest {

    @Test
    fun `a decoder on its way to the resume point is left alone`() {
        val wait = FirstFrameWait()
        assertTrue(wait.keepWaiting(12_000, framesQueued = 250, framesSkipped = 240, archive = false))
        assertTrue(wait.keepWaiting(16_000, framesQueued = 320, framesSkipped = 310, archive = false))
        // Nothing more came out: now it is stuck.
        assertFalse(wait.keepWaiting(20_000, framesQueued = 320, framesSkipped = 310, archive = false))
    }

    @Test
    fun `a decoder that takes frames and gives none back is given up at once`() {
        assertFalse(FirstFrameWait().keepWaiting(12_000, framesQueued = 60, framesSkipped = 0, archive = false))
    }

    @Test
    fun `a slow server is not the decoder's fault, up to a point`() {
        val wait = FirstFrameWait()
        assertTrue(wait.keepWaiting(12_000, framesQueued = 0, framesSkipped = 0, archive = false))
        assertTrue(wait.keepWaiting(20_000, framesQueued = 0, framesSkipped = 0, archive = false))
        assertFalse(wait.keepWaiting(24_000, framesQueued = 0, framesSkipped = 0, archive = false))
    }

    @Test
    fun `an archive that sends nothing keeps the old limit`() {
        assertFalse(FirstFrameWait().keepWaiting(12_000, framesQueued = 0, framesSkipped = 0, archive = true))
    }

    @Test
    fun `a new item starts counting afresh`() {
        val wait = FirstFrameWait()
        wait.keepWaiting(12_000, framesQueued = 250, framesSkipped = 240, archive = false)
        wait.reset()
        assertTrue(wait.keepWaiting(12_000, framesQueued = 100, framesSkipped = 90, archive = false))
    }
}
