package io.github.yuroyami.kiteaudio.midi.devices

import io.github.yuroyami.kiteaudio.midi.MidiMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow

/**
 * An open input.
 *
 * No callback starts after [close] returns. A callback that already runs may finish, and [close]
 * waits for it when it runs on another thread. So do not call [close] while you hold a lock that
 * the callback needs. A callback may close its own input.
 */
public interface MidiInput {
    public val port: MidiPort

    /** Stops the callback. Closing twice is safe. */
    public fun close()
}

/**
 * An open output.
 *
 * [send] and [sendRaw] on a closed output throw [MidiPortException], also for an empty array.
 * On the `javax.sound.midi` backend for the JVM, they also throw when the device behind the
 * output was lost.
 */
public interface MidiOutput {
    public val port: MidiPort

    /**
     * Sends one message, as soon as the platform can.
     *
     * @throws MidiPortException when this output is closed or the platform rejects the send.
     */
    @Throws(MidiPortException::class)
    public fun send(message: MidiMessage)

    /**
     * Sends bytes already encoded. Useful for a message this library does not model.
     *
     * @throws MidiPortException when this output is closed or the platform rejects the send.
     */
    @Throws(MidiPortException::class)
    public fun sendRaw(bytes: ByteArray)

    /** Closes the output. Closing twice is safe. */
    public fun close()
}

/**
 * The MIDI ports on this machine.
 *
 * [ports] is a live list. On Android and Apple the platform reports changes, so it updates when
 * a cable is plugged in. The JVM has no such callback, so that implementation polls, and
 * [refresh] asks it to look now.
 *
 * Every implementation is safe to call from any thread. Callbacks arrive on whatever thread the
 * platform delivers them on, which is usually not the main one, so a caller that touches the
 * user interface must hop threads itself.
 */
public interface MidiDevices {

    /** Every port currently attached. */
    public val ports: StateFlow<List<MidiPort>>

    /** Looks for changes now rather than waiting for the next poll. */
    public fun refresh()

    /**
     * Opens [port] for reading and calls [onMessage] for each message that arrives.
     *
     * An exception from [onMessage] does not reach the platform. It is logged and costs that one
     * message, and the next message arrives as usual.
     *
     * @throws MidiPortException when the port cannot be opened.
     */
    @Throws(MidiPortException::class, CancellationException::class)
    public suspend fun openInput(port: MidiPort, onMessage: (TimedMidiMessage) -> Unit): MidiInput

    /**
     * Opens [port] for writing.
     *
     * @throws MidiPortException when the port cannot be opened.
     */
    @Throws(MidiPortException::class, CancellationException::class)
    public suspend fun openOutput(port: MidiPort): MidiOutput

    /** Closes everything this opened and stops watching for changes. */
    public fun close()
}

/** A port could not be opened, or was lost while open. */
public class MidiPortException(message: String, cause: Throwable? = null) : Exception(message, cause)
