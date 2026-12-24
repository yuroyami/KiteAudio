package io.github.yuroyami.kiteaudio.midi.devices

import android.bluetooth.BluetoothDevice
import io.github.yuroyami.kiteaudio.midi.NoteOn
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** The Android backend on the host JVM, with a fake in place of `MidiManager`. */
class AndroidMidiDevicesTest {

    private val midi = FakeAndroidMidi()
    private val keys = midi.device(1).also { midi.attached = listOf(it) }
    private val scope = CoroutineScope(Job() + Dispatchers.Default)

    private suspend fun heldAnswer(): OpenAnswer = withTimeout(5_000) {
        while (midi.held.isEmpty()) delay(1)
        midi.held.single()
    }

    @Test
    fun portsFollowTheDeviceListAndEmptyOnClose() {
        val devices = AndroidMidiDevices(midi, scope)
        assertEquals(keys.ports.map { it.port }, devices.ports.value)
        midi.attached = emptyList()
        assertNotNull(midi.onChange)()
        assertEquals(emptyList(), devices.ports.value)
        midi.attached = listOf(keys)
        devices.refresh()
        assertEquals(2, devices.ports.value.size)
        devices.close()
        assertEquals(emptyList(), devices.ports.value)
        assertTrue(midi.stopped)
    }

    @Test
    fun aScanThatFinishesLateDoesNotReplaceANewerList() {
        val firstRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        midi.afterReading = {
            midi.afterReading = {}
            firstRead.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        // The first scan runs in the constructor, after the device callback is in place.
        var devices: AndroidMidiDevices? = null
        val creating = thread { devices = AndroidMidiDevices(midi, scope) }
        assertTrue(firstRead.await(5, TimeUnit.SECONDS))
        midi.attached = listOf(keys, midi.device(2))
        assertNotNull(midi.onChange)()
        release.countDown()
        creating.join()
        assertEquals(4, assertNotNull(devices).ports.value.size)
        devices!!.close()
    }

    @Test
    fun aPhoneWithoutMidiHasNoPorts() = runBlocking<Unit> {
        val devices = AndroidMidiDevices(null, scope)
        devices.refresh()
        assertEquals(emptyList(), devices.ports.value)
        assertFailsWith<MidiPortException> { devices.openInput(keys.port(MidiDirection.INPUT)) { } }
        devices.close()
    }

    @Test
    fun aNoteArrivesAndCloseStopsDelivery() = runBlocking {
        val devices = AndroidMidiDevices(midi, scope)
        val heard = CopyOnWriteArrayList<TimedMidiMessage>()
        val input = devices.openInput(keys.port(MidiDirection.INPUT)) { heard += it }
        val receiver = assertNotNull(keys.receiver)
        receiver(byteArrayOf(0, 0x90.toByte(), 60, 100), 1, 3, 77L)
        assertEquals(listOf(TimedMidiMessage(NoteOn(0, 60, 100), 77L)), heard.toList())
        input.close()
        assertTrue(keys.closed)
        receiver(byteArrayOf(62, 100), 0, 2, 78L)
        assertEquals(1, heard.size)
        devices.close()
    }

    @Test
    fun aCallbackThatThrowsIsLoggedAndTheNextNoteArrives() = runBlocking {
        val devices = AndroidMidiDevices(midi, scope)
        val heard = CopyOnWriteArrayList<Any>()
        devices.openInput(keys.port(MidiDirection.INPUT)) {
            if (it.message == NoteOn(0, 60, 100)) error("expected test failure")
            heard += it.message
        }
        val receiver = assertNotNull(keys.receiver)
        receiver(byteArrayOf(0x90.toByte(), 60, 100, 62, 100), 0, 5, 0L)
        receiver(byteArrayOf(64, 100), 0, 2, 0L)
        assertEquals(listOf<Any>(NoteOn(0, 62, 100), NoteOn(0, 64, 100)), heard.toList())
        assertEquals(listOf("expected test failure"), midi.logged.map { it.message })
        devices.close()
    }

    @Test
    fun closeFailsAnOpenInFlightAndClosesTheLateDevice() = runBlocking {
        midi.holdsAnswers = true
        val devices = AndroidMidiDevices(midi, scope)
        val opening = async(Dispatchers.Default) {
            runCatching { devices.openOutput(keys.port(MidiDirection.OUTPUT)) }
        }
        val answer = heldAnswer()
        devices.close()
        val error = assertIs<MidiPortException>(withTimeout(5_000) { opening.await() }.exceptionOrNull())
        assertEquals("these MidiDevices are closed", error.message)
        assertTrue(!keys.closed)
        answer(keys)
        assertTrue(keys.closed, "the device that arrived after close must be closed")
    }

    @Test
    fun theEndOfTheScopeFailsABluetoothOpenInFlight() = runBlocking {
        midi.holdsAnswers = true
        val devices = AndroidMidiDevices(midi, scope)
        val opening = async(Dispatchers.Default) { runCatching { devices.openBluetoothMidiDevice(bluetoothDevice()) } }
        val answer = heldAnswer()
        scope.cancel()
        assertIs<MidiPortException>(withTimeout(5_000) { opening.await() }.exceptionOrNull())
        val late = midi.device(9)
        answer(late)
        assertTrue(late.closed)
    }

    @Test
    fun aCanceledOpenClosesTheLateDevice() = runBlocking {
        midi.holdsAnswers = true
        val devices = AndroidMidiDevices(midi, scope)
        val opening = async(Dispatchers.Default) { devices.openOutput(keys.port(MidiDirection.OUTPUT)) }
        val answer = heldAnswer()
        opening.cancel()
        assertFailsWith<CancellationException> { withTimeout(5_000) { opening.await() } }
        answer(keys)
        assertTrue(keys.closed)
        devices.close()
    }

    @Test
    fun anOpenThatFailsThrows() = runBlocking<Unit> {
        midi.holdsAnswers = true
        val devices = AndroidMidiDevices(midi, scope)
        val opening = async(Dispatchers.Default) {
            runCatching { devices.openOutput(keys.port(MidiDirection.OUTPUT)) }
        }
        heldAnswer()(null)
        assertIs<MidiPortException>(withTimeout(5_000) { opening.await() }.exceptionOrNull())
        devices.close()
        val closed = assertFailsWith<MidiPortException> { devices.openOutput(keys.port(MidiDirection.OUTPUT)) }
        assertEquals("these MidiDevices are closed", closed.message)
    }

    @Test
    fun aClosedObjectIsNotKeptByItsScope() {
        fun openAndClose(): WeakReference<AndroidMidiDevices> {
            val devices = AndroidMidiDevices(midi, scope)
            devices.close()
            return WeakReference(devices)
        }
        val reference = openAndClose()
        val end = System.nanoTime() + 5_000_000_000
        while (reference.get() != null && System.nanoTime() < end) {
            System.gc()
            Thread.sleep(10)
        }
        assertNull(reference.get(), "the scope still holds the closed devices")
        assertTrue(scope.coroutineContext[Job]!!.isActive)
    }

    @Test
    fun aLongSendIsNotBrokenByAnotherThread() = runBlocking<Unit> {
        val devices = AndroidMidiDevices(midi, scope)
        val output = devices.openOutput(keys.port(MidiDirection.OUTPUT))
        val dump = ByteArray(4_000) { (it % 0x80).toByte() }
        dump[0] = 0xF0.toByte()
        dump[dump.size - 1] = 0xF7.toByte()
        val done = Job()
        val notes = thread { while (done.isActive) output.send(NoteOn(0, 60, 100)) }
        repeat(500) { output.sendRaw(dump) }
        done.complete()
        notes.join()

        val writes = keys.writes.toList()
        var dumps = 0
        var index = 0
        while (index < writes.size) {
            if (writes[index][0] == 0xF0.toByte()) {
                val whole = writes.subList(index, index + 4).fold(ByteArray(0)) { all, part -> all + part }
                assertContentEquals(dump, whole, "write $index")
                dumps++
                index += 4
            } else {
                assertEquals(3, writes[index].size, "write $index")
                index++
            }
        }
        assertEquals(500, dumps)
        output.close()
        assertFailsWith<MidiPortException> { output.send(NoteOn(0, 60, 100)) }
        devices.close()
    }

    /** The class has no public constructor, and the fake never looks at the device. */
    private fun bluetoothDevice(): BluetoothDevice {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, BluetoothDevice::class.java) as BluetoothDevice
    }
}
