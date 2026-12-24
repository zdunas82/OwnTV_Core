package tv.own.owntv.core.database

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the catalogue's finishing pass may skip ANALYZE for a table, and when it may not. */
class ContentStatsStaleTest {
    private val indexes = listOf("index_movies_sourceId", "index_movies_categoryId", "sqlite_autoindex_movies_1")
    private fun stats(rows: Long, names: List<String> = indexes): List<Pair<String?, String?>> =
        names.map { stat(it, "$rows $rows 37 1") }

    private fun stat(index: String?, stat: String?): Pair<String?, String?> = Pair(index, stat)

    private fun stale(indexes: List<String>, stats: List<Pair<String?, String?>>, rows: Long) =
        BulkInsertHelper.contentStatsStale(indexes, stats, rows)

    @Test
    fun `statistics taken on the same rows are kept`() {
        assertFalse(stale(indexes, stats(48_211), 48_211))
    }

    @Test
    fun `a table that changed by less than a tenth keeps its statistics`() {
        assertFalse(stale(indexes, stats(50_000), 54_999))
        assertFalse(stale(indexes, stats(50_000), 45_001))
        assertFalse(stale(indexes, stats(50_000), 55_000))
    }

    @Test
    fun `a table that grew or shrank by more than a tenth is analysed again`() {
        assertTrue(stale(indexes, stats(50_000), 55_001))
        assertTrue(stale(indexes, stats(50_000), 44_999))
        assertTrue(stale(indexes, stats(50_000), 0))
        assertTrue(stale(indexes, stats(9), 11))
    }

    @Test
    fun `a table never analysed is analysed`() {
        assertTrue(stale(indexes, emptyList(), 48_211))
        assertTrue(stale(indexes, emptyList(), 0))
    }

    @Test
    fun `an index rebuilt since the statistics were taken makes them stale`() {
        // A bulk import dropped two indexes and built them again: SQLite deleted their statistics with them.
        assertTrue(stale(indexes, stats(48_211, listOf("sqlite_autoindex_movies_1")), 48_211))
        // One index added by a newer version of the app.
        assertTrue(stale(indexes + "index_movies_rating", stats(48_211), 48_211))
    }

    @Test
    fun `statistics for an index that no longer exists do no harm`() {
        assertFalse(stale(indexes, stats(48_211) + stat("index_movies_gone", "48211 12"), 48_211))
    }

    @Test
    fun `a partial index holds fewer rows and the largest count stands for the table`() {
        val mixed = stats(48_211).dropLast(1) + stat(indexes.last(), "300 1")
        assertFalse(stale(indexes, mixed, 48_211))
    }

    @Test
    fun `a stat that cannot be read counts as stale`() {
        assertTrue(stale(indexes, stats(48_211).dropLast(1) + stat(indexes.last(), null), 48_211))
        assertTrue(stale(indexes, stats(48_211).dropLast(1) + stat(indexes.last(), "many"), 48_211))
        assertTrue(stale(indexes, stats(48_211).dropLast(1) + stat(indexes.last(), ""), 48_211))
        assertTrue(stale(indexes, stats(0), 0))
    }

    @Test
    fun `a table without indexes is judged on its one table-wide row`() {
        assertFalse(stale(emptyList(), listOf(stat(null, "120")), 120))
        assertTrue(stale(emptyList(), listOf(stat(null, "120")), 400))
    }
}
