package tv.own.owntv.core.util

import org.junit.Assert.assertEquals
import org.junit.Test

/** The foreground-service lines a crash report carries: what each says, and how few of them are kept. */
class ForegroundNotesTest {

    @Test
    fun `a line names the job, its channel and what Android needs to post the notification`() {
        assertEquals(
            "epg-sync id=4211 type=dataSync channel=owntv_epg_sync importance=2 notifications=on icon=yes",
            ForegroundNotes.describe("epg-sync", 4211, 1, "owntv_epg_sync", true, 2, true, true),
        )
    }

    @Test
    fun `what Android refuses stands out in capitals`() {
        assertEquals(
            "download id=4201 type=dataSync channel=owntv_downloads MISSING notifications=off icon=NO",
            ForegroundNotes.describe("download", 4201, 1, "owntv_downloads", false, null, false, false),
        )
        assertEquals(
            "recording id=4202 type=mediaPlayback channel=none MISSING notifications=? icon=yes",
            ForegroundNotes.describe("recording", 4202, 2, null, false, null, null, true),
        )
    }

    @Test
    fun `service types other than the workers' own are kept as numbers`() {
        assertEquals("none", ForegroundNotes.typeName(0))
        assertEquals("1073741824", ForegroundNotes.typeName(1 shl 30))
    }

    @Test
    fun `a repeated line becomes a count, so a guide sync's updates cannot push the rest out`() {
        val ring = NoteRing(3)
        ring.add("12-01 10:00:00.000", "download id=1")
        ring.add("12-01 10:00:01.000", "epg-sync id=2")
        ring.add("12-01 10:00:05.000", "epg-sync id=2")
        ring.add("12-01 10:00:09.000", "epg-sync id=2")
        assertEquals(
            "12-01 10:00:00.000 download id=1\n12-01 10:00:09.000 epg-sync id=2 (x3)",
            ring.snapshot(),
        )
    }

    @Test
    fun `only the newest lines are kept`() {
        val ring = NoteRing(2)
        ring.add("a", "one")
        ring.add("b", "two")
        ring.add("c", "three")
        assertEquals("b two\nc three", ring.snapshot())
        assertEquals("", NoteRing(2).snapshot())
    }
}
