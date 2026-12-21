package tv.own.owntv.core.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Poterx: the Live TV "Recently added" list — its stored form, its window, and how it comes back. */
class RecentChannelsTest {

    private data class Item(val key: LiveKey, val sealed: Boolean = false)

    @Test
    fun `the remembered form round-trips`() {
        assertEquals("RECENT", LiveKey.Recent.serialize())
        assertEquals(LiveKey.Recent, parseLiveKey("RECENT"))
    }

    @Test
    fun `the window reaches back thirty days`() {
        val now = 1_766_000_000_000L
        assertEquals(now - 30L * 24 * 60 * 60 * 1000, recentChannelsSince(now))
    }

    @Test
    fun `it comes back only while the rail offers it`() {
        val with = listOf(Item(LiveKey.Favorites), Item(LiveKey.Recent), Item(LiveKey.All))
        val without = listOf(Item(LiveKey.Favorites), Item(LiveKey.All))
        assertEquals(LiveKey.Recent, liveRestoreKey("RECENT", with, { it.key }, { it.sealed }))
        // Nothing new any more: the entry is gone, so the screen stays where it is.
        assertNull(liveRestoreKey("RECENT", without, { it.key }, { it.sealed }))
    }

    @Test
    fun `a hidden folder keeps its channels out of it`() {
        // Like All and Catch-up, and unlike the lists the user built (Favorites, History, custom).
        assertTrue(hiddenCategoryApplies(LiveKey.Recent))
    }
}
