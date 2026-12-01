package tv.own.owntv.core.util

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.work.ForegroundInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The last few times a background job asked Android to run it in the foreground, kept for the
 * crash report ([CrashRecorder]).
 *
 * Poterx, December 2026: one phone on Android 17 crashed three times with
 * `CannotPostForegroundServiceNotificationException: Bad notification for startForeground`. Android
 * throws that on the main thread, long after the job asked, and keeps the reason (a missing channel,
 * an icon it refused) in the system log only — the report could not even say which job it was. Each
 * line here names the job, its notification channel and whether that channel exists at that moment,
 * so the next such report does.
 *
 * In memory only, a dozen lines, the same line repeated collapsed into a count: a guide sync updates
 * its notification every few seconds and must not push everything else out.
 */
object ForegroundNotes {

    private const val KEEP = 12

    private val ring = NoteRing(KEEP)

    /** [job] is about to go foreground (or update its notification) with [info]. Never throws. */
    fun note(context: Context, job: String, info: ForegroundInfo) {
        note(context, job, info.notificationId, info.foregroundServiceType, info.notification)
    }

    /** The same for a service that calls startForeground itself. Never throws. */
    fun note(context: Context, job: String, id: Int, type: Int, notification: Notification) {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            val channelId = notification.channelId
            val channel = channelId?.let { manager?.getNotificationChannel(it) }
            ring.add(
                stamp(),
                describe(
                    job = job,
                    id = id,
                    type = type,
                    channelId = channelId,
                    channelExists = channel != null,
                    importance = channel?.importance,
                    notificationsOn = manager?.areNotificationsEnabled(),
                    hasIcon = notification.smallIcon != null,
                ),
            )
        }
    }

    /** Android refused [job]'s request outright (the exception reached the job, not the main thread). */
    fun refused(job: String, error: Throwable) {
        runCatching { ring.add(stamp(), "$job refused: ${error.javaClass.simpleName}: ${error.message.orEmpty().take(160)}") }
    }

    /** The lines, oldest first; empty when no job went foreground in this process. */
    fun snapshot(): String = ring.snapshot()

    internal fun describe(
        job: String,
        id: Int,
        type: Int,
        channelId: String?,
        channelExists: Boolean,
        importance: Int?,
        notificationsOn: Boolean?,
        hasIcon: Boolean,
    ): String = buildString {
        append(job)
        append(" id=").append(id)
        append(" type=").append(typeName(type))
        append(" channel=").append(channelId ?: "none")
        append(if (channelExists) " importance=${importance ?: "?"}" else " MISSING")
        append(" notifications=").append(
            when (notificationsOn) {
                true -> "on"
                false -> "off"
                null -> "?"
            },
        )
        append(" icon=").append(if (hasIcon) "yes" else "NO")
    }

    /** `ServiceInfo.FOREGROUND_SERVICE_TYPE_*`, by name for the two the workers use. */
    internal fun typeName(type: Int): String = when (type) {
        0 -> "none"
        DATA_SYNC -> "dataSync"
        MEDIA_PLAYBACK -> "mediaPlayback"
        else -> type.toString()
    }

    private fun stamp(): String = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

    // ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC / _MEDIA_PLAYBACK (API 29), as values so the
    // unit test runs without the Android stubs.
    private const val DATA_SYNC = 1
    private const val MEDIA_PLAYBACK = 2
}

/** A short history where a line repeating the previous one bumps a count instead of a new entry. */
internal class NoteRing(private val keep: Int) {

    private class Entry(var stamp: String, val text: String, var count: Int)

    private val entries = ArrayDeque<Entry>()

    @Synchronized
    fun add(stamp: String, text: String) {
        val last = entries.lastOrNull()
        if (last != null && last.text == text) {
            last.stamp = stamp
            last.count++
            return
        }
        entries.addLast(Entry(stamp, text, 1))
        while (entries.size > keep) entries.removeFirst()
    }

    @Synchronized
    fun snapshot(): String = entries.joinToString("\n") { e ->
        if (e.count > 1) "${e.stamp} ${e.text} (x${e.count})" else "${e.stamp} ${e.text}"
    }
}
