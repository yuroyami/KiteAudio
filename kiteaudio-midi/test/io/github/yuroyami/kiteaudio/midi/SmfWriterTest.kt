package io.github.yuroyami.kiteaudio.midi

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SmfWriterTest {

    @Test
    fun reproducesTheMinimalFileByteForByte() {
        assertContentEquals(MINIMAL_SMF, KiteMidi.write(KiteMidi.read(MINIMAL_SMF)))
    }

    @Test
    fun appendsEndOfTrackWhenTheTrackLacksIt() {
        val file = SmfFile(
            format = 0,
            division = Division.Ppq(96),
            tracks = listOf(SmfTrack(listOf(SmfEvent(0, NoteOn(0, 60, 100))))),
        )
        val reread = KiteMidi.read(KiteMidi.write(file))
        assertEquals(EndOfTrack, reread.tracks[0].events.last().event)
        assertEquals(2, reread.tracks[0].events.size)
    }

    @Test
    fun writeThenReadIsAnIdentityOnAThreeTrackFile() {
        val file = SmfFile(
            format = 1,
            division = Division.Ppq(480),
            tracks = listOf(
                SmfTrack(listOf(
                    SmfEvent(0, TextEvent(TextKind.TRACK_NAME, "Conductor")),
                    SmfEvent(0, SetTempo(400_000)),
                    SmfEvent(1920, SetTempo(500_000)),
                    SmfEvent(0, EndOfTrack),
                )),
                SmfTrack(listOf(
                    SmfEvent(0, ProgramChange(0, 0)),
                    SmfEvent(0, NoteOn(0, 60, 100)),
                    SmfEvent(480, NoteOn(0, 60, 0)),
                    SmfEvent(0, ControlChange(0, 64, 127)),
                    SmfEvent(240, PitchBend(0, -2048)),
                    SmfEvent(0, EndOfTrack),
                )),
                SmfTrack(listOf(
                    SmfEvent(0, SysExChunk(SysExKind.F0, bytesOf(0x7E, 0x7F, 0x06, 0x01, 0xF7))),
                    SmfEvent(10, UnknownMeta(0x7A, bytesOf(0xDE, 0xAD))),
                    SmfEvent(0, EndOfTrack),
                )),
            ),
        )
        assertEquals(file, KiteMidi.read(KiteMidi.write(file)))
    }

    @Test
    fun writesSmpteDivisionBackAsItWasRead() {
        val smpte = MINIMAL_SMF.copyOf()
        smpte[12] = 0xE7.toByte()
        smpte[13] = 0x28.toByte()
        assertContentEquals(smpte, KiteMidi.write(KiteMidi.read(smpte)))
    }

    @Test
    fun rejectsADeltaTooLargeForTheFormat() {
        val file = SmfFile(0, Division.Ppq(96), listOf(SmfTrack(listOf(SmfEvent(0x10000000, EndOfTrack)))))
        assertFailsWith<IllegalArgumentException> { KiteMidi.write(file) }
    }

    @Test
    fun aSystemMessageStoredBareInATrackWritesBack() {
        val messages = listOf(
            bytesOf(0xF1, 0x25), bytesOf(0xF2, 0x10, 0x20), bytesOf(0xF3, 0x07), bytesOf(0xF6),
            bytesOf(0xF8), bytesOf(0xFA), bytesOf(0xFB), bytesOf(0xFC), bytesOf(0xFE),
        )
        for (message in messages) {
            val name = "0x${(message[0].toInt() and 0xFF).toString(16)}"
            val track = bytesOf(0x05) + message + bytesOf(0x00, 0xFF, 0x2F, 0x00)
            val header = MINIMAL_SMF.copyOf(14) + bytesOf(0x4D, 0x54, 0x72, 0x6B, 0, 0, 0, track.size)
            val read = KiteMidi.read(header + track)
            assertEquals(SmfEvent(5, SysExChunk(SysExKind.F7, message)), read.tracks[0].events[0], name)
            assertEquals(read, KiteMidi.read(KiteMidi.write(read)), name)
        }
    }

    @Test
    fun aRealTimeByteInATrackKeepsTheRunningStatus() {
        val track = bytesOf(0, 0x90, 60, 100, 0, 0xF8, 0, 62, 80, 0, 0xFF, 0x2F, 0)
        val read = KiteMidi.read(MINIMAL_SMF.copyOf(14) + bytesOf(0x4D, 0x54, 0x72, 0x6B, 0, 0, 0, track.size) + track)
        assertEquals(NoteOn(0, 62, 80), read.tracks[0].events[2].event)
        assertEquals(read, KiteMidi.read(KiteMidi.write(read)))
    }

    @Test
    fun everyEventIsWrittenAsItsOwnBytes() {
        val messages: List<MidiMessage> = listOf(
            NoteOff(1, 60, 64), NoteOn(2, 61, 100), PolyPressure(3, 62, 5), ControlChange(4, 7, 127),
            ProgramChange(5, 12), ChannelPressure(6, 90), PitchBend(7, -8192), PitchBend(8, 0), PitchBend(9, 8191),
        )
        val metas = listOf(SetTempo(400_000), KeySignature(-3, true), TextEvent(TextKind.LYRIC, "x".repeat(300)))
        val file = SmfFile(1, Division.Ppq(96), List(2) {
            SmfTrack((messages + metas).map { SmfEvent(200, it) })
        })
        val body = (messages.map { it.toBytes() } + metas.map { it.toBytes() })
            .fold(ByteArray(0)) { all, bytes -> all + bytesOf(0x81, 0x48) + bytes } + bytesOf(0, 0xFF, 0x2F, 0)
        val track = bytesOf(0x4D, 0x54, 0x72, 0x6B, 0, 0, body.size shr 8, body.size) + body
        assertContentEquals(
            bytesOf(0x4D, 0x54, 0x68, 0x64, 0, 0, 0, 6, 0, 1, 0, 2, 0, 96) + track + track,
            KiteMidi.write(file),
        )
    }
}
