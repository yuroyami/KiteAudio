package io.github.yuroyami.kiteaudio.midi.devices

import android.bluetooth.BluetoothDevice
import android.content.Context
import io.github.yuroyami.kiteaudio.midi.MidiMessage
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Builds the Android backend, which reads the MIDI ports through `android.media.midi`.
 *
 * A USB instrument needs no permission at all: plug it in and it appears in [MidiDevices.ports].
 * A phone without MIDI hardware support reports an empty list forever instead of failing.
 *
 * [scope] decides how long this lives. Cancelling it closes everything, exactly as
 * [MidiDevices.close] does. The first scan happens while this call runs, so [MidiDevices.ports]
 * is right straight away. Every later scan runs on a private thread, and incoming messages
 * arrive on the framework's own reader thread, so a caller that touches the user interface must
 * hop threads itself.
 *
 * Bluetooth Low Energy needs one extra step, described on [AndroidMidiDevices.openBluetoothMidiDevice].
 * To reach it, keep the concrete type:
 *
 * ```kotlin
 * val devices = androidMidiDevices(context, scope) as AndroidMidiDevices
 * ```
 *
 * @param context any context. Only the application context is kept, so this cannot leak an activity.
 * @param scope the life of this object, as described above.
 */
public fun androidMidiDevices(context: Context, scope: CoroutineScope): MidiDevices =
    AndroidMidiDevices(frameworkMidi(context.applicationContext), scope)

/**
 * A Bluetooth Low Energy MIDI device held open.
 *
 * The connection is what keeps the device visible. See
 * [AndroidMidiDevices.openBluetoothMidiDevice] for the rule.
 */
public interface BluetoothMidiConnection {

    /** The ports this device offers. They are also in [MidiDevices.ports]. */
    public val ports: List<MidiPort>

    /** Releases the device. Its ports leave [MidiDevices.ports] shortly after. */
    public fun close()
}

/**
 * The Android backend. Build it with [androidMidiDevices].
 *
 * Everything on [MidiDevices] works here. The extra piece is [openBluetoothMidiDevice], which
 * Android has no other way to reach.
 */
public class AndroidMidiDevices internal constructor(
    // Null on a phone that does not carry the android.software.midi feature. Every path below
    // treats that as "no ports, ever" rather than as a failure.
    private val midi: AndroidMidi?,
    scope: CoroutineScope,
) : MidiDevices {

    private val portState = MutableStateFlow<List<MidiPort>>(emptyList())
    private val refs = ConcurrentHashMap<String, PortRef>()

    // Guards the fields below, and the publishing of a scan.
    private val lock = Any()
    private val openHandles = mutableSetOf<AutoCloseable>()
    private val pendingOpens = mutableSetOf<CancellableContinuation<AndroidMidiLink>>()
    private val scans = ScanOrder()
    private var closed = false

    // Without this, the Job of a scope that lives on would keep a closed object in memory.
    private val scopeRegistration: DisposableHandle?

    init {
        if (midi != null) {
            midi.watch(::updatePorts)
            // One quick binder call, so the list is right before the caller ever reads it.
            updatePorts()
        }
        scopeRegistration = scope.coroutineContext[Job]?.invokeOnCompletion { close() }
    }

    /** Every port currently attached. Empty on a phone with no MIDI support. */
    override val ports: StateFlow<List<MidiPort>> = portState.asStateFlow()

    /**
     * Scans for ports now.
     *
     * Android reports plugging and unplugging on its own, so this is rarely needed. The scan
     * runs on a private thread and [ports] updates when it finishes.
     */
    override fun refresh() {
        midi?.post(::updatePorts)
    }

    /**
     * Opens [port] for reading and calls [onMessage] for every message that arrives.
     *
     * Each open input gets its own [MidiStreamParser], so a message split across two reads is
     * still delivered whole. [onMessage] runs on the framework's reader thread. An exception from
     * it is logged and costs that one message.
     *
     * @throws MidiPortException when the port is gone, busy, or not an input.
     */
    override suspend fun openInput(port: MidiPort, onMessage: (TimedMidiMessage) -> Unit): MidiInput {
        val service = midi ?: throw noMidi()
        val ref = resolve(port, MidiDirection.INPUT)
        val device = awaitOpen("MIDI device ${ref.deviceId}") { answer -> ref.open(answer) }
        val feed = AndroidMidiFeed(onMessage, service::logCallbackFailure)
        val connection = device.openPort(port, "reading") { openForReading(ref.portNumber, feed::onBytes) }
        val input = AndroidMidiInput(port, device, connection, feed, ::forget)
        remember(input)
        return input
    }

    /**
     * Opens [port] for writing.
     *
     * @throws MidiPortException when the port is gone, busy, or not an output.
     */
    override suspend fun openOutput(port: MidiPort): MidiOutput {
        val ref = resolve(port, MidiDirection.OUTPUT)
        val device = awaitOpen("MIDI device ${ref.deviceId}") { answer -> ref.open(answer) }
        val writer = device.openPort(port, "writing") { openForWriting(ref.portNumber) }
        val output = AndroidMidiOutput(port, device, writer, ::forget)
        remember(output)
        return output
    }

    /**
     * Opens a Bluetooth Low Energy MIDI device so its ports join [ports].
     *
     * A BLE MIDI device is missing from the MIDI service until an app opens it this way, and it
     * vanishes again the moment the connection is dropped, including when the garbage collector
     * drops it. The returned [BluetoothMidiConnection] is that connection: hold it for as long
     * as you want the ports, and close it when you are done. This object keeps the device
     * referenced until then, and [close] releases it too.
     *
     * Finding the [device] is the app's job. This library never scans, and scanning needs the
     * BLUETOOTH_SCAN and BLUETOOTH_CONNECT permissions on API 31 and above, which the app must
     * declare and request itself.
     *
     * @throws MidiPortException when the device cannot be opened, or when [close] runs before the
     *   phone has opened it.
     */
    public suspend fun openBluetoothMidiDevice(device: BluetoothDevice): BluetoothMidiConnection {
        val service = midi ?: throw noMidi()
        val opened = awaitOpen("the Bluetooth MIDI device") { answer -> service.openBluetooth(device, answer) }
        // Register the new ports before returning, so they can be opened without waiting for
        // the scan that the framework callback will trigger anyway.
        val fresh = opened.ports
        synchronized(lock) {
            if (!closed) {
                fresh.forEach { refs[it.port.id] = it }
                // This counts as a scan, so one that read the list before the device came cannot drop it.
                scans.mayPublish(scans.start())
            }
        }
        refresh()
        val connection = AndroidBluetoothConnection(opened, fresh.map { it.port }, ::forget)
        remember(connection)
        return connection
    }

    /**
     * Closes every port this opened, releases any Bluetooth device, and stops watching.
     *
     * An open that still waits for the phone throws [MidiPortException], and its device is closed
     * if it arrives later.
     */
    override fun close() {
        val handles: List<AutoCloseable>
        val waiting: List<CancellableContinuation<AndroidMidiLink>>
        synchronized(lock) {
            if (closed) return
            closed = true
            handles = openHandles.toList()
            waiting = pendingOpens.toList()
            openHandles.clear()
            pendingOpens.clear()
            refs.clear()
            portState.value = emptyList()
        }
        scopeRegistration?.dispose()
        midi?.stop()
        waiting.forEach { it.resumeWithException(closedError()) }
        handles.forEach { it.closeQuietly() }
    }

    private fun closedError() = MidiPortException("these MidiDevices are closed")

    private fun noMidi() = MidiPortException("this phone has no MIDI support")

    private fun remember(handle: AutoCloseable) {
        val alreadyClosed = synchronized(lock) {
            if (!closed) openHandles.add(handle)
            closed
        }
        if (alreadyClosed) {
            handle.closeQuietly()
            throw closedError()
        }
    }

    private fun forget(handle: AutoCloseable) {
        synchronized(lock) { openHandles.remove(handle) }
    }

    private fun updatePorts() {
        val service = midi ?: return
        // The scan in the constructor and one on the private thread can overlap.
        val scan = synchronized(lock) { scans.start() }
        val found = service.ports()
        val fresh = found.associateBy { it.port.id }
        // Add before pruning, so a port that survived the scan is never missing for an instant.
        synchronized(lock) {
            if (closed || !scans.mayPublish(scan)) return
            refs.putAll(fresh)
            refs.keys.retainAll(fresh.keys)
            portState.value = found.map { it.port }
        }
    }

    private fun resolve(port: MidiPort, wanted: MidiDirection): PortRef {
        if (midi == null) throw noMidi()
        if (synchronized(lock) { closed }) throw closedError()
        if (port.direction != wanted) {
            throw MidiPortException("${port.displayName} is not an ${wanted.name.lowercase()} port")
        }
        // Every port handed out came from a scan, and that scan filled this map, so a miss here
        // means the device has been unplugged since.
        return refs[port.id] ?: throw MidiPortException("${port.displayName} is no longer attached")
    }

    /**
     * Bridges the framework's callback style of opening onto a suspend function.
     *
     * The answer and [close] both take the continuation out of [pendingOpens], and only the one
     * that finds it there may resume it.
     */
    private suspend fun awaitOpen(label: String, start: (OpenAnswer) -> Unit): AndroidMidiLink =
        suspendCancellableCoroutine { continuation ->
            synchronized(lock) {
                if (closed) throw closedError()
                pendingOpens.add(continuation)
            }
            continuation.invokeOnCancellation { synchronized(lock) { pendingOpens.remove(continuation) } }
            try {
                start { device ->
                    val wanted = synchronized(lock) { pendingOpens.remove(continuation) }
                    when {
                        // The caller gave up or close() ran while the open was still in flight.
                        !wanted -> device?.closeQuietly()
                        // A null device is how the framework says the open failed.
                        device == null -> continuation.resumeWithException(
                            MidiPortException("Android could not open $label"),
                        )
                        else -> continuation.resume(device) { _, undelivered, _ -> undelivered.closeQuietly() }
                    }
                }
            } catch (error: Throwable) {
                // Whoever took the continuation out has resumed it already.
                if (synchronized(lock) { pendingOpens.remove(continuation) }) throw error
            }
        }
}

/** Opens one port of this device, and closes the device when that does not work. */
private inline fun <T : Any> AndroidMidiLink.openPort(port: MidiPort, use: String, open: AndroidMidiLink.() -> T?): T {
    val opened = try {
        open()
    } catch (error: Exception) {
        closeQuietly()
        throw MidiPortException("could not open ${port.displayName} for $use", error)
    }
    // Null means another client holds the port, or the port number is no longer valid.
    if (opened == null) {
        closeQuietly()
        throw MidiPortException("${port.displayName} is busy or gone")
    }
    return opened
}

/** Feeds what the framework delivers into a parser and passes on whole messages. */
private class AndroidMidiFeed(
    private val onMessage: (TimedMidiMessage) -> Unit,
    private val logFailure: (Throwable) -> Unit,
) {

    private val lock = Any()
    private var arrival: Long = 0L

    // Guarded by lock. The dispatcher can still call onBytes after disconnect returns.
    private var shut = false
    private val parser = MidiStreamParser { message ->
        if (!shut) deliver(TimedMidiMessage(message, arrival))
    }

    // An exception that leaves onBytes ends the framework's reader thread, and with it the app.
    private fun deliver(message: TimedMidiMessage) {
        try {
            onMessage(message)
        } catch (error: Throwable) {
            logFailure(error)
        }
    }

    fun onBytes(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
        synchronized(lock) {
            if (shut) return
            // The framework's timestamp is a System.nanoTime() reading, which is what
            // TimedMidiMessage wants. The parser calls back from inside feed, so setting the field
            // first is enough to give every message the right moment.
            arrival = if (timestamp == 0L) System.nanoTime() else timestamp
            parser.feed(msg, offset, count)
        }
    }

    /** Stops delivery. Waits for a callback that runs on another thread. */
    fun stopDelivery() {
        synchronized(lock) { shut = true }
    }
}

private class AndroidMidiInput(
    override val port: MidiPort,
    private val device: AndroidMidiLink,
    private val connection: AutoCloseable,
    private val feed: AndroidMidiFeed,
    private val onClosed: (AutoCloseable) -> Unit,
) : MidiInput, AutoCloseable {

    private val closed = AtomicBoolean(false)

    override fun close() {
        // Before the flag, so even a second close() returns only after delivery has stopped.
        feed.stopDelivery()
        if (!closed.compareAndSet(false, true)) return
        connection.closeQuietly()
        device.closeQuietly()
        onClosed(this)
    }
}

private class AndroidMidiOutput(
    override val port: MidiPort,
    private val device: AndroidMidiLink,
    private val writer: AndroidMidiWriter,
    private val onClosed: (AutoCloseable) -> Unit,
) : MidiOutput, AutoCloseable {

    private val closed = AtomicBoolean(false)
    private val sendLock = Any()

    override fun send(message: MidiMessage) {
        sendRaw(message.toBytes())
    }

    override fun sendRaw(bytes: ByteArray) {
        try {
            // The phone splits a long message into several writes. The lock keeps a send from
            // another thread out of the middle of it.
            synchronized(sendLock) {
                if (closed.get()) throw closedError()
                writer.send(bytes)
            }
        } catch (error: IOException) {
            // A close() on another thread shuts the port under this send.
            if (closed.get()) throw closedError(error)
            throw MidiPortException("lost ${port.displayName} while sending", error)
        }
    }

    private fun closedError(cause: Throwable? = null) =
        MidiPortException("the output to ${port.displayName} is closed", cause)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        writer.closeQuietly()
        device.closeQuietly()
        onClosed(this)
    }
}

private class AndroidBluetoothConnection(
    private val device: AndroidMidiLink,
    override val ports: List<MidiPort>,
    private val onClosed: (AutoCloseable) -> Unit,
) : BluetoothMidiConnection, AutoCloseable {

    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        device.closeQuietly()
        onClosed(this)
    }
}
