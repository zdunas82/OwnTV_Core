package tv.own.owntv.player

/**
 * Whether a film that has no picture when [NoFrameWatchdog]'s time is up is stuck or only slow.
 *
 * The 12 s count from the load, so on a slow panel the open alone can take half of them. A resume then
 * starts at the key frame before the resume point, up to 12 s of film earlier in an AVI, and the decoder has
 * to work through every frame in between before one is shown. On the Shield both together took longer than
 * 12 s every time: a hardware decoder doing its job at full speed was replaced by a software one that cannot
 * play the file at all. So the deadline only counts once nothing moves any more.
 */
internal class FirstFrameWait {

    private var framesPassed = 0

    /** A new item, or a new decoder for the same one. */
    fun reset() {
        framesPassed = 0
    }

    /**
     * Asked when the time is up, and again after every [RECHECK_MS].
     *
     * [framesQueued] is how many the decoder was given, [framesSkipped] how many it decoded on the way to the
     * start position. An [archive] always starts at its own beginning, so there only the skipped ones count.
     */
    fun keepWaiting(elapsedMs: Long, framesQueued: Int, framesSkipped: Int, archive: Boolean): Boolean {
        val moving = framesSkipped > framesPassed
        framesPassed = framesSkipped
        val stillOpening = framesQueued == 0 && !archive && elapsedMs < OPEN_LIMIT_MS
        return moving || stillOpening
    }

    companion object {
        const val RECHECK_MS = 4_000L

        /** With nothing to decode yet the wait is for the server, and another decoder would not shorten it. */
        const val OPEN_LIMIT_MS = 24_000L
    }
}
