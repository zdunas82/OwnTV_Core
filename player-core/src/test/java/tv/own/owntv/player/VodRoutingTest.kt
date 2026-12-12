package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.player.EnginePreference

/** Films follow the setting, except AVI (mpv) and archives (ExoPlayer); an "only" setting always holds. */
class VodRoutingTest {

    private fun rule(setting: EnginePreference, url: String = "http://a.test/movie/u/p/1.mkv", isArchive: Boolean = false) =
        VodRouting.rule(setting, isArchive, url)

    @Test
    fun `a film follows the setting`() {
        EnginePreference.entries.forEach { assertEquals(it, rule(it)) }
    }

    @Test
    fun `an avi film starts on mpv and may still hand over`() {
        val avi = "http://a.test/movie/u/p/1.avi"
        assertEquals(EnginePreference.MPV_FIRST, rule(EnginePreference.EXO_FIRST, avi))
        assertEquals(EnginePreference.MPV_FIRST, rule(EnginePreference.MPV_FIRST, avi))
    }

    @Test
    fun `an only setting keeps its engine for avi and archives`() {
        val avi = "http://a.test/movie/u/p/1.avi"
        listOf(EnginePreference.EXO_ONLY, EnginePreference.MPV_ONLY).forEach {
            assertEquals(it, rule(it, avi))
            assertEquals(it, rule(it, isArchive = true))
        }
    }

    @Test
    fun `an archive starts on exoplayer`() {
        assertEquals(EnginePreference.EXO_FIRST, rule(EnginePreference.MPV_FIRST, isArchive = true))
        assertEquals(EnginePreference.EXO_FIRST, rule(EnginePreference.EXO_FIRST, isArchive = true))
    }

    @Test
    fun `avi is told by the last segment's extension alone`() {
        listOf(
            "http://a.test/series/u/p/22.avi",
            "http://a.test/series/u/p/22.AVI?token=x.mkv",
            "https://a.test/f/film.divx#t=10",
            "file:///storage/emulated/0/Movies/Some%20film.avi",
            "/storage/emulated/0/Movies/Some film.avi",
        ).forEach { assertTrue(it, VodRouting.isAvi(it)) }
        listOf(
            "http://a.test/movie/u/p/1.mkv",
            "http://a.test/movies.avi/1.mp4",
            "http://a.test/play?file=film.avi",
            "http://a.test/movie/avi",
            "",
        ).forEach { assertFalse(it, VodRouting.isAvi(it)) }
    }
}
