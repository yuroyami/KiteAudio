package io.github.yuroyami.kiteaudio.midi.devices

import io.github.yuroyami.kiteaudio.midi.MidiMessage
import io.github.yuroyami.kiteaudio.midi.NoteOn
import io.github.yuroyami.kiteaudio.midi.SysEx
import java.util.concurrent.CopyOnWriteArrayList
import javax.sound.midi.SysexMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

/** What an input makes of the messages that a javax device plays into it. */
class JvmMidiInputTest {

    private fun hear(onMessage: (MidiMessage) -> Unit, play: (FakeTransmitter) -> Unit) = runBlocking {
        val system = FakeMidiSystem()
        val fake = FakeMidiDevice("Keys")
        system.attached = listOf(fake)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val devices = JvmMidiDevices(scope, system::infos, system::deviceFor)
        try {
            val ports = withTimeout(5_000) { devices.ports.first { it.isNotEmpty() } }
            devices.openInput(ports.single { it.direction == MidiDirection.INPUT }) { onMessage(it.message) }
            play(fake.transmitters.single())
        } finally {
            devices.close()
            scope.cancel()
        }
    }

    @Test fun aCallbackThatThrowsDoesNotReachThePlatformAndTheNextNoteArrives() {
        val heard = CopyOnWriteArrayList<MidiMessage>()
        hear({ if (it == NoteOn(0, 60, 100)) error("expected test failure") else heard += it }) { transmitter ->
            transmitter.playNoteOn(60)
            transmitter.playNoteOn(62)
        }
        assertEquals(listOf<MidiMessage>(NoteOn(0, 62, 100)), heard.toList())
    }

    /** javax may split a long message. The later parts start with an F7 that is not data. */
    @Test fun aSysExInSeveralPartsArrivesAsOneMessage() {
        fun part(vararg bytes: Int) = SysexMessage(ByteArray(bytes.size) { bytes[it].toByte() }, bytes.size)
        val heard = CopyOnWriteArrayList<MidiMessage>()
        hear({ heard += it }) { transmitter ->
            transmitter.play(part(0xF0, 0x43, 0x10, 0x01))
            transmitter.play(part(0xF7, 0x02, 0x03, 0xF7))
            transmitter.playNoteOn(60)
            transmitter.play(part(0xF0, 1))
            transmitter.play(part(0xF7, 2, 3))
            transmitter.play(part(0xF7, 0xF7))
            transmitter.play(part(0xF0, 4, 0xF7))
        }
        val expected = listOf(
            SysEx(byteArrayOf(0x43, 0x10, 0x01, 0x02, 0x03)),
            NoteOn(0, 60, 100),
            SysEx(byteArrayOf(1, 2, 3)),
            SysEx(byteArrayOf(4)),
        )
        assertEquals(expected, heard.toList())
    }
}
