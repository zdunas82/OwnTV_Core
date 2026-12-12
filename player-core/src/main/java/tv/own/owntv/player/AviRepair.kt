package tv.own.owntv.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableBitArray
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingExtractorInput
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingExtractorsFactory
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.avi.AviExtractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.Ac3Reader
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.MpegAudioReader
import androidx.media3.extractor.ts.TsPayloadReader
import java.io.EOFException

/**
 * AVI files as ExoPlayer needs them. The container stores no timestamps, and Media3's [AviExtractor]
 * gives every chunk the time of its position in the file, which is wrong in four ways:
 *
 *  - **MPEG-4 video (Xvid, DivX) is stored in decoding order**, so a B-frame carries a later time than
 *    the frame shown after it. A decoder that passes times through (MediaTek, Google TV Streamer) then
 *    hands out frames that go backwards: 5012 of 12192 in one film, 13 fps on screen instead of 24.
 *    [VideoTrack] works out the display times.
 *  - **The video header (VOL) is only in the first chunk**, so a film resumed in the middle reached the
 *    decoder without one and failed. [VideoTrack] puts it into the format.
 *  - **An audio chunk is not an audio frame.** Passthrough counts one AC-3 frame per chunk, so chunks
 *    holding more made the audio clock jump 0.2 s twice a second and the film run about 20% fast.
 *    [AudioTrack] re-cuts AC-3 and MPEG audio into frames and counts time from them.
 *  - **Nor are audio chunks equally long**, yet a jump looked for its place in the file as if they were,
 *    and took the earliest place of all tracks: up to minutes before the picture that was wanted, all of it
 *    to be downloaded and decoded first (40 s in one film), with the video counted from the wrong frame and
 *    the sound as far off as the guess. [AviSeekMap] starts at the key frame itself.
 *
 * mpv (FFmpeg) rebuilds all this too, but needs more connections to open an AVI: over a slow panel it ran
 * into our own 10 s limit, so sending these films to mpv instead was not a fix.
 */
internal class AviRepairExtractorsFactory(base: ExtractorsFactory) : ForwardingExtractorsFactory(base) {

    override fun createExtractors(): Array<Extractor> = repair(super.createExtractors())

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        repair(super.createExtractors(uri, responseHeaders))

    private fun repair(extractors: Array<Extractor>): Array<Extractor> =
        Array(extractors.size) { i -> extractors[i].let { if (it is AviExtractor) AviRepairExtractor(it) else it } }

    // The stock forwarding setters return the wrapped factory, which would drop this one on the way into
    // DefaultMediaSourceFactory. The wrapped DefaultExtractorsFactory changes in place.
    override fun setSubtitleParserFactory(factory: SubtitleParser.Factory): ExtractorsFactory {
        super.setSubtitleParserFactory(factory)
        return this
    }

    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecs: Int): ExtractorsFactory {
        super.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs)
        return this
    }

    override fun setParseHagcMetadata(parse: Boolean): ExtractorsFactory {
        super.setParseHagcMetadata(parse)
        return this
    }
}

/** An [AviExtractor] whose tracks pass through [VideoTrack] and [AudioTrack], and whose jumps go by [AviSeekMap]. */
internal class AviRepairExtractor(avi: Extractor) : ForwardingExtractor(avi) {

    private val tracks = mutableListOf<RepairedTrack>()

    /** Whether the file's headers and index may still go by; they are read before the first sample. */
    private var awaitingIndex = true
    private var headers = emptyList<AviStreamHeader?>()
    private var moviStart = 0L

    override fun init(output: ExtractorOutput) {
        tracks.clear()
        awaitingIndex = true
        headers = emptyList()
        super.init(object : ForwardingExtractorOutput(output) {
            override fun track(id: Int, type: Int): TrackOutput {
                val out = super.track(id, type)
                val repaired = when (type) {
                    C.TRACK_TYPE_VIDEO -> VideoTrack(out, id)
                    C.TRACK_TYPE_AUDIO -> AudioTrack(out, id)
                    else -> return out
                }
                tracks += repaired
                return repaired
            }

            override fun seekMap(seekMap: SeekMap) = super.seekMap(AviSeekMap.of(seekMap, tracks) ?: seekMap)
        })
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val result = super.read(if (awaitingIndex) HeaderWatcher(input) else input, seekPosition)
        if (result == Extractor.RESULT_END_OF_INPUT) tracks.forEach(RepairedTrack::finish)
        return result
    }

    override fun seek(position: Long, timeUs: Long) {
        super.seek(position, timeUs)
        tracks.forEach {
            it.reset()
            it.startAt(position)
        }
    }

    /** The part of the file whose own header has just gone by, and which is read whole next. */
    private var next: ((data: ByteArray, at: Int, size: Int) -> Unit)? = null
    private var nextSize = 0

    /** Sees the stream headers and the index as the stock reader reads them: a small header, then the body at once. */
    private inner class HeaderWatcher(input: ExtractorInput) : ForwardingExtractorInput(input) {

        override fun readFully(target: ByteArray, offset: Int, length: Int) {
            super.readFully(target, offset, length)
            val body = next
            if (body != null && length == nextSize) {
                next = null
                body(target, offset, length)
            } else if (length == AviFile.LIST_HEADER_BYTES && AviFile.isList(target, offset, "hdrl")) {
                nextSize = AviFile.int(target, offset + 4) - 4
                next = { data, at, size -> headers = AviFile.streamHeaders(data, at, size) }
            } else if (length == AviFile.CHUNK_HEADER_BYTES && AviFile.isNamed(target, offset, "idx1")) {
                nextSize = AviFile.int(target, offset + 4)
                next = ::onIndex
            }
        }

        override fun peekFully(target: ByteArray, offset: Int, length: Int) {
            super.peekFully(target, offset, length)
            if (length == AviFile.LIST_HEADER_BYTES && AviFile.isList(target, offset, "movi")) moviStart = position
        }
    }

    private fun onIndex(data: ByteArray, at: Int, size: Int) {
        awaitingIndex = false
        tracks.forEach { track ->
            track.index = AviStreamIndex.read(data, at, size, moviStart, track.id, track.chunkKinds)
            track.header = headers.getOrNull(track.id)
        }
    }
}

/** What a stream's header (`strh`) says about its chunks. */
internal class AviStreamHeader(
    /** How many frames, or for sound of a constant bit rate how many samples, the stream has. */
    val length: Int,
    /** The size of one sample, or 0 when every chunk is one frame of its own size. */
    val sampleSize: Int,
)

/** The little of the container the repair reads for itself. All numbers are little-endian. */
internal object AviFile {

    const val CHUNK_HEADER_BYTES = 8
    const val LIST_HEADER_BYTES = 12
    private const val LENGTH_AT = 32
    private const val SAMPLE_SIZE_AT = 44

    fun int(data: ByteArray, at: Int): Int =
        (3 downTo 0).fold(0) { value, i -> (value shl 8) or (data[at + i].toInt() and 0xFF) }

    fun isNamed(data: ByteArray, at: Int, name: String): Boolean = name.indices.all { data[at + it].toInt() == name[it].code }

    fun isList(data: ByteArray, at: Int, type: String): Boolean = isNamed(data, at, "LIST") && isNamed(data, at + 8, type)

    /** The `strh` of every stream, in order, from the body of the header list. */
    fun streamHeaders(data: ByteArray, at: Int, size: Int): List<AviStreamHeader?> = buildList {
        eachChunk(data, at, at + size) { stream, end ->
            if (end - stream >= LIST_HEADER_BYTES && isList(data, stream, "strl")) {
                var header: AviStreamHeader? = null
                eachChunk(data, stream + LIST_HEADER_BYTES, end) { chunk, chunkEnd ->
                    val body = chunk + CHUNK_HEADER_BYTES
                    if (header == null && isNamed(data, chunk, "strh") && chunkEnd >= body + SAMPLE_SIZE_AT + 4) {
                        header = AviStreamHeader(int(data, body + LENGTH_AT), int(data, body + SAMPLE_SIZE_AT))
                    }
                }
                add(header)
            }
        }
    }

    private inline fun eachChunk(data: ByteArray, from: Int, to: Int, onChunk: (at: Int, end: Int) -> Unit) {
        var at = from
        while (at + CHUNK_HEADER_BYTES <= to) {
            val size = int(data, at + 4)
            if (size < 0 || size > to - at - CHUNK_HEADER_BYTES) return
            onChunk(at, at + CHUNK_HEADER_BYTES + size)
            at += CHUNK_HEADER_BYTES + size + size % 2
        }
    }
}

/** Where one stream's chunks are, from the classic index (`idx1`): one entry per chunk, in file order. */
internal class AviStreamIndex private constructor(
    private val positions: LongArray,
    /** How many bytes of the stream come before each chunk; the total is last. */
    private val bytesBefore: LongArray,
    /** Which chunks are key frames. */
    val keys: IntArray,
) {
    val count: Int get() = positions.size
    val bytes: Long get() = bytesBefore[count]

    fun position(chunk: Int): Long = positions[chunk]

    fun bytesBefore(chunk: Int): Long = bytesBefore[chunk]

    /** The first chunk that is not before [position]; [count] when there is none. */
    fun firstFrom(position: Long): Int = positions.binarySearch(position).let { if (it < 0) -it - 1 else it }

    /** How many chunks with nothing in them follow one another from [chunk] on; they make no sample. */
    fun emptyFrom(chunk: Int): Int = (chunk until count).takeWhile { bytesBefore[it + 1] == bytesBefore[it] }.size

    /** The place in [keys] of the last key frame not after [chunk]; the first one when all are after it. */
    fun keyUpTo(chunk: Int): Int = keys.binarySearch(chunk).let { if (it < 0) -it - 2 else it }.coerceAtLeast(0)

    companion object {
        private const val ENTRY_BYTES = 16
        private const val FLAGS_AT = 4
        private const val POSITION_AT = 8
        private const val SIZE_AT = 12
        private const val KEY_FRAME = 0x10

        /** The entries of stream [id] with one of the [kinds] ("dc", "wb"), or null when they make no sense. */
        fun read(data: ByteArray, at: Int, size: Int, moviStart: Long, id: Int, kinds: List<String>): AviStreamIndex? {
            if (size < ENTRY_BYTES) return null
            // Positions count from the start of the file or from the word "movi", depending on who wrote them.
            val from = if (AviFile.int(data, at + POSITION_AT) > moviStart) 0L else moviStart + AviFile.CHUNK_HEADER_BYTES
            val names = kinds.map { "${id / 10}${id % 10}$it" }
            val end = at + size - ENTRY_BYTES
            fun mine(entry: Int) = names.any { AviFile.isNamed(data, entry, it) }
            val count = (at..end step ENTRY_BYTES).count(::mine)
            val positions = LongArray(count)
            val before = LongArray(count + 1)
            val keys = IntArray(count)
            var chunk = 0
            var keyCount = 0
            for (entry in at..end step ENTRY_BYTES) {
                if (!mine(entry)) continue
                positions[chunk] = from + AviFile.int(data, entry + POSITION_AT)
                if (chunk > 0 && positions[chunk] <= positions[chunk - 1]) return null
                before[chunk + 1] = before[chunk] + AviFile.int(data, entry + SIZE_AT).coerceAtLeast(0)
                if (AviFile.int(data, entry + FLAGS_AT) and KEY_FRAME != 0) keys[keyCount++] = chunk
                chunk++
            }
            return if (count == 0) null else AviStreamIndex(positions, before, keys.copyOf(keyCount))
        }
    }
}

/**
 * Where to read from for a jump: the video's last key frame before the wanted time, and nothing earlier, so
 * that the video is counted from the frame that is really there. Sound is stored a little ahead of its
 * picture, so right after a key frame its first moment may lie before that frame; the key frame before it
 * is taken then, unless that is far back.
 */
internal class AviSeekMap private constructor(
    private val stock: SeekMap,
    private val video: RepairedTrack,
    private val index: AviStreamIndex,
    private val sound: List<RepairedTrack>,
) : SeekMap {

    override fun isSeekable() = true

    override fun getDurationUs() = stock.durationUs

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        val wanted = index.keyUpTo(video.chunkAt(timeUs))
        val earliest = index.keyUpTo(video.chunkAt(timeUs - LOOK_BACK_US))
        var key = wanted
        while (key > earliest && sound.any { it.startTimeUs(index.position(index.keys[key])) > timeUs }) key--
        val first = point(key)
        return if (key + 1 < index.keys.size) SeekMap.SeekPoints(first, point(key + 1)) else SeekMap.SeekPoints(first)
    }

    /** The first key frame stands for the start of the file, with the sound stored before it. */
    private fun point(key: Int): SeekPoint =
        if (key == 0) stock.getSeekPoints(0).first
        else SeekPoint(video.chunkTimeUs(index.keys[key]), index.position(index.keys[key]))

    companion object {
        private const val LOOK_BACK_US = 2_000_000L

        /** Null when the file does not say enough; the [stock] map is as good as it gets then. */
        fun of(stock: SeekMap, tracks: List<RepairedTrack>): AviSeekMap? {
            val video = tracks.firstOrNull { it is VideoTrack } ?: return null
            val index = video.index ?: return null
            if (!stock.isSeekable || index.keys.isEmpty() || video.durationUs <= 0) return null
            return AviSeekMap(stock, video, index, tracks.filter { it is AudioTrack && it.index != null })
        }
    }
}

/**
 * Collects a whole chunk before anything is done with it. A track whose codec needs no repair ([takes]
 * says no to its format) is passed straight through.
 */
internal abstract class RepairedTrack(protected val out: TrackOutput, val id: Int) : TrackOutput {

    /** How the names of this track's chunks end. */
    abstract val chunkKinds: List<String>
    var index: AviStreamIndex? = null
    var header: AviStreamHeader? = null

    /** What to add to the stock reader's times since the last jump. */
    private var shiftUs = 0L

    /** The first chunk read after the last jump, or -1. */
    protected var startChunk = -1
        private set

    private var repairing = false
    private var data = ByteArray(0)
    private var length = 0

    /** Whether this track's codec is one to repair; the track keeps [format] and sends its own. */
    protected abstract fun takes(format: Format): Boolean

    /** One whole chunk: [data] up to [size], valid during the call only. */
    protected abstract fun onChunk(timeUs: Long, flags: Int, data: ByteArray, size: Int)

    /** The end of the file: send everything held back. */
    abstract fun finish()

    /** Playback jumps: forget the chunk in progress and everything held back. */
    open fun reset() {
        length = 0
    }

    var durationUs = 0L
        private set

    /** How many chunks the stock reader takes the track for, all equally long. */
    private fun chunkCount(): Int {
        val inIndex = index?.count ?: 0
        val header = header
        return if (header == null || header.length <= 0 || this is AudioTrack && header.sampleSize != 0) inIndex else header.length
    }

    /** The stock time of a chunk: right for video, a guess for sound. */
    fun chunkTimeUs(chunk: Int): Long = chunkCount().let { if (it == 0) 0 else durationUs * chunk / it }

    fun chunkAt(timeUs: Long): Int =
        if (durationUs <= 0) 0 else (timeUs.coerceAtLeast(0) * chunkCount() / durationUs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /** The true time of a chunk. */
    protected open fun trueTimeUs(chunk: Int): Long = chunkTimeUs(chunk)

    /** The time of the first chunk read from [position] on. */
    fun startTimeUs(position: Long): Long = index?.let { trueTimeUs(it.firstFrom(position)) } ?: 0

    /**
     * Reading goes on from [position]. The stock reader takes the first chunk there for the last key chunk up
     * to [position], which for sound is the chunk before it.
     */
    fun startAt(position: Long) {
        val index = index?.takeIf { it.keys.isNotEmpty() } ?: return
        val first = index.firstFrom(position)
        val taken = index.keyUpTo(if (first < index.count && index.position(first) == position) first else first - 1)
        val empty = index.emptyFrom(first)
        startChunk = first + empty
        shiftUs = trueTimeUs(startChunk) - chunkTimeUs(index.keys[taken] + empty)
    }

    final override fun durationUs(durationUs: Long) {
        this.durationUs = durationUs
        out.durationUs(durationUs)
    }

    final override fun format(format: Format) {
        repairing = takes(format)
        if (!repairing) out.format(format)
    }

    final override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        if (!repairing) return out.sampleData(input, length, allowEndOfInput, sampleDataPart)
        reserve(length)
        val read = input.read(data, this.length, length)
        if (read == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw EOFException()
        }
        this.length += read
        return read
    }

    final override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (!repairing) return out.sampleData(data, length, sampleDataPart)
        reserve(length)
        data.readBytes(this.data, this.length, length)
        this.length += length
    }

    final override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        if (!repairing) return out.sampleMetadata(timeUs + shiftUs, flags, size, offset, cryptoData)
        val whole = length
        length = 0
        onChunk(timeUs + shiftUs, flags, data, whole)
    }

    private fun reserve(more: Int) {
        if (length + more > data.size) data = data.copyOf(maxOf(length + more, data.size * 2))
    }
}

/** MPEG-4 part 2 video: display times for B-frames, the header for a resumed film, packed B-frames split. */
internal class VideoTrack(out: TrackOutput, id: Int) : RepairedTrack(out, id) {

    override val chunkKinds = listOf("dc", "db")

    private class Frame(val timeUs: Long, val flags: Int, val size: Int, val end: Long)

    private var heldFormat: Format? = null
    private var written = 0L

    /** A reference frame and the B-frames stored after it, which are shown before it. */
    private val group = mutableListOf<Frame>()
    private var groupHasReference = false

    private class Packed(val data: ByteArray, val flags: Int)

    /** The second picture of a packed chunk, waiting for the placeholder chunk it belongs to. */
    private var packed: Packed? = null

    override fun takes(format: Format): Boolean {
        val mine = format.sampleMimeType == MimeTypes.VIDEO_MP4V
        if (mine) heldFormat = format
        return mine
    }

    override fun onChunk(timeUs: Long, flags: Int, data: ByteArray, size: Int) {
        val pictures = Mpeg4Video.pictures(data, size)
        heldFormat?.let { format ->
            heldFormat = null
            val header = Mpeg4Video.header(data, pictures.firstOrNull()?.start ?: size)
            out.format(if (header == null) format else format.buildUpon().setInitializationData(listOf(header)).build())
        }
        // Xvid and DivX "packed bitstream": a P-frame and the B-frame shown before it share one chunk, and a
        // placeholder of a few bytes follows in the B-frame's place. Hardware decoders expect one picture
        // per buffer, so the B-frame moves into the placeholder (as FFmpeg's mpeg4_unpack_bframes does).
        val waiting = packed
        when {
            pictures.size >= 2 -> {
                val second = pictures[1].start
                packed = Packed(data.copyOfRange(second, size), flags = 0)
                write(timeUs, flags, data, second, pictures[0].type)
            }
            waiting != null -> {
                packed = if (size <= PLACEHOLDER_MAX_BYTES) null else Packed(data.copyOf(size), flags)
                val type = Mpeg4Video.pictures(waiting.data, waiting.data.size).firstOrNull()?.type
                write(timeUs, waiting.flags, waiting.data, waiting.data.size, type)
            }
            else -> write(timeUs, flags, data, size, pictures.firstOrNull()?.type)
        }
    }

    private fun write(timeUs: Long, flags: Int, data: ByteArray, size: Int, type: Int?) {
        val isB = type == Mpeg4Video.TYPE_B
        if (!isB || group.size >= MAX_GROUP) finish()
        out.sampleData(ParsableByteArray(data, size), size)
        written += size
        if (group.isEmpty()) groupHasReference = !isB
        group += Frame(timeUs, flags, size, written)
    }

    /**
     * Sends the group. The chunks' own times are the display slots, in order; the B-frames take the first
     * ones and the reference frame, shown after them, takes the last.
     */
    override fun finish() {
        val last = group.lastIndex
        group.forEachIndexed { i, frame ->
            val slot = when {
                !groupHasReference -> i
                i == 0 -> last
                else -> i - 1
            }
            out.sampleMetadata(group[slot].timeUs, frame.flags, frame.size, (written - frame.end).toInt(), null)
        }
        group.clear()
    }

    override fun reset() {
        super.reset()
        group.clear()
        packed = null
    }

    private companion object {
        /** FFmpeg's limit for a "not coded" placeholder picture. */
        const val PLACEHOLDER_MAX_BYTES = 19

        /** No encoder stores this many B-frames in a row; a damaged file must not hold samples back. */
        const val MAX_GROUP = 16
    }
}

/** The little of MPEG-4 part 2 syntax the repair needs: where pictures start and of which type they are. */
internal object Mpeg4Video {

    const val TYPE_B = 2

    private const val PICTURE = 0xB6
    private const val GROUP_OF_PICTURES = 0xB3
    private val VIDEO_OBJECT_LAYER = 0x20..0x2F

    class Picture(val start: Int, val type: Int)

    /** The pictures in a chunk, in order; [Picture.type] is 0 = I, 1 = P, 2 = B, 3 = S. */
    fun pictures(data: ByteArray, size: Int): List<Picture> {
        val found = ArrayList<Picture>(1)
        eachStartCode(data, size) { at, code ->
            if (code == PICTURE && at + 4 < size) found += Picture(at, (data[at + 4].toInt() and 0xFF) shr 6)
            true
        }
        return found
    }

    /** The sequence header in front of the first picture, or null when the chunk carries none. */
    fun header(data: ByteArray, firstPicture: Int): ByteArray? {
        var end = firstPicture
        var hasLayer = false
        eachStartCode(data, firstPicture) { at, code ->
            if (code == GROUP_OF_PICTURES) end = at
            if (code in VIDEO_OBJECT_LAYER) hasLayer = true
            code != GROUP_OF_PICTURES
        }
        return if (hasLayer) data.copyOf(end) else null
    }

    private inline fun eachStartCode(data: ByteArray, size: Int, onCode: (at: Int, code: Int) -> Boolean) {
        var i = 0
        while (i + 3 < size) {
            if (data[i + 2].toInt() and 0xFF > 1) { i += 3; continue }
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                if (!onCode(i, data[i + 3].toInt() and 0xFF)) return
                i += 4
            } else {
                i++
            }
        }
    }
}

/** AC-3 and MPEG audio: whole frames, with the time counted from the frames themselves. */
internal class AudioTrack(out: TrackOutput, id: Int) : RepairedTrack(out, id) {

    override val chunkKinds = listOf("wb")

    private var heldFormat: Format? = null
    private var reader: ElementaryStreamReader? = null
    private var isAc3 = false

    /** The first chunk after a start or a jump sets the clock; from there the frames keep it. */
    private var needsTime = true
    private var searched = 0

    /**
     * The stock time takes all chunks for equally long. They need not be: the first one often holds half a
     * second of sound in advance, and some files cut the sound unevenly all the way. The index tells how many
     * bytes come before a chunk, and at a constant bit rate bytes are time. Sound without one (MPEG audio
     * with a sample size of 0) has one frame in each chunk, and there the stock time is right.
     */
    override fun trueTimeUs(chunk: Int): Long = if (bytesAreTime()) bytesUs(index!!.bytesBefore(chunk)) else chunkTimeUs(chunk)

    private fun bytesAreTime() = (isAc3 || header.let { it != null && it.sampleSize != 0 }) && (index?.bytes ?: 0) > 0

    /** After a jump: the exact time of the frame at [start], from its own bit rate and the bytes before it. */
    private fun ac3TimeUs(data: ByteArray, start: Int): Long? {
        val index = index
        if (!isAc3 || index == null || startChunk < 0) return null
        val bitrate = Ac3Util.parseAc3SyncframeInfo(ParsableBitArray(data).apply { setPosition(start * 8) }).bitrate
        return if (bitrate > 0) (index.bytesBefore(startChunk) + start) * 8_000_000 / bitrate else null
    }

    private fun bytesUs(bytes: Long): Long = (bytes.toDouble() / index!!.bytes * durationUs).toLong()

    override fun takes(format: Format): Boolean {
        isAc3 = format.sampleMimeType == MimeTypes.AUDIO_AC3
        val found = when {
            isAc3 -> Ac3Reader(MimeTypes.VIDEO_AVI)
            format.sampleMimeType == MimeTypes.AUDIO_MPEG -> MpegAudioReader(MimeTypes.VIDEO_AVI)
            else -> return false
        }
        heldFormat = format
        found.createTracks(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = Frames(format)
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) = Unit
            },
            TsPayloadReader.TrackIdGenerator(0, 1),
        )
        reader = found
        return true
    }

    /** The reader finds the true format in the first frame; the track keeps its identity in the file. */
    private inner class Frames(private val original: Format) : ForwardingTrackOutput(out) {
        override fun format(format: Format) {
            heldFormat = null
            super.format(
                format.buildUpon().setId(original.id).setLabel(original.label).setLanguage(original.language)
                    .setContainerMimeType(original.containerMimeType).build(),
            )
        }
    }

    override fun onChunk(timeUs: Long, flags: Int, data: ByteArray, size: Int) {
        val reader = reader
        if (reader == null) {
            out.sampleData(ParsableByteArray(data, size), size)
            out.sampleMetadata(timeUs, flags, size, 0, null)
            return
        }
        // A jump may land inside a frame. The MPEG audio reader checks the header it finds; the AC-3 one
        // takes any sync word, so it is given a real frame to start on.
        val start = if (needsTime && isAc3) Ac3Start.find(data, size) else 0
        if (start >= 0) {
            if (needsTime) {
                reader.packetStarted(ac3TimeUs(data, start) ?: timeUs, TsPayloadReader.FLAG_DATA_ALIGNMENT_INDICATOR)
                needsTime = false
            }
            reader.consume(ParsableByteArray(data, size).apply { position = start })
        }
        // Not the codec the file names: nothing has been sent yet, so hand it on as it came, rather than keep
        // the player waiting for a format.
        heldFormat?.let { format ->
            searched += size
            if (searched > GIVE_UP_AFTER_BYTES) {
                this.reader = null
                heldFormat = null
                out.format(format)
            }
        }
    }

    override fun finish() = Unit

    override fun reset() {
        super.reset()
        reader?.seek()
        needsTime = true
    }

    private companion object {
        const val GIVE_UP_AFTER_BYTES = 256 * 1024
    }
}

/** Finds where an AC-3 frame really starts: a sync word, a valid size, and the next sync word in its place. */
internal object Ac3Start {

    private const val HEADER_BYTES = 6

    /** The offset of the first frame in a chunk, or -1. */
    fun find(data: ByteArray, size: Int): Int {
        for (at in 0..size - HEADER_BYTES) {
            if (!isSync(data, at)) continue
            val frame = Ac3Util.parseAc3SyncframeSize(data.copyOfRange(at, at + HEADER_BYTES))
            if (frame <= HEADER_BYTES) continue
            if (at + frame + 1 >= size || isSync(data, at + frame)) return at
        }
        return -1
    }

    private fun isSync(data: ByteArray, at: Int) = data[at] == 0x0B.toByte() && data[at + 1] == 0x77.toByte()
}
