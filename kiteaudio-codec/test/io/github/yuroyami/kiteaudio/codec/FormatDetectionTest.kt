package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** What probe, open and decode say about bytes they cannot play. */
class FormatDetectionTest {

    @Test
    fun everyNamedButUndecodedFormatIsRefusedByItsName() {
        val files = undecodable()
        assertEquals(AudioContainer.entries.filter { !it.isDecodable && it != AudioContainer.ADIF }.toSet(), files.map { it.first }.toSet())
        for ((container, bytes) in files) {
            assertEquals(container, AudioKodec.sniff(bytes))
            for (call in listOf<() -> Any>({ AudioKodec.probe(bytes) }, { AudioKodec.open(bytes) }, { AudioKodec.decode(bytes) })) {
                val error = assertFailsWith<UnsupportedFormatException> { call() }
                assertEquals(container, error.format)
                assertTrue(container.displayName in error.message.orEmpty(), error.message)
            }
        }
    }

    @Test
    fun aTransportStreamNeedsItsSyncByteInEveryVisiblePacket() {
        for (packet in listOf(188, 192)) {
            val bytes = transportStream(packet)
            val first = packet - 188
            assertEquals(AudioContainer.MPEG_TS, AudioKodec.sniff(bytes.copyOf(first + packet + 1)))
            assertNull(AudioKodec.sniff(bytes.copyOf(first + packet)))
            bytes[first + 2 * packet] = 0
            assertNull(AudioKodec.sniff(bytes))
        }
    }

    @Test
    fun bytesThatAreNoAudioAreUnsupportedAndNotCorrupt() {
        val random = Random(243)
        for (size in listOf(1_000, 5_000, 30_000, 100_000, 300_000)) repeat(20) {
            val bytes = random.nextBytes(size)
            bytes[0] = 1
            val error = assertFailsWith<UnsupportedFormatException>("$size bytes, try $it") { AudioKodec.probe(bytes) }
            assertNull(error.format)
        }
    }

    @Test
    fun aDamagedStreamThatStartsWithFreeFormatIsStillCorrupt() {
        val frames = MpegFreeFormatFixtures.frames()
        assertFailsWith<CorruptStreamException> { AudioKodec.probe(frames[0] + ByteArray(4_000) { 0x55 }) }
    }

    @Test
    fun recordsOfAFixedSizeAreNotAFreeFormatRecording() {
        // A sync-shaped word at the head of each record: tables of negative
        // offsets, repeated instructions, rows of pixels.
        for (record in listOf(24, 48, 64, 96, 256, 600)) for (word in listOf(-1 to 0x30, -1 to 0, -5 to 0x04, -3 to 0x04)) {
            for (fill in listOf(-1, 0, 0x11)) for (records in listOf(2, 3, 5, 9)) {
                val table = ByteArray(record * records) { at ->
                    when (at % record) { 0 -> -1; 1 -> word.first.toByte(); 2 -> word.second.toByte(); 3 -> 0x33; else -> fill.toByte() }
                }
                val bytes = byteArrayOf(1, 2, 3, 4, 5) + table + ByteArray(700) { 0x55 }
                assertFailsWith<UnsupportedFormatException>("$records records of $record, $word, $fill") { AudioKodec.probe(bytes) }
            }
        }
    }

    @Test
    fun aSyncWordRepeatedEveryFewBytesIsRefusedWithoutALongSearch() {
        // Raw pixels of one color, for one.
        val patterns = listOf(listOf(0xFF, 0xFB, 0x00, 0xFF), listOf(0xFF, 0xF3, 0x04, 0xFF), listOf(0xFF, 0xFB, 0x00),
            listOf(0xFF, 0xFD, 0x00, 0xFF), listOf(0xFF, 0xFF, 0x00, 0x00), listOf(0xFF, 0xFB, 0x00, 0x00), listOf(0xFF, 0xFD, 0x00, 0x11),
            listOf(0xFF, 0xFB, 0x94, 0x64), listOf(0xFF, 0xFD, 0x94, 0xFF))
        for (pattern in patterns) {
            val bytes = ByteArray(600 * 1024) { if (it < 4) 1 else pattern[it % pattern.size].toByte() }
            val name = pattern.joinToString(" ") { it.toString(16) }
            val spent = measureTime { assertFailsWith<UnsupportedFormatException>(name) { AudioKodec.probe(bytes) } }
            assertTrue(spent < 20.seconds, "$name took $spent")
        }
    }

    @Test
    fun aFreeFormatRecordingStillOpensBehindOtherBytes() {
        val format = AudioFormat(44_100, 2)
        val samples = FloatArray(44_100 * 2) { (0.3 * sin(2 * PI * (it / 2) * (300 + it % 2 * 200) / 44_100)).toFloat() }
        val ordinary = AudioKodec.encode(samples, format, EncodeTarget.mp3(192_000))
        val free = MpegFreeFormatFixtures.freed(ordinary)
        val expected = AudioKodec.decode(free)
        assertEquals(AudioKodec.decode(ordinary).frames, expected.frames)
        for (junk in listOf(3, 1_000, 70_000)) {
            val bytes = ByteArray(junk) { 0x55 } + free
            assertEquals(junk + AudioKodec.probe(free).dataOffset, AudioKodec.probe(bytes).dataOffset)
            assertContentEquals(expected.samples, AudioKodec.decode(bytes).samples)
        }
    }

    private fun undecodable(): List<Pair<AudioContainer, ByteArray>> = listOf(
        AudioContainer.DTS to byteArrayOf(0x7F, 0xFE.toByte(), 0x80.toByte(), 0x01),
        AudioContainer.ASF to byteArrayOf(0x30, 0x26, 0xB2.toByte(), 0x75, 0x8E.toByte(), 0x66, 0xCF.toByte(), 0x11,
            0xA6.toByte(), 0xD9.toByte(), 0x00, 0xAA.toByte(), 0x00, 0x62, 0xCE.toByte(), 0x6C),
        AudioContainer.MIDI to "MThd".encodeToByteArray(),
        AudioContainer.SHORTEN to "ajkg".encodeToByteArray(),
        AudioContainer.OPTIMFROG to "OFR ".encodeToByteArray(),
        AudioContainer.TAK to "tBaK".encodeToByteArray(),
    ).map { (container, magic) -> container to magic.copyOf(1_000) } + listOf(
        AudioContainer.MPEG_TS to transportStream(188), AudioContainer.MPEG_TS to transportStream(192),
    )

    /** Packets of a transport stream, with the time code of a Blu-ray disc in front of each when they are 192 bytes. */
    private fun transportStream(packet: Int): ByteArray = ByteArray(packet * 20) { at ->
        if (at % packet == packet - 188) 0x47 else 0x11
    }
}
