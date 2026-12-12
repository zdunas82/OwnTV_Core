package tv.own.owntv.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.avi.AviExtractor
import androidx.media3.extractor.text.SubtitleParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** Small AVI files built here and read through Media3's own AVI reader, with and without the repair. */
class AviRepairTest {

    // ---- video -------------------------------------------------------------------------------------

    @Test
    fun `the stock reader sends B-frames backwards in time`() {
        val file = avi(video = listOf(I, P, B, B, P, B, B).map(::picture))
        // Shown in the order I B B P B B P; the stock times follow the file instead.
        assertEquals(listOf(0L, 40, 80, 120, 160, 200, 240), Player(file, repaired = false).play().video.timesMs)
    }

    @Test
    fun `frames get the times they are shown at`() {
        val player = Player(avi(video = listOf(I, P, B, B, P, B, B).map(::picture))).play()
        assertEquals(listOf(0L, 120, 40, 80, 240, 160, 200), player.video.timesMs)
    }

    @Test
    fun `a film without B-frames keeps its times`() {
        val player = Player(avi(video = listOf(I, P, P, I, P).map(::picture))).play()
        assertEquals(listOf(0L, 40, 80, 120, 160), player.video.timesMs)
        assertEquals(listOf(true, false, false, true, false), player.video.samples.map { it.key })
    }

    @Test
    fun `each frame keeps its own bytes`() {
        val pictures = listOf(I, P, B, B, P, B).map(::picture)
        val player = Player(avi(video = pictures)).play()
        assertSameFrames(pictures, player.video.samples)
    }

    @Test
    fun `the decoder gets the sequence header with the format`() {
        val player = Player(avi(video = listOf(LAYER + GOP + picture(I), picture(P)))).play()
        assertArrayEquals(LAYER, player.video.format.initializationData.single())
        assertEquals(MimeTypes.VIDEO_MP4V, player.video.format.sampleMimeType)
        // The header stays in the first frame too.
        assertArrayEquals(LAYER + GOP + picture(I), player.video.samples[0].data)
    }

    @Test
    fun `a packed B-frame moves into its placeholder`() {
        val p = picture(P)
        val b = picture(B)
        val placeholder = byteArrayOf(0, 0, 1, 0xB6.toByte(), 0x50, 0)
        val player = Player(avi(video = listOf(picture(I), p + b, placeholder, p + b, placeholder))).play()
        assertEquals(listOf(0L, 80, 40, 160, 120), player.video.timesMs)
        assertSameFrames(listOf(picture(I), p, b, p, b), player.video.samples)
    }

    @Test
    fun `a jump starts from a clean group`() {
        val player = Player(avi(video = listOf(I, P, B, B, I, P, B, B).map(::picture)))
        player.play(maxSamples = 3)
        player.seek(timeMs = 160)
        player.play()
        assertEquals(listOf(160L, 280, 200, 240), player.video.timesMs)
    }

    @Test
    fun `other video is left alone`() {
        val chunks = listOf(I, P, B).map(::picture)
        val player = Player(avi(video = chunks, fourcc = "H264")).play()
        assertEquals(listOf(0L, 40, 80), player.video.timesMs)
        assertTrue(player.video.format.initializationData.isEmpty())
    }

    // ---- audio -------------------------------------------------------------------------------------

    @Test
    fun `an audio chunk with many frames is cut into frames`() {
        val player = Player(avi(video = pictures(10), audio = chunks(frames = 12, perChunk = 4))).play()
        assertEquals((0L until 12).map { it * FRAME_MS }, player.audio.timesMs)
        assertTrue(player.audio.samples.all { it.data.size == FRAME_BYTES && it.key })
        assertEquals(48_000, player.audio.format.sampleRate)
        assertEquals(MimeTypes.AUDIO_AC3, player.audio.format.sampleMimeType)
    }

    @Test
    fun `frames cut across chunks are put back together`() {
        val sound = chunks(frames = 12, perChunk = 12).single()
        val cut = sound.toList().chunked(300).map { it.toByteArray() }
        val player = Player(avi(video = pictures(10), audio = cut)).play()
        assertEquals((0L until 12).map { it * FRAME_MS }, player.audio.timesMs)
        assertArrayEquals(sound, player.audio.samples.map { it.data }.reduce(ByteArray::plus))
    }

    @Test
    fun `sound stays with the picture after a jump`() {
        // Half a second of sound in the first chunk, then two frames a chunk: the usual shape of these files.
        val sound = chunks(frames = 16, perChunk = 16) + chunks(frames = 64, perChunk = 2, first = 16)
        val player = Player(avi(video = List(64) { if (it % 8 == 0) picture(I) else picture(P) }, audio = sound))
        player.play(maxSamples = 4)
        player.seek(timeMs = 1280)
        player.play()
        // Every frame carries its own number, so its true time is known.
        player.audio.samples.forEach { assertEquals(it.data[FRAME_NUMBER_AT] * FRAME_MS, it.timeUs / 1000) }
        assertTrue(player.audio.samples.size > 10)
    }

    @Test
    fun `a jump into the middle of a frame starts on the next one`() {
        val sound = chunks(frames = 60, perChunk = 60).single()
        val player = Player(avi(video = List(48) { if (it % 8 == 0) picture(I) else picture(P) }, audio = sound.toList().chunked(300).map { it.toByteArray() }))
        player.play(maxSamples = 4)
        player.seek(timeMs = 960)
        player.play()
        player.audio.samples.forEach {
            assertEquals(FRAME_BYTES, it.data.size)
            assertEquals((it.data[FRAME_NUMBER_AT] * FRAME_MS).toDouble(), it.timeUs / 1000.0, FRAME_MS.toDouble())
        }
        assertTrue(player.audio.samples.size > 10)
    }

    @Test
    fun `sound that is not what the file says still reaches the player`() {
        val noise = List(4) { ByteArray(100 * 1024) { i -> (i % 7).toByte() } }
        val player = Player(avi(video = pictures(4), audio = noise)).play()
        assertEquals(MimeTypes.AUDIO_AC3, player.audio.format.sampleMimeType)
    }

    // ---- jumps ------------------------------------------------------------------------------------

    @Test
    fun `a film resumed at once starts at a key frame close by, with the sound in its place`() {
        assertResumes(Player(unevenFilm()))
    }

    /** A key frame every 320 ms; the sound of 5000 is stored by the picture of 4500, so 4480 or the one before. */
    private fun assertResumes(player: Player) {
        player.open().seek(timeMs = 5000).play()
        assertTrue("${player.video.timesMs.first()}", player.video.timesMs.first() in 4160L..4480L)
        assertTrue(player.video.samples.first().key)
        assertEquals(160 - player.video.timesMs.first().toInt() / 40, player.video.samples.size)
        assertEveryPictureInItsPlace(player)
        assertEveryFrameInItsPlace(player)
        assertTrue(player.audio.timesMs.first() <= 5000)
    }

    @Test
    fun `the stock map starts far too early and loses its place`() {
        val file = unevenFilm()
        val stock = Player(file, repaired = false).open().seek(timeMs = 5000)
        val repaired = Player(file).open().seek(timeMs = 5000)
        assertTrue("${repaired.startedAt} - ${stock.startedAt}", repaired.startedAt - stock.startedAt > 45 * 49)
        stock.play()
        val first = stock.video.samples.first()
        assertTrue(first.timeUs / 1000 != numberOf(first) * 40L)
    }

    @Test
    fun `jumps forth and back keep every picture and sound in its place`() {
        val player = Player(unevenFilm()).play(maxSamples = 30)
        for (timeMs in listOf(6000L, 1000, 3333, 40, 5999, 0)) {
            player.seek(timeMs).play()
            assertTrue(player.video.timesMs.first() <= timeMs)
            assertTrue(player.audio.timesMs.first() <= timeMs)
            assertEveryPictureInItsPlace(player)
            assertEveryFrameInItsPlace(player)
        }
    }

    @Test
    fun `a jump to the start reads the sound stored before the first picture`() {
        val player = Player(unevenFilm()).play(maxSamples = 30).seek(timeMs = 0).play()
        assertEquals(0L, player.audio.timesMs.first())
        assertEquals(0L, player.video.timesMs.first())
        assertEquals(160, player.video.samples.size)
    }

    @Test
    fun `an index that counts from the start of the file is read too`() {
        assertResumes(Player(unevenFilm(fromFileStart = true)))
    }

    @Test
    fun `tracks that need no repair land in their place as well`() {
        // H.264 and AAC with one frame a chunk, 32 ms each.
        val sound = chunks(frames = 200, perChunk = 1)
        val player = Player(avi(numbered(160), sound, fourcc = "H264", soundByTime = true, aac = true))
        assertResumes(player)
        assertEquals(MimeTypes.AUDIO_AAC, player.audio.format.sampleMimeType)
    }

    @Test
    fun `without an index the film still plays`() {
        val player = Player(avi(numbered(16), chunks(frames = 20, perChunk = 2), index = false)).play()
        assertEveryPictureInItsPlace(player, count = 16)
        assertEquals(20, player.audio.samples.size)
    }

    /** 160 pictures and 200 sound frames, 6.4 s each; the sound in many small chunks first, then in large ones. */
    private fun unevenFilm(fromFileStart: Boolean = false) = avi(
        numbered(160),
        chunks(frames = 80, perChunk = 1) + chunks(frames = 120, perChunk = 8, first = 80),
        soundByTime = true,
        fromFileStart = fromFileStart,
    )

    /** Pictures that carry their number, every eighth a key frame. */
    private fun numbered(count: Int) = List(count) { picture(if (it % 8 == 0) I else P).also { p -> p[p.lastIndex] = it.toByte() } }

    private fun numberOf(picture: Sample) = picture.data.last().toInt() and 0xFF

    private fun assertEveryPictureInItsPlace(player: Player, count: Int? = null) {
        player.video.samples.forEach { assertEquals(numberOf(it) * 40L, it.timeUs / 1000) }
        assertTrue(player.video.samples.isNotEmpty())
        count?.let { assertEquals(it, player.video.samples.size) }
    }

    private fun assertEveryFrameInItsPlace(player: Player) {
        player.audio.samples.forEach { assertEquals((it.data[FRAME_NUMBER_AT].toInt() and 0xFF) * FRAME_MS.toDouble(), it.timeUs / 1000.0, 1.0) }
        assertTrue(player.audio.samples.isNotEmpty())
    }

    // ---- the file ---------------------------------------------------------------------------------

    private fun picture(type: Int): ByteArray =
        byteArrayOf(0, 0, 1, 0xB6.toByte(), ((type shl 6) or 0x10).toByte()) + ByteArray(40) { (type * 10 + it + 2).toByte() }

    private fun pictures(count: Int) = List(count) { picture(if (it == 0) I else P) }

    /** AC-3 at 64 kbit/s and 48 kHz: 256 bytes and 32 ms a frame, numbered from [first]. */
    private fun chunks(frames: Int, perChunk: Int, first: Int = 0): List<ByteArray> =
        (first until first + frames).map { number ->
            ByteArray(FRAME_BYTES).also {
                byteArrayOf(0x0B, 0x77, 0, 0, 8, 0x40, 0x40).copyInto(it)
                it[FRAME_NUMBER_AT] = number.toByte()
            }
        }.chunked(perChunk) { it.reduce(ByteArray::plus) }

    /**
     * 25 pictures a second; the chunks of sound are spread evenly between them, or with [soundByTime] each
     * stands half a second before its time, as most files have it.
     */
    private fun avi(
        video: List<ByteArray>,
        audio: List<ByteArray> = emptyList(),
        fourcc: String = "XVID",
        soundByTime: Boolean = false,
        aac: Boolean = false,
        fromFileStart: Boolean = false,
        index: Boolean = true,
    ): ByteArray {
        val soundBytes = audio.sumOf { it.size }
        // AC-3 counts bytes; AAC counts chunks of 32 ms and says so with a sample size of 0.
        val soundHeader = if (aac) ints(0, 0, 0, 0, 32, 1000, 0, audio.size, 0, 0, 0, 0, 0) else ints(0, 0, 0, 0, 1, 8000, 0, soundBytes, 0, 0, 1, 0, 0)
        val streams = buildList {
            add(
                list(
                    "strl",
                    chunk("strh", text("vids") + text(fourcc) + ints(0, 0, 0, 1, 25, 0, video.size, 0, 0, 0, 0, 0)) +
                        chunk("strf", ints(40, 640, 360, 1) + text(fourcc) + ints(0, 0, 0, 0, 0)),
                ),
            )
            if (audio.isNotEmpty()) {
                add(
                    list(
                        "strl",
                        chunk("strh", text("auds") + soundHeader) +
                            chunk("strf", shorts(if (aac) 0xFF else 0x2000, 2) + ints(48_000, 8000) + shorts(1, 0, 0)),
                    ),
                )
            }
        }.reduce(ByteArray::plus)
        val header = list("hdrl", chunk("avih", ints(40_000, 0, 0, if (index) 0x10 else 0, video.size, 0, if (audio.isEmpty()) 1 else 2, 0, 640, 360, 0, 0, 0, 0)) + streams)

        val movi = ByteArrayOutputStream().apply { write(text("movi")) }
        val entries = ByteArrayOutputStream()
        val moviAt = if (fromFileStart) 12 + header.size + 8 else 0
        fun add(name: String, data: ByteArray, key: Boolean) {
            entries.write(text(name) + ints(if (key) 0x10 else 0, moviAt + movi.size(), data.size))
            movi.write(chunk(name, data))
        }
        val sound = audio.toMutableList()
        fun soundSoFarMs(): Int = (soundBytes - sound.sumOf { chunk -> chunk.size }) / 8
        video.forEachIndexed { i, picture ->
            while (soundByTime && sound.isNotEmpty() && soundSoFarMs() <= i * 40 + 500) add("01wb", sound.removeAt(0), key = true)
            add("00dc", picture, key = picture.indices.any { picture.startsPictureAt(it) && picture[it + 4].toInt() and 0xC0 == 0 })
            while (!soundByTime && sound.isNotEmpty() && audio.size - sound.size <= (i + 1) * audio.size / video.size) add("01wb", sound.removeAt(0), key = true)
        }
        sound.forEach { add("01wb", it, key = true) }
        val body = text("AVI ") + header + chunk("LIST", movi.toByteArray()) + if (index) chunk("idx1", entries.toByteArray()) else chunk("JUNK", ByteArray(16))
        return text("RIFF") + ints(body.size) + body
    }

    private fun ByteArray.startsPictureAt(i: Int) =
        i + 4 < size && this[i].toInt() == 0 && this[i + 1].toInt() == 0 && this[i + 2].toInt() == 1 && this[i + 3] == 0xB6.toByte()

    private fun text(s: String) = s.toByteArray(Charsets.ISO_8859_1)
    private fun ints(vararg v: Int) = v.flatMap { n -> List(4) { (n shr (8 * it)).toByte() } }.toByteArray()
    private fun shorts(vararg v: Int) = v.flatMap { n -> List(2) { (n shr (8 * it)).toByte() } }.toByteArray()
    private fun chunk(name: String, data: ByteArray) = text(name) + ints(data.size) + data + ByteArray(data.size % 2)
    private fun list(type: String, data: ByteArray) = chunk("LIST", text(type) + data)

    private fun assertSameFrames(expected: List<ByteArray>, actual: List<Sample>) {
        assertEquals(expected.size, actual.size)
        expected.zip(actual).forEach { (e, a) -> assertArrayEquals(e, a.data) }
    }

    // ---- the player's side ------------------------------------------------------------------------

    private class Sample(val timeUs: Long, val key: Boolean, val data: ByteArray)

    /** Cuts samples out of the bytes written, the way Media3's SampleQueue does. */
    private class Track : TrackOutput {
        lateinit var format: Format
        val samples = mutableListOf<Sample>()
        private var bytes = ByteArrayOutputStream()
        val timesMs get() = samples.map { it.timeUs / 1000 }

        fun clear() {
            samples.clear()
            bytes = ByteArrayOutputStream()
        }

        override fun format(format: Format) { this.format = format }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val buffer = ByteArray(length)
            return input.read(buffer, 0, length).also { if (it > 0) bytes.write(buffer, 0, it) }
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            bytes.write(ByteArray(length).also { data.readBytes(it, 0, length) })
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val end = bytes.size() - offset
            samples += Sample(timeUs, flags and C.BUFFER_FLAG_KEY_FRAME != 0, bytes.toByteArray().copyOfRange(end - size, end))
        }
    }

    private class Player(private val file: ByteArray, repaired: Boolean = true) : ExtractorOutput {
        private val tracks = mutableMapOf<Int, Track>()
        private var map: SeekMap? = null
        private var position = 0L
        private val extractor: Extractor =
            AviExtractor(0, SubtitleParser.Factory.UNSUPPORTED).let { if (repaired) AviRepairExtractor(it) else it }

        val video get() = tracks.getValue(0)
        val audio get() = tracks.getValue(1)

        init { extractor.init(this) }

        override fun track(id: Int, type: Int): TrackOutput = tracks.getOrPut(id) { Track() }
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) { map = seekMap }

        /** Reads up to the index, as a film resumed in the middle does before its first jump. */
        fun open() = readWhile { map == null }

        fun play(maxSamples: Int = Int.MAX_VALUE) = readWhile { tracks.values.sumOf { it.samples.size } < maxSamples }

        private fun readWhile(wanted: () -> Boolean): Player {
            val holder = PositionHolder()
            while (wanted()) {
                var at = position.toInt()
                val reader = DataReader { target, offset, length ->
                    if (at >= file.size) return@DataReader C.RESULT_END_OF_INPUT
                    // At most 100 bytes a read, as a network gives them.
                    minOf(length, file.size - at, 100).also { file.copyInto(target, offset, at, at + it); at += it }
                }
                val input = DefaultExtractorInput(reader, position, file.size.toLong())
                var result = Extractor.RESULT_CONTINUE
                while (result == Extractor.RESULT_CONTINUE && wanted()) {
                    result = extractor.read(input, holder)
                }
                when (result) {
                    Extractor.RESULT_END_OF_INPUT -> return this
                    Extractor.RESULT_SEEK -> position = holder.position
                    else -> position = input.position
                }
            }
            return this
        }

        /** Where the last jump started to read. */
        val startedAt get() = jump
        private var jump = 0L

        fun seek(timeMs: Long): Player {
            val point = checkNotNull(map).getSeekPoints(timeMs * 1000).first
            tracks.values.forEach(Track::clear)
            position = point.position
            jump = position
            extractor.seek(point.position, timeMs * 1000)
            return this
        }
    }

    private companion object {
        const val I = 0
        const val P = 1
        const val B = 2
        const val FRAME_BYTES = 256
        const val FRAME_MS = 32L
        const val FRAME_NUMBER_AT = 100

        /** A video object, a video object layer (the part a decoder cannot do without) and a group header. */
        val LAYER = byteArrayOf(0, 0, 1, 0, 0, 0, 1, 0x20, 0x48, 0x22, 0x33)
        val GOP = byteArrayOf(0, 0, 1, 0xB3.toByte(), 0x10, 0x07)

        /** Media3 asks the device name whether it runs under Robolectric; the stub has none, not even "". */
        init {
            val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
            val name = android.os.Build::class.java.getDeclaredField("FINGERPRINT")
            @Suppress("DEPRECATION")
            if (android.os.Build.FINGERPRINT == null) unsafe.putObject(unsafe.staticFieldBase(name), unsafe.staticFieldOffset(name), "")
        }
    }
}
