package tv.own.owntv.player

import tv.own.owntv.core.player.EnginePreference

/**
 * Which engine order a film, an episode or an archive opens with, before the per-item pin and DRM have
 * their say (see [OwnTVPlayer]'s `loadUrl`). Pure, so the rules are pinned by a unit test.
 */
internal object VodRouting {

    /**
     * Poterx: catch-up and live rewind start on ExoPlayer, and an AVI file starts on mpv, whatever the
     * Movies & Series [setting] says. An "only" setting keeps its engine in both cases.
     */
    fun rule(setting: EnginePreference, isArchive: Boolean, url: String): EnginePreference = when {
        !setting.allowsHandover -> setting
        isArchive -> EnginePreference.EXO_FIRST
        isAvi(url) -> EnginePreference.MPV_FIRST
        else -> setting
    }

    /**
     * Whether [url] names an AVI file, by the extension of its last path segment.
     *
     * AVI stores no timestamps, and Media3's reader makes them up from the position of each chunk in the
     * file. That breaks in two ways a film on a Google TV Streamer (MediaTek) showed at once:
     *  - MPEG-4 video with B-frames is stored in decoding order, so every B-frame came out of the decoder
     *    "later" than the frame shown after it: 5012 of 12192 frames went backwards, 13 fps reached the
     *    screen instead of 24. (The Shield's decoder sorts the times itself, which hid it.)
     *  - a chunk of AC-3 may hold more than one frame, which passthrough counts as one: the audio clock
     *    jumped 0.2 s twice a second and the film ran about 20% fast.
     * mpv (FFmpeg) rebuilds both from the streams themselves and played the same film at 24.0 fps.
     */
    fun isAvi(url: String): Boolean {
        val path = url.trim().substringBefore('#').substringBefore('?')
        val extension = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
        return extension == "avi" || extension == "divx"
    }
}
