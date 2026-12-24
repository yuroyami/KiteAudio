package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.flac.FlacFrameReader
import io.github.yuroyami.kiteaudio.codec.internal.flac.FlacMetadata
import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Damage inside a FLAC frame is a corrupt stream, whatever the damaged bits happen to say and whatever holds the frame. */
class FlacDamageTest {

    private val tolerant = DecodeOptions(tolerant = true)

    /** The second frame after its six header bytes: the subframe header first, then what a fixed order 0 subframe holds. */
    private fun damagedSecondFrame(subframe: Int, residual: Int? = null): Map<String, ByteArray> {
        val frames = FlacContainerFixtures.frames().toMutableList()
        frames[1] = frames[1].copyOf().also {
            it[6] = subframe.toByte()
            if (residual != null) it[7] = residual.toByte()
        }
        return FlacContainerFixtures.files(frames)
    }

    private fun checkDamaged(what: String, files: Map<String, ByteArray>) {
        for ((container, bytes) in files) {
            assertStrictDamage("$what in $container", container, bytes)
            val decoded = AudioKodec.decode(bytes, tolerant)
            assertEquals(4_096, decoded.frames, "$what in $container")
            TestSignals.assertExact(FlacContainerFixtures.samples.copyOf(4_096), decoded.samples, "$what in $container")
            AudioKodec.open(bytes, tolerant).use { decoder ->
                assertEquals(4_096, decoder.nextFrame()?.frameCount)
                assertNull(decoder.nextFrame(), "$what in $container")
                decoder.seek(5_000)
                assertNull(decoder.nextFrame(), "a seek to $what in $container")
            }
        }
    }

    @Test
    fun theFixturesDecodeBeforeTheyAreDamaged() {
        for ((container, bytes) in FlacContainerFixtures.files(FlacContainerFixtures.frames())) {
            TestSignals.assertExact(FlacContainerFixtures.samples, AudioKodec.decode(bytes).samples, container)
        }
    }

    @Test
    fun aReservedSubframeTypeIsDamage() {
        for (type in (2..7) + (13..31)) checkReserved("subframe type $type", damagedSecondFrame(type shl 1))
    }

    @Test
    fun aReservedResidualCodingMethodIsDamage() {
        for (method in 2..3) checkReserved("coding method $method", damagedSecondFrame(8 shl 1, method shl 6))
    }

    private fun checkReserved(what: String, files: Map<String, ByteArray>) {
        checkDamaged(what, files)
        for ((container, bytes) in files) assertFailsWith<CorruptStreamException>("$what in $container") { AudioKodec.decode(bytes) }
    }

    @Test
    fun aPacketThatRunsOutOfBitsIsDamageAtItsPlaceInTheFile() {
        // Verbatim samples take more bytes than the frame has.
        val files = damagedSecondFrame(1 shl 1)
        checkDamaged("a verbatim subframe", files)
        val packet = FlacContainerFixtures.frames()[1].copyOf().also { it[6] = 2 }
        for ((container, bytes) in files) {
            if (container == "native") continue
            val failure = assertFailsWith<CorruptStreamException>(container) { AudioKodec.decode(bytes) }
            val at = (0..bytes.size - packet.size).first { from -> packet.indices.all { bytes[from + it] == packet[it] } }
            assertEquals(at.toLong(), failure.offset, container)
        }
    }

    @Test
    fun noFlippedBitLosesTheFramesBeforeIt() {
        val frames = FlacContainerFixtures.frames()
        var seed = 5
        repeat(600) {
            seed = seed * 1_103_515_245 + 12_345
            val at = (seed ushr 8) % frames[1].size
            val bit = (seed ushr 5) and 7
            val damaged = frames.toMutableList()
            damaged[1] = frames[1].copyOf().also { it[at] = (it[at].toInt() xor (1 shl bit)).toByte() }
            for ((container, bytes) in FlacContainerFixtures.files(damaged)) {
                // An Ogg packet without a frame's sync code is read as metadata, which plays nothing.
                if (container == "Ogg" && at < 2) continue
                val what = "bit $bit of byte $at in $container"
                assertEquals(4_096, AudioKodec.decode(bytes, tolerant).frames, what)
                assertStrictDamage(what, container, bytes)
            }
        }
    }

    /** A native file does not say how long a frame is, so damage in one can look like the end of the file. */
    private fun assertStrictDamage(what: String, container: String, bytes: ByteArray) {
        val failure = assertFailsWith<AudioKodecException>(what) { AudioKodec.decode(bytes) }
        assertTrue(failure is CorruptStreamException || container == "native" && failure is TruncatedStreamException, "$what: $failure")
    }
}

/** One recording of three FLAC frames, in every container that holds FLAC. */
internal object FlacContainerFixtures {
    val samples: FloatArray = TestSignals.quantise(TestSignals.sine(9_000, 1, amplitude = 0.4f), 16)
    private val native: ByteArray = AudioKodec.encode(samples, AudioFormat(44_100, 1), EncodeTarget.flac(16, 5))

    fun frames(file: ByteArray = native): List<ByteArray> {
        val options = DecodeOptions.DEFAULT
        val reader = SourceReader(file.asAudioSource(), options)
        val frames = FlacFrameReader(reader, FlacMetadata.parseStreamInfoBody(file, 8, options, 8), options)
        return buildList {
            var at = AudioKodec.probe(file).dataOffset
            while (true) {
                val length = (frames.decodeAt(at) ?: break).byteLength
                add(file.copyOfRange(at.toInt(), at.toInt() + length))
                at += length
            }
        }.also { assertTrue(it.size > 1) }
    }

    fun files(frames: List<ByteArray>): Map<String, ByteArray> = mapOf(
        "native" to frames.fold(streamInfo(last = true)) { file, frame -> file + frame },
        "Ogg" to ogg(frames),
        "MP4" to mp4(frames),
        "Matroska" to matroska(frames),
    )

    private const val BLOCK = 4_096

    /** The stream marker and the 34 bytes of stream information with their block header. */
    private fun streamInfo(last: Boolean): ByteArray = native.copyOf(42).also { it[4] = if (last) 0x80.toByte() else 0 }

    private fun ogg(frames: List<ByteArray>): ByteArray {
        val head = byteArrayOf(0x7F) + "FLAC".encodeToByteArray() + byteArrayOf(1, 0, 0, 1) + streamInfo(last = false)
        val comments = TagStressFixtures.commentBody(listOf("TITLE=Damage"))
        val builder = OggBuilder().page(41, 0, 0, 2, listOf(head))
            .page(41, 1, 0, 0, listOf(byteArrayOf(0x84.toByte(), 0, 0, comments.size.toByte()) + comments))
        frames.forEachIndexed { i, frame ->
            val end = minOf((i + 1) * BLOCK, samples.size)
            builder.page(41, i + 2, end.toLong(), if (i == frames.lastIndex) 4 else 0, listOf(frame))
        }
        return builder.build()
    }

    private fun mp4(frames: List<ByteArray>): ByteArray {
        fun u16(value: Int) = byteArrayOf((value ushr 8).toByte(), value.toByte())
        fun u32(value: Int) = u16(value ushr 16) + u16(value)
        fun box(type: String, vararg parts: ByteArray): ByteArray {
            val body = parts.fold(ByteArray(0)) { a, b -> a + b }
            return u32(8 + body.size) + type.encodeToByteArray() + body
        }
        fun full(type: String, vararg parts: ByteArray) = box(type, u32(0), *parts)

        val ftyp = box("ftyp", "isom".encodeToByteArray(), u32(0), "isom".encodeToByteArray())
        val entry = box("fLaC", ByteArray(6), u16(1), ByteArray(8), u16(1), u16(16), ByteArray(4), u32(44_100 shl 16),
            full("dfLa", streamInfo(last = true).copyOfRange(4, 42)))
        val stbl = box("stbl",
            full("stsd", u32(1), entry),
            full("stts", u32(2), u32(frames.size - 1), u32(BLOCK), u32(1), u32(samples.size - (frames.size - 1) * BLOCK)),
            full("stsc", u32(1), u32(1), u32(frames.size), u32(1)),
            full("stsz", u32(0), u32(frames.size), *frames.map { u32(it.size) }.toTypedArray()),
            full("stco", u32(1), u32(ftyp.size + 8)))
        val mdia = box("mdia",
            full("mdhd", u32(0), u32(0), u32(44_100), u32(samples.size), ByteArray(4)),
            full("hdlr", u32(0), "soun".encodeToByteArray(), ByteArray(13)),
            box("minf", full("smhd", u32(0)), stbl))
        val trak = box("trak", full("tkhd", u32(0), u32(0), u32(1), u32(0), u32(samples.size), ByteArray(60)), mdia)
        val moov = box("moov", full("mvhd", u32(0), u32(0), u32(44_100), u32(samples.size), ByteArray(80)), trak)
        return ftyp + box("mdat", *frames.toTypedArray()) + moov
    }

    private fun matroska(frames: List<ByteArray>): ByteArray {
        fun bytes(value: Long, count: Int) = ByteArray(count) { (value ushr (8 * (count - 1 - it))).toByte() }
        fun element(id: Long, vararg parts: ByteArray): ByteArray {
            val body = parts.fold(ByteArray(0)) { a, b -> a + b }
            val width = (1..4).first { id ushr (8 * it) == 0L }
            return bytes(id, width) + byteArrayOf(1) + bytes(body.size.toLong(), 7) + body
        }
        fun uint(id: Long, value: Long) = element(id, bytes(value, 8))

        val track = element(0xAE, uint(0xD7, 1), uint(0x73C5, 77), uint(0x83, 2), element(0x86, "A_FLAC".encodeToByteArray()),
            element(0x63A2, streamInfo(last = true)),
            element(0xE1, element(0xB5, bytes(44_100.0.toRawBits(), 8)), uint(0x9F, 1), uint(0x6264, 16)))
        val blocks = frames.mapIndexed { i, frame ->
            val time = i * BLOCK * 1_000 / 44_100
            element(0xA3, byteArrayOf(0x81.toByte(), (time shr 8).toByte(), time.toByte(), 0x80.toByte()), frame)
        }
        return element(0x1A45DFA3, element(0x4282, "matroska".encodeToByteArray())) + element(0x18538067,
            element(0x1549A966, uint(0x2AD7B1, 1_000_000)), element(0x1654AE6B, track),
            element(0x1F43B675, uint(0xE7, 0), *blocks.toTypedArray()))
    }
}
