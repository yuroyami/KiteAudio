package io.github.yuroyami.kiteaudio.midi.internal

import io.github.yuroyami.kiteaudio.midi.ChannelPressure
import io.github.yuroyami.kiteaudio.midi.ControlChange
import io.github.yuroyami.kiteaudio.midi.Division
import io.github.yuroyami.kiteaudio.midi.EndOfTrack
import io.github.yuroyami.kiteaudio.midi.MetaEvent
import io.github.yuroyami.kiteaudio.midi.MidiMessage
import io.github.yuroyami.kiteaudio.midi.NoteOff
import io.github.yuroyami.kiteaudio.midi.NoteOn
import io.github.yuroyami.kiteaudio.midi.PitchBend
import io.github.yuroyami.kiteaudio.midi.PolyPressure
import io.github.yuroyami.kiteaudio.midi.ProgramChange
import io.github.yuroyami.kiteaudio.midi.SmfFile
import io.github.yuroyami.kiteaudio.midi.SmfTrack
import io.github.yuroyami.kiteaudio.midi.SysExChunk
import io.github.yuroyami.kiteaudio.midi.SysExKind

/**
 * Writes a file back out.
 *
 * Status bytes are always written in full. Running status would make the file smaller and is
 * perfectly legal, but leaving it out keeps the writer simple and the output easy to read in a
 * hex dump. Reading the result gives back the same events either way.
 */
internal fun writeSmf(file: SmfFile): ByteArray {
    // Four bytes hold most events: a short delta and a channel message.
    val out = ByteSink(HEADER_BYTES + file.tracks.sumOf { TRACK_BYTES + it.events.size.toLong() * 4 }.coerceAtMost(MAX_VAR_LEN.toLong()).toInt())
    out.writeAscii("MThd")
    out.writeUIntBe(6)
    out.writeUShortBe(file.format)
    out.writeUShortBe(file.tracks.size)
    out.writeUShortBe(
        when (val d = file.division) {
            is Division.Ppq -> d.ticksPerQuarter
            is Division.Smpte -> (((256 - d.framesPerSecond) and 0xFF) shl 8) or d.ticksPerFrame
        },
    )
    for (track in file.tracks) {
        out.writeAscii("MTrk")
        val lengthAt = out.size
        out.writeUIntBe(0)
        out.writeTrack(track)
        out.setUIntBe(lengthAt, out.size - lengthAt - 4)
    }
    return out.toByteArray()
}

/** The size of the file header, and of a track with only its end. */
private const val HEADER_BYTES = 14
private const val TRACK_BYTES = 12

private fun ByteSink.writeTrack(track: SmfTrack) {
    for ((index, event) in track.events.withIndex()) {
        require(event.event !== EndOfTrack || index == track.events.lastIndex) {
            "EndOfTrack must be the final event of a track"
        }
        writeVarLen(event.delta)
        when (val e = event.event) {
            is MetaEvent -> writeMeta(e)
            is SysExChunk -> {
                writeByte(if (e.kind == SysExKind.F0) 0xF0 else 0xF7)
                writeVarLen(e.data.size)
                writeBytes(e.data)
            }
            is MidiMessage.ChannelMessage -> writeChannelMessage(e)
            is MidiMessage -> throw IllegalArgumentException(
                "SMF system messages require explicit SysExChunk F0/F7 framing; wire ${e::class.simpleName} is not an SMF event",
            )
        }
    }
    // Every track ends with end of track. Add it when the caller did not.
    if (track.events.lastOrNull()?.event !== EndOfTrack) {
        writeVarLen(0)
        writeMeta(EndOfTrack)
    }
}

/** Writes 0xFF, the type, the payload length and the payload. */
internal fun ByteSink.writeMeta(event: MetaEvent) {
    val payload = event.payload()
    writeByte(0xFF)
    writeByte(event.type)
    writeVarLen(payload.size)
    writeBytes(payload)
}

/** Writes the same bytes as [MidiMessage.toBytes], without an array for each message. */
private fun ByteSink.writeChannelMessage(message: MidiMessage.ChannelMessage) {
    writeByte(message.status)
    when (message) {
        is NoteOff -> { writeByte(message.key); writeByte(message.velocity) }
        is NoteOn -> { writeByte(message.key); writeByte(message.velocity) }
        is PolyPressure -> { writeByte(message.key); writeByte(message.pressure) }
        is ControlChange -> { writeByte(message.controller); writeByte(message.value) }
        is ProgramChange -> writeByte(message.program)
        is ChannelPressure -> writeByte(message.pressure)
        is PitchBend -> { val raw = message.value + 8192; writeByte(raw and 0x7F); writeByte(raw shr 7) }
    }
}

/** Kept so the writer's own delta check reports the same message the encoder would. */
internal fun checkDeltas(file: SmfFile) {
    for (track in file.tracks) {
        for (event in track.events) {
            require(event.delta <= MAX_VAR_LEN) {
                "a delta tops out at $MAX_VAR_LEN ticks, got ${event.delta}"
            }
        }
    }
}
