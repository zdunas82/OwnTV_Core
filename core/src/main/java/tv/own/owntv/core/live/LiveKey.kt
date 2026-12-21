package tv.own.owntv.core.live

/** Which set of channels a Live TV list is showing. */
sealed interface LiveKey {
    data object Favorites : LiveKey
    data object History : LiveKey
    /** Every channel the provider says keeps an archive. A filter over ALL, not a stored category —
     *  and independent of the guide, so it works for users with no EPG. */
    data object Catchup : LiveKey
    /** Poterx: the channels the provider added most recently (Xtream `added`), newest first — at most
     *  [RECENT_CHANNELS_LIMIT], from the last [RECENT_CHANNELS_DAYS] days. Like [Catchup] a filter over
     *  ALL, not a stored category, so it stays right after every re-sync and needs no sync work. */
    data object Recent : LiveKey
    data object All : LiveKey
    data class Folder(val id: Long) : LiveKey
    /** A user-created combined category; [id] is its "custom:<uuid>" customization key. */
    data class Custom(val id: String) : LiveKey
}

// Persistence for the "remember last category" toggles. Both apps read and write the same stored
// string, so the encoding lives here: a second copy is a typo away from an app forgetting where the
// other one left the user. Movies and Series store their selection in the same form.
fun LiveKey.serialize(): String = when (this) {
    LiveKey.Favorites -> "FAV"
    LiveKey.History -> "HIST"
    LiveKey.Catchup -> "CATCHUP"
    LiveKey.Recent -> "RECENT"
    LiveKey.All -> "ALL"
    is LiveKey.Folder -> "FOLDER:$id"
    is LiveKey.Custom -> "CUSTOM:$id"
}

fun parseLiveKey(s: String): LiveKey? = when {
    s == "FAV" -> LiveKey.Favorites
    s == "HIST" -> LiveKey.History
    s == "CATCHUP" -> LiveKey.Catchup
    s == "RECENT" -> LiveKey.Recent
    s == "ALL" -> LiveKey.All
    s.startsWith("FOLDER:") -> s.removePrefix("FOLDER:").toLongOrNull()?.let { LiveKey.Folder(it) }
    s.startsWith("CUSTOM:") -> LiveKey.Custom(s.removePrefix("CUSTOM:"))
    else -> null
}

/** Poterx: how far back "Recently added" looks, and how many channels it shows at most. A panel that
 *  imports hundreds of channels at once would otherwise bury the few the user is looking for. */
const val RECENT_CHANNELS_DAYS = 30
const val RECENT_CHANNELS_LIMIT = 50

/** The oldest `addedAt` (epoch ms) that still counts as recently added, at [nowMs]. */
fun recentChannelsSince(nowMs: Long = System.currentTimeMillis()): Long =
    nowMs - RECENT_CHANNELS_DAYS * 24L * 60 * 60 * 1000
