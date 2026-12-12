package tv.own.owntv.core.live

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.parser.XtEpgEntry

/** Poterx: a kept now/next holds until its programme ends, not until its five minutes are up. */
class EpgNowNextTest {

    private fun programme(from: Long, to: Long) =
        XtEpgEntry(title = "x", description = null, startMs = from, stopMs = to)

    @Test
    fun `holds while the programme runs and not from its end on`() {
        val guide = EpgNowNext(programme(0, 100), programme(100, 200))
        assertTrue(guide.trueAt(99))
        assertFalse(guide.trueAt(100))
    }

    @Test
    fun `an overlap does not end the programme on air`() {
        assertTrue(EpgNowNext(programme(0, 100), programme(90, 200)).trueAt(95))
    }

    @Test
    fun `a gap holds until the next programme begins`() {
        val gap = EpgNowNext(null, programme(100, 200))
        assertTrue(gap.trueAt(99))
        assertFalse(gap.trueAt(100))
    }

    @Test
    fun `nothing on and nothing coming is left to its age`() {
        assertTrue(EpgNowNext(null, null).trueAt(1_000_000))
    }
}
