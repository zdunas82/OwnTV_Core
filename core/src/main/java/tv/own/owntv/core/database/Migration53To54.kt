package tv.own.owntv.core.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * v53 → v54 (Poterx): `channels.addedAt` — when the provider added the channel, from the Xtream `added`
 * stamp, for the Live TV "Recently added" list. Null for every existing row until the next sync fills it
 * in (the channel hash folds it in, so that sync rewrites each Xtream channel once). Additive only, and
 * no index: the list reads a few hundred rows of one playlist. Last hop, so it carries
 * [OwnTVDatabase.healSchema] (standing rule).
 */
val MIGRATION_53_54 = object : Migration(53, 54) {
    override fun migrate(connection: SQLiteConnection) {
        if (!OwnTVDatabase.hasColumn(connection, "channels", "addedAt")) {
            connection.execSQL("ALTER TABLE `channels` ADD COLUMN `addedAt` INTEGER")
        }
        OwnTVDatabase.healSchema(connection)
    }
}
