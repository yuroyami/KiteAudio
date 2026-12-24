package io.github.yuroyami.kiteaudio.midi.devices

import android.bluetooth.BluetoothDevice
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** The MIDI service of a phone, driven by a test. Its device list is the [attached] links. */
internal class FakeAndroidMidi : AndroidMidi {
    @Volatile var attached: List<FakeLink> = emptyList()

    /** Opens that got no answer yet, when [holdsAnswers] is set. */
    val held = CopyOnWriteArrayList<OpenAnswer>()
    @Volatile var holdsAnswers = false
    @Volatile var onChange: (() -> Unit)? = null
    @Volatile var stopped = false
    val logged = CopyOnWriteArrayList<Throwable>()

    /** Runs in [ports] after the list was read. */
    @Volatile var afterReading: () -> Unit = {}

    fun answerWith(link: FakeLink): (OpenAnswer) -> Unit = { answer ->
        if (holdsAnswers) held += answer else answer(link)
    }

    fun device(id: Int): FakeLink = FakeLink(id, this)

    override fun watch(onChange: () -> Unit) { this.onChange = onChange }
    override fun post(action: () -> Unit) { if (!stopped) action() }
    override fun ports(): List<PortRef> = attached.flatMap { it.ports }.also { afterReading() }
    override fun openBluetooth(device: BluetoothDevice, answer: OpenAnswer) = answerWith(device(99))(answer)
    override fun logCallbackFailure(error: Throwable) { logged += error }
    override fun stop() {
        stopped = true
        onChange = null
    }
}

/** A device with one port to read and one to write. */
internal class FakeLink(val id: Int, midi: FakeAndroidMidi) : AndroidMidiLink {
    @Volatile var closed = false
    @Volatile var receiver: BytesReceiver? = null

    /** Each write that reaches the cable. A long send makes several, as on a phone. */
    val writes = CopyOnWriteArrayList<ByteArray>()

    override val ports = listOf(MidiDirection.INPUT, MidiDirection.OUTPUT).map { direction ->
        val port = MidiPort("$id/$direction", "Keys $id", null, direction, MidiTransport.USB)
        PortRef(port, 0, id, midi.answerWith(this))
    }

    fun port(direction: MidiDirection): MidiPort = ports.single { it.port.direction == direction }.port

    override fun openForReading(portNumber: Int, receiver: BytesReceiver): AutoCloseable? {
        this.receiver = receiver
        return AutoCloseable { }
    }

    override fun openForWriting(portNumber: Int): AndroidMidiWriter? = object : AndroidMidiWriter {
        override fun send(bytes: ByteArray) {
            if (closed) throw IOException("closed")
            for (start in bytes.indices step MAX_WRITE) {
                writes += bytes.copyOfRange(start, minOf(start + MAX_WRITE, bytes.size))
                Thread.yield()
            }
        }
        override fun close() = Unit
    }

    override fun close() { closed = true }

    private companion object {
        /** The longest write of a phone, from the Android Open Source Project. */
        const val MAX_WRITE = 1015
    }
}
