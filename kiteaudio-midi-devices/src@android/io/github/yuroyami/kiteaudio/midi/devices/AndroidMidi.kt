package io.github.yuroyami.kiteaudio.midi.devices

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiReceiver
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.util.concurrent.Executor

/** Takes the device that an open gives, or null when the open failed. */
internal typealias OpenAnswer = (AndroidMidiLink?) -> Unit

/** Takes bytes from an instrument: the array, the offset, the count and the framework's timestamp. */
internal typealias BytesReceiver = (ByteArray, Int, Int, Long) -> Unit

/** The part of `android.media.midi` that the backend needs. The tests put a fake in its place. */
internal interface AndroidMidi {

    /** Calls [onChange] on a private thread for every change of the device list, until [stop]. */
    fun watch(onChange: () -> Unit)

    /** Runs [action] on the thread of [watch]. After [stop] it does nothing. */
    fun post(action: () -> Unit)

    /** Reads the ports of every attached device now. */
    fun ports(): List<PortRef>

    /** Opens a Bluetooth device. The answer can come after [stop]. */
    fun openBluetooth(device: BluetoothDevice, answer: OpenAnswer)

    /** Writes an exception from the application's callback to the log. */
    fun logCallbackFailure(error: Throwable)

    /** Ends [watch] and its thread. */
    fun stop()
}

/** An open device. */
internal interface AndroidMidiLink : AutoCloseable {
    val ports: List<PortRef>

    /** Delivers the bytes of a port to [receiver] until the result is closed, or null when the port is busy or gone. */
    fun openForReading(portNumber: Int, receiver: BytesReceiver): AutoCloseable?

    /** Opens a port for writing, or null when the port is busy or gone. */
    fun openForWriting(portNumber: Int): AndroidMidiWriter?
}

/** A port that takes bytes. */
internal interface AndroidMidiWriter : AutoCloseable {
    /** Sends [bytes] now, in several writes when they are too long for one. */
    fun send(bytes: ByteArray)
}

/** One port of one device, with what is needed to open it again. The answer to [open] can come at any time. */
internal class PortRef(
    val port: MidiPort,
    val portNumber: Int,
    val deviceId: Int,
    val open: (OpenAnswer) -> Unit,
)

/** The MIDI service of this phone, or null when the phone has none. */
internal fun frameworkMidi(context: Context): AndroidMidi? =
    (context.getSystemService(Context.MIDI_SERVICE) as MidiManager?)?.let(::FrameworkMidi)

/**
 * Takes the answers to all opens in this process.
 *
 * An answer posted to a looper that has quit is lost, and with it the opened device. So this
 * thread is not the one of a single [AndroidMidi], which ends with [AndroidMidi.stop].
 */
private val answerHandler: Handler by lazy {
    Handler(HandlerThread("kiteaudio-midi-android-open").apply { isDaemon = true; start() }.looper)
}

private class FrameworkMidi(private val manager: MidiManager) : AndroidMidi {

    // One private thread takes every device callback and every later port scan, so no binder
    // call lands on the caller's thread.
    private val thread = HandlerThread("kiteaudio-midi-android-midi").apply { start() }
    private val handler = Handler(thread.looper)

    private var deviceCallback: MidiManager.DeviceCallback? = null

    override fun watch(onChange: () -> Unit) {
        val callback = object : MidiManager.DeviceCallback() {
            override fun onDeviceAdded(device: MidiDeviceInfo) = onChange()
            override fun onDeviceRemoved(device: MidiDeviceInfo) = onChange()
        }
        deviceCallback = callback
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.registerDeviceCallback(
                MidiManager.TRANSPORT_MIDI_BYTE_STREAM,
                Executor { command -> handler.post(command) },
                callback,
            )
        } else {
            registerLegacyCallback(callback)
        }
    }

    override fun post(action: () -> Unit) {
        handler.post(action)
    }

    override fun ports(): List<PortRef> {
        val infos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.getDevicesForTransport(MidiManager.TRANSPORT_MIDI_BYTE_STREAM).toList()
        } else {
            legacyDevices()
        }
        return infos.flatMap(::portsOf)
    }

    override fun openBluetooth(device: BluetoothDevice, answer: OpenAnswer) {
        manager.openBluetoothDevice(device, { opened -> answer(opened?.let(::link)) }, answerHandler)
    }

    override fun logCallbackFailure(error: Throwable) {
        Log.w("KiteAudio", "MIDI callback failed; message dropped", error)
    }

    override fun stop() {
        deviceCallback?.let(manager::unregisterDeviceCallback)
        thread.quitSafely()
    }

    @Suppress("DEPRECATION")
    private fun legacyDevices(): List<MidiDeviceInfo> = manager.devices.toList()

    @Suppress("DEPRECATION")
    private fun registerLegacyCallback(callback: MidiManager.DeviceCallback) {
        manager.registerDeviceCallback(callback, handler)
    }

    private fun link(device: MidiDevice): AndroidMidiLink = FrameworkLink(device, portsOf(device.info))

    private fun portsOf(info: MidiDeviceInfo): List<PortRef> = info.ports.map { portInfo ->
        PortRef(midiPort(info, portInfo), portInfo.portNumber, info.id) { answer ->
            manager.openDevice(info, { opened -> answer(opened?.let(::link)) }, answerHandler)
        }
    }
}

private class FrameworkLink(private val device: MidiDevice, override val ports: List<PortRef>) : AndroidMidiLink {

    // THE DIRECTION TRAP, as in midiPort below: reading opens what Android calls an output port,
    // and writing opens what it calls an input port.
    override fun openForReading(portNumber: Int, receiver: BytesReceiver): AutoCloseable? {
        val port = device.openOutputPort(portNumber) ?: return null
        val adapter = object : MidiReceiver() {
            override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) =
                receiver(msg, offset, count, timestamp)
        }
        try {
            port.connect(adapter)
        } catch (error: Exception) {
            port.closeQuietly()
            throw error
        }
        return AutoCloseable {
            port.disconnect(adapter)
            port.closeQuietly()
        }
    }

    override fun openForWriting(portNumber: Int): AndroidMidiWriter? {
        val port = device.openInputPort(portNumber) ?: return null
        return object : AndroidMidiWriter {
            // 0L means "now". The framework has no public name for it: its own source carries a
            // TODO about adding one. send splits anything too long for the port, onSend does not.
            override fun send(bytes: ByteArray) = port.send(bytes, 0, bytes.size, 0L)
            override fun close() = port.close()
        }
    }

    override fun close() = device.close()
}

private fun midiPort(info: MidiDeviceInfo, portInfo: MidiDeviceInfo.PortInfo): MidiPort {
    // THE DIRECTION TRAP. Android names a port after what it does for the instrument, not for
    // us. TYPE_OUTPUT is an output of the instrument, so it is what this app reads: INPUT here.
    // TYPE_INPUT is an input to the instrument, so it is what this app writes: OUTPUT here.
    val direction = if (portInfo.type == MidiDeviceInfo.PortInfo.TYPE_OUTPUT) {
        MidiDirection.INPUT
    } else {
        MidiDirection.OUTPUT
    }
    val properties = info.properties
    val deviceName = properties.getString(MidiDeviceInfo.PROPERTY_NAME)
        ?: properties.getString(MidiDeviceInfo.PROPERTY_PRODUCT)
        ?: "MIDI device ${info.id}"
    val portName = portInfo.name
    val name = if (portName.isNullOrBlank() || portName == deviceName) deviceName else "$deviceName $portName"
    return MidiPort(
        // Port numbers restart at zero per type, so the type belongs in the id.
        id = "${info.id}/${portInfo.type}/${portInfo.portNumber}",
        name = name,
        // On a USB device PROPERTY_NAME is already the maker and the product joined together,
        // and MidiPort.displayName drops the repeat.
        manufacturer = properties.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER),
        direction = direction,
        transport = when (info.type) {
            MidiDeviceInfo.TYPE_USB -> MidiTransport.USB
            MidiDeviceInfo.TYPE_VIRTUAL -> MidiTransport.VIRTUAL
            MidiDeviceInfo.TYPE_BLUETOOTH -> MidiTransport.BLUETOOTH
            else -> MidiTransport.UNKNOWN
        },
    )
}

internal fun AutoCloseable.closeQuietly() {
    try {
        close()
    } catch (ignored: Exception) {
        // Whatever this was is already gone, and there is nothing useful left to do about it.
    }
}
