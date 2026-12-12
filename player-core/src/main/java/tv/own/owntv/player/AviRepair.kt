package tv.own.owntv.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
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
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.avi.AviExtractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.Ac3Reader
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.MpegAudioReader
import androidx.media3.extractor.ts.TsPayloadReader
import java.io.EOFException
import kotlin.math.roundToInt

/**
 * AVI files as ExoPlayer needs them. The container stores no timestamps, and Media3's [AviExtractor]
 * gives every chunk the time of its position in the file, which is wrong in three ways:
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

/** An [AviExtractor] whose tracks pass through [VideoTrack] and [AudioTrack]. */
internal class AviRepairExtractor(avi: Extractor) : ForwardingExtractor(avi) {

    private val tracks = mutableListOf<RepairedTrack>()

    /** Whether the file's index may still go by; there is one, read before the first sample. */
    private var awaitingIndex = true

    override fun init(output: ExtractorOutput) {
        tracks.clear()
        awaitingIndex = true
        super.init(object : ForwardingExtractorOutput(output) {
            override fun track(id: Int, type: Int): TrackOutput {
                val out = super.track(id, type)
                val repaired = when (type) {
                    C.TRACK_TYPE_VIDEO -> VideoTrack(out)
                    C.TRACK_TYPE_AUDIO -> AudioTrack(out, id)
                    else -> return out
                }
                tracks += repaired
                return repaired
            }
        })
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val result = super.read(if (awaitingIndex) IndexWatcher(input) else input, seekPosition)
        if (result == Extractor.RESULT_END_OF_INPUT) tracks.forEach(RepairedTrack::finish)
        return result
    }

    override fun seek(position: Long, timeUs: Long) {
        super.seek(position, timeUs)
        tracks.forEach(RepairedTrack::reset)
    }

    private var indexSize = 0

    /** Sees the index (`idx1`) as the stock reader reads it: an 8-byte header, then the whole body at once. */
    private inner class IndexWatcher(input: ExtractorInput) : ForwardingExtractorInput(input) {
        override fun readFully(target: ByteArray, offset: Int, length: Int) {
            super.readFully(target, offset, length)
            if (length == AviIndex.HEADER_BYTES) {
                indexSize = AviIndex.bodySize(target, offset)
            } else if (indexSize > 0 && length == indexSize) {
                awaitingIndex = false
                tracks.forEach { if (it is AudioTrack) it.onIndex(AviIndex.bytesBefore(target, offset, length, it.id)) }
            }
        }
    }
}

/** The classic AVI index: one 16-byte entry (chunk id, flags, offset, size) per chunk, in file order. */
internal object AviIndex {

    const val HEADER_BYTES = 8
    private const val ENTRY_BYTES = 16
    private const val SIZE_AT = 12

    /** The size of the index whose header this is, or 0 for anything else. */
    fun bodySize(data: ByteArray, at: Int): Int =
        if (littleEndian(data, at) == AviExtractor.FOURCC_idx1) littleEndian(data, at + 4).coerceAtLeast(0) else 0

    /** For each audio chunk of stream [id], how many bytes of that stream come before it; the total is last. */
    fun bytesBefore(data: ByteArray, at: Int, size: Int, id: Int): LongArray {
        val name = byteArrayOf(('0' + id / 10).code.toByte(), ('0' + id % 10).code.toByte(), 'w'.code.toByte(), 'b'.code.toByte())
        val entries = (at..at + size - ENTRY_BYTES step ENTRY_BYTES).filter { e -> name.indices.all { data[e + it] == name[it] } }
        val before = LongArray(entries.size + 1)
        entries.forEachIndexed { i, e -> before[i + 1] = before[i] + littleEndian(data, e + SIZE_AT).coerceAtLeast(0) }
        return before
    }

    private fun littleEndian(data: ByteArray, at: Int): Int =
        (3 downTo 0).fold(0) { value, i -> (value shl 8) or (data[at + i].toInt() and 0xFF) }
}

/**
 * Collects a whole chunk before anything is done with it. A track whose codec needs no repair ([takes]
 * says no to its format) is passed straight through.
 */
internal abstract class RepairedTrack(protected val out: TrackOutput) : TrackOutput {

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

    protected var durationUs = 0L
        private set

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
        if (!repairing) return out.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        val whole = length
        length = 0
        onChunk(timeUs, flags, data, whole)
    }

    private fun reserve(more: Int) {
        if (length + more > data.size) data = data.copyOf(maxOf(length + more, data.size * 2))
    }
}

/** MPEG-4 part 2 video: display times for B-frames, the header for a resumed film, packed B-frames split. */
internal class VideoTrack(out: TrackOutput) : RepairedTrack(out) {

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
internal class AudioTrack(out: TrackOutput, val id: Int) : RepairedTrack(out) {

    private var heldFormat: Format? = null
    private var reader: ElementaryStreamReader? = null
    private var isAc3 = false

    /** The first chunk after a start or a jump sets the clock; from there the frames keep it. */
    private var needsTime = true
    private var searched = 0

    private var bytesBefore = LongArray(0)
    private var framesInChunk = 0

    /** Chunks hold a stretch of sound, not one frame each, so they need not be equally long. */
    private var chunksVary = false

    fun onIndex(bytesBefore: LongArray) {
        this.bytesBefore = bytesBefore
    }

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

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            framesInChunk++
            super.sampleMetadata(timeUs, flags, size, offset, cryptoData)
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
                reader.packetStarted(startTimeUs(timeUs), TsPayloadReader.FLAG_DATA_ALIGNMENT_INDICATOR)
                needsTime = false
            }
            framesInChunk = 0
            reader.consume(ParsableByteArray(data, size).apply { position = start })
            if (framesInChunk > 1) chunksVary = true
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

    /**
     * When a chunk starts. The stock time takes all chunks for equally long, but the first one often holds
     * half a second of sound in advance, which put the sound up to that much off the picture after a jump.
     * The index tells how many bytes come before the chunk, and at a constant bit rate bytes are time.
     */
    private fun startTimeUs(chunkTimeUs: Long): Long {
        val chunks = bytesBefore.size - 1
        if (!chunksVary || chunks < 1 || durationUs <= 0 || bytesBefore[chunks] == 0L) return chunkTimeUs
        val chunk = (chunkTimeUs.toDouble() * chunks / durationUs).roundToInt().coerceIn(0, chunks)
        return (bytesBefore[chunk].toDouble() / bytesBefore[chunks] * durationUs).toLong()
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
