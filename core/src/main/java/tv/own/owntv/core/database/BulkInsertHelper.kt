package tv.own.owntv.core.database

import android.os.SystemClock
import android.util.Log
import androidx.room.Transactor
import androidx.room.execSQL
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteStatement
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class BulkInsertHelper(
    private val db: OwnTVDatabase,
) {
    /** Writers currently inside [withOptimizedBulkInsert] for one table, plus its active bulk mode. */
    private class TableBulkState {
        var writers = 0
        var dropped: BulkIndexState? = null
        var ftsOnly = false
    }

    private val tableStates = HashMap<String, TableBulkState>()

    suspend fun <T> withOptimizedBulkInsert(
        table: String,
        ftsTable: String? = null,
        eligible: Boolean,
        ftsOnly: Boolean = false,
        block: suspend () -> T,
    ): T {
        // Register as a writer on this table. The FIRST eligible writer on an empty table drops the
        // indexes/FTS trigger; anyone arriving while that mode is active — eligible or not — joins
        // the writer count instead of racing it, so the restore below can never run while another
        // sync is still inserting. (The old shape checked tableIsEmpty BEFORE taking the lock, so a
        // second source could bypass the mode once the first had inserted rows, then collide with
        // its restore — the truncated-movies/skipped-series concurrent-sync bug.) block() runs
        // OUTSIDE the lock, so concurrent syncs fetch/parse/insert in parallel.
        stateMutex.withLock {
            val state = tableStates.getOrPut(table) { TableBulkState() }
            if (eligible && state.dropped == null && tableIsEmpty(table)) {
                state.dropped = dropIndexesForBulkInsert(table, ftsTable)
                state.ftsOnly = ftsOnly
            }
            state.writers++
        }
        try {
            return block()
        } finally {
            // NonCancellable: a cancelled sync must still deregister and (as the last writer)
            // restore — otherwise the table stays index-less until the next app open heals it.
            withContext(NonCancellable) {
                stateMutex.withLock {
                    val state = tableStates.getValue(table)
                    state.writers--
                    val toRestore = state.dropped?.takeIf { state.writers == 0 }
                    if (toRestore != null) {
                        state.dropped = null
                        restoreIndexes(toRestore, ftsOnly = state.ftsOnly)
                    }
                }
            }
        }
    }

    suspend fun analyzeTables(vararg tables: String) {
        tables.forEach { requireKnownAnalyzeTable(it) }
        db.useWriterConnection { connection ->
            tables.forEach { connection.execSQL("ANALYZE `$it`") }
        }
    }

    /**
     * Poterx: [analyzeTables] for those of [tables] whose planner statistics are missing or out of
     * date, and only those. Returns the tables it analysed.
     *
     * ANALYZE reads every index of a table from end to end. The catalogue's finishing pass ran it on
     * films, series, channels and categories after every sync — and a locked build fetches the channel
     * list again about half a minute into every start, and on a return to the app once half an hour
     * has passed since the last such fetch (playlists whose automatic refresh is Off excepted), so the
     * whole film and series catalogue was read again each time for statistics that could not have
     * changed.
     *
     * [contentStatsStale] sees two ways statistics go wrong: an index was dropped and built again (a
     * bulk import into an empty table does that, and SQLite deletes an index's statistics with it), or
     * the table has grown or shrunk a good deal since they were taken. A re-sync of a playlist does
     * neither: it updates its rows in place and keeps their ids and categories.
     *
     * What it cannot see is which keys the rows carry. The statistics also hold rows-per-key averages
     * and, in the bundled SQLite (built with STAT4), sampled key values: a playlist deleted and another
     * of about the same size added leaves the count where it was and the samples naming a playlist that
     * is gone. So a pass that brings in a playlist's first catalogue must not come here; it calls
     * [analyzeTables] (see `ImportFinalizer.ensureContentIndexes`). A table that is analysed gets the
     * exact, full ANALYZE it always got.
     */
    suspend fun analyzeTablesIfStale(vararg tables: String): List<String> {
        tables.forEach { requireKnownAnalyzeTable(it) }
        return db.useWriterConnection { connection ->
            val stale = tables.filter { table ->
                // Any doubt (no statistics table yet, an unexpected row) means: analyse.
                runCatching {
                    val indexes = connection.usePrepared("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = '$table'") { st ->
                        buildList { while (st.step()) add(st.getText(0)) }
                    }
                    val stats = connection.usePrepared("SELECT idx, stat FROM sqlite_stat1 WHERE tbl = '$table'") { st ->
                        buildList { while (st.step()) add((if (st.isNull(0)) null else st.getText(0)) to (if (st.isNull(1)) null else st.getText(1))) }
                    }
                    val rows = connection.usePrepared("SELECT COUNT(*) FROM `$table`") { st -> if (st.step()) st.getLong(0) else 0L }
                    contentStatsStale(indexes, stats, rows)
                }.getOrDefault(true)
            }
            stale.forEach { connection.execSQL("ANALYZE `$it`") }
            stale
        }
    }

    suspend fun tableIsEmpty(table: String): Boolean {
        requireKnownTable(table)
        return db.useWriterConnection { connection ->
            connection.usePrepared("SELECT COUNT(*) FROM `$table`") { it.step() && it.getLong(0) == 0L }
        }
    }

    private suspend fun dropIndexesForBulkInsert(table: String, ftsTable: String?): BulkIndexState {
        requireKnownTable(table)
        if (ftsTable != null) requireKnownFtsTable(ftsTable)

        val indexSqls = mutableListOf<String>()
        var triggerSql: String? = null
        db.useWriterConnection { connection ->
            // Collect first, drop second. The statement is reading sqlite_master while DROP INDEX
            // mutates it, and stepping a cursor over a catalogue being rewritten underneath is the
            // kind of thing that works until it does not.
            val doomed = mutableListOf<Pair<String, String>>()
            connection.usePrepared(
                "SELECT name, sql FROM sqlite_master WHERE type='index' AND tbl_name='$table' AND sql IS NOT NULL",
            ) { statement ->
                while (statement.step()) {
                    val name = statement.getText(0)
                    val sql = if (statement.isNull(1)) null else statement.getText(1)
                    if (sql != null && !sql.contains("UNIQUE", ignoreCase = true)) doomed.add(name to sql)
                }
            }
            doomed.forEach { (name, sql) ->
                indexSqls.add(sql)
                connection.execSQL("DROP INDEX IF EXISTS `$name`")
            }

            val triggerName = ftsTable?.let { "room_fts_content_sync_${it}_AFTER_INSERT" }
            if (triggerName != null) {
                triggerSql = connection.usePrepared(
                    "SELECT sql FROM sqlite_master WHERE type='trigger' AND name='$triggerName'",
                ) { statement -> if (statement.step() && !statement.isNull(0)) statement.getText(0) else null }
                if (triggerSql != null) connection.execSQL("DROP TRIGGER IF EXISTS `$triggerName`")
            }
        }

        Log.i(TAG, "Dropped ${indexSqls.size} indexes${if (triggerSql != null) " + FTS trigger" else ""} on $table for bulk insert")
        return BulkIndexState(table, ftsTable, indexSqls, triggerSql)
    }

    private suspend fun restoreIndexes(state: BulkIndexState, ftsOnly: Boolean = false) {
        val start = SystemClock.elapsedRealtime()
        // Restore the canonical Room-expected set, not the pre-drop snapshot: if the DB was already
        // drifted when the snapshot was taken, the snapshot would preserve the gap and the next
        // migration's schema validation would crash the app.
        val canonical = OwnTVDatabase.EXPECTED_NON_UNIQUE_INDEXES[state.table].orEmpty()
        db.useWriterConnection { connection ->
            if (!ftsOnly) {
                canonical.forEach { connection.execSQL(it) }
            }
            if (state.ftsTable != null) {
                connection.execSQL("INSERT INTO `${state.ftsTable}`(`${state.ftsTable}`) VALUES('rebuild')")
            }
            if (state.triggerSql != null) connection.execSQL(state.triggerSql)
        }

        val restoredIndexCount = if (ftsOnly) 0 else canonical.size
        val msg = "Restored $restoredIndexCount indexes${if (state.ftsTable != null) " + FTS" else ""} on ${state.table} ms=${SystemClock.elapsedRealtime() - start}"
        // Zero is never valid for a table whose indexes we just dropped: it means the canonical set
        // is missing, so the table is now permanently index-less. Shout about it.
        if (!ftsOnly && canonical.isEmpty()) {
            Log.e(TAG, "$msg — no canonical indexes for ${state.table}, indexes were dropped and NOT restored")
        } else {
            Log.i(TAG, msg)
        }
    }

    private fun requireKnownTable(table: String) {
        require(table in KNOWN_TABLES) { "Unknown table: $table" }
    }

    private fun requireKnownAnalyzeTable(table: String) {
        require(table in KNOWN_ANALYZE_TABLES) { "Unknown table: $table" }
    }

    private fun requireKnownFtsTable(ftsTable: String) {
        require(ftsTable in KNOWN_FTS) { "Unknown FTS table: $ftsTable" }
    }

    private data class BulkIndexState(
        val table: String,
        val ftsTable: String?,
        val indexCreateSqls: List<String>,
        val triggerSql: String?,
    )

    /**
     * Write only `streamUrl` for [urls] (remoteId → url) of one playlist, through one prepared
     * statement in one transaction — the batch shape that avoids a per-row SAVEPOINT. For channels
     * whose content is unchanged but whose stored URL carries a value the provider renews on every
     * call, so the newest one is kept without rewriting the whole row.
     */
    suspend fun updateChannelStreamUrls(sourceId: Long, urls: Map<String, String>) {
        if (urls.isEmpty()) return
        db.useWriterConnection { connection ->
            connection.immediateTransaction {
                usePrepared("UPDATE `channels` SET `streamUrl` = ? WHERE `sourceId` = ? AND `remoteId` = ? AND `streamUrl` != ?") { statement ->
                    urls.forEach { (remoteId, url) ->
                        statement.bindText(1, url)
                        statement.bindLong(2, sourceId)
                        statement.bindText(3, remoteId)
                        statement.bindText(4, url)
                        statement.step()
                        statement.reset()
                    }
                }
            }
        }
    }

    companion object {
        const val CHUNK = 5_000
        const val CHUNK_FRESH = 10_000

        private const val TAG = "BulkInsertHelper"
        // Derived, never hand-maintained: restoreIndexes() rebuilds a table from its canonical
        // entry in EXPECTED_NON_UNIQUE_INDEXES, so a table that is bulk-droppable but missing from
        // that map would have its indexes dropped and never restored — silently, until the next
        // migration's schema validation crash-loops the app on upgrade (the 4.1.0 failure mode).
        // Deriving the set makes that combination impossible to express.
        internal val KNOWN_TABLES: Set<String> get() = OwnTVDatabase.EXPECTED_NON_UNIQUE_INDEXES.keys
        // Deliberately wider than KNOWN_TABLES: these are analyzed but never bulk-dropped.
        private val KNOWN_ANALYZE_TABLES: Set<String> get() = KNOWN_TABLES + setOf("categories", "epg_channels")
        private val KNOWN_FTS = setOf("channels_fts", "movies_fts", "series_fts")

        /** A table whose row count moved by more than one part in this many is analysed again. */
        private const val STATS_DRIFT_PART = 10L

        /**
         * Do a table's planner statistics need taking again? [indexes]: the names of its indexes.
         * [stats]: its rows of `sqlite_stat1` as (index name, stat), the stat being the row count
         * followed by the average rows per key ("48211 48211 37 1"). [rows]: how many rows it has now.
         *
         * Stale when an index has no statistics (never analysed, or dropped and rebuilt since), when
         * a stat cannot be read, or when the row count has moved by more than a tenth since.
         * An empty table has no statistics and reads as stale every time; analysing it costs nothing.
         */
        internal fun contentStatsStale(indexes: List<String>, stats: List<Pair<String?, String?>>, rows: Long): Boolean {
            if (stats.isEmpty()) return true
            val analysed = stats.mapNotNullTo(HashSet()) { it.first }
            if (indexes.any { it !in analysed }) return true
            // Each stat starts with the rows in its index; a partial index holds fewer, so take the most.
            val then = stats.maxOf { (_, stat) -> stat?.trim()?.substringBefore(' ')?.toLongOrNull() ?: return true }
            if (then <= 0L) return true
            return kotlin.math.abs(rows - then) * STATS_DRIFT_PART > then
        }

        // One app-wide lock for bulk-mode state + index/FTS DDL — held only for the short state
        // transitions (and the last writer's restore), never across a sync's insert loop.
        private val stateMutex = Mutex()
    }
}
