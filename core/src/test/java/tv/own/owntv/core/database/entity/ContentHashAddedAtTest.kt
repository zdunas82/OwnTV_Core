package tv.own.owntv.core.database.entity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.Objects

/**
 * Poterx (v54): `channels.addedAt` is folded into the channel hash only when the provider sent one, the
 * same ladder rule as the v43 fields. An M3U channel, which never has it, keeps the hash it always had and
 * is not rewritten; an Xtream channel gets the stamp in on the first sync that brings it, and a later
 * change of the stamp still reaches the database.
 */
class ContentHashAddedAtTest {

    private fun channel(addedAt: Long? = null) = ChannelEntity(
        sourceId = 1L,
        name = "PoterX Kolędy",
        streamUrl = "https://tv.example/live/u/p/9001.ts",
        remoteId = "9001",
        addedAt = addedAt,
    )

    @Test
    fun `without a stamp the hash is the one stored before v54`() {
        val c = channel()
        val before = Objects.hash(
            c.sourceId, c.categoryId, c.name, c.logoUrl, c.streamUrl,
            c.epgChannelId, c.number, c.remoteId, c.catchup, c.catchupDays, c.catchupSource,
        )
        assertEquals(before, c.computeContentHash())
    }

    @Test
    fun `a stamp changes the hash, and so does a different one`() {
        val none = channel().computeContentHash()
        val dec15 = channel(addedAt = 1_765_800_000_000L).computeContentHash()
        val dec16 = channel(addedAt = 1_765_886_400_000L).computeContentHash()
        assertNotEquals(none, dec15)
        assertNotEquals(dec15, dec16)
    }
}
