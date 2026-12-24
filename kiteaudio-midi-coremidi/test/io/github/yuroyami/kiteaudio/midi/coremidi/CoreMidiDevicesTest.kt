package io.github.yuroyami.kiteaudio.midi.coremidi

import io.github.yuroyami.kiteaudio.midi.NoteOn
import io.github.yuroyami.kiteaudio.midi.devices.MidiDirection
import io.github.yuroyami.kiteaudio.midi.devices.MidiPort
import io.github.yuroyami.kiteaudio.midi.devices.MidiTransport
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import io.github.yuroyami.kiteaudio.midi.devices.MidiInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import io.github.yuroyami.kiteaudio.midi.devices.MidiPortException
import org.junit.jupiter.api.Assumptions.assumeTrue

/** A virtual source is the test's way of being a piano: CoreMIDI lists it like any other. */
private class VirtualSource(name: String) {
    private val arena = Arena.ofShared()
    private val client: Int
    private val endpoint: Int

    init {
        val out = arena.allocate(ValueLayout.JAVA_INT)
        check(CoreMidi.withCfString(arena, "$name client") { cfName -> CoreMidi.clientCreate.invoke(cfName, MemorySegment.NULL, MemorySegment.NULL, out) as Int } == 0)
        client = out.get(ValueLayout.JAVA_INT, 0)
        val endpointOut = arena.allocate(ValueLayout.JAVA_INT)
        check(CoreMidi.withCfString(arena, name) { cfName -> CoreMidi.sourceCreate.invoke(client, cfName, endpointOut) as Int } == 0)
        endpoint = endpointOut.get(ValueLayout.JAVA_INT, 0)
    }

    fun send(bytes: ByteArray) {
        Arena.ofConfined().use { scratch -> check(CoreMidi.received.invoke(endpoint, CoreMidi.packetList(scratch, bytes)) as Int == 0) }
    }

    fun close() {
        CoreMidi.endpointDispose.invoke(endpoint) as Int
        CoreMidi.clientDispose.invoke(client) as Int
        arena.close()
    }
}

class CoreMidiDevicesTest {
    @Test
    fun aScanThatFinishesLateDoesNotReplaceANewerList() {
        fun port(id: String) = MidiPort(id, id, null, MidiDirection.INPUT, MidiTransport.USB)
        val before = listOf(port("in:1"))
        val after = listOf(port("in:1"), port("in:2"))
        val reads = AtomicInteger()
        val firstRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        val list = CoreMidiPortList {
            if (reads.incrementAndGet() == 1) {
                firstRead.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                before
            } else after
        }
        val first = thread { list.refresh() }
        assertTrue(firstRead.await(5, TimeUnit.SECONDS))
        list.refresh()
        assertEquals(after, list.ports.value)
        release.countDown()
        first.join()
        assertEquals(after, list.ports.value)
        list.close()
        list.refresh()
        assertTrue(list.ports.value.isEmpty())
    }

    @Test
    fun failedDisposalRetainsOwnershipAndNeverRunsTheFreeStep() = runBlocking {
        val resource = Any()
        val attempts = AtomicInteger()
        val frees = AtomicInteger()
        CoreMidiCleanup.dispose("expected failing fixture", resource, { attempts.incrementAndGet(); -1 }) {
            frees.incrementAndGet()
        }
        withTimeout(5_000) { while (!CoreMidiCleanup.isRetained(resource)) delay(1) }
        assertEquals(3, attempts.get())
        assertEquals(0, frees.get())
    }

    @Test
    fun successfulDisposalRetryFreesOnlyAfterSuccess() = runBlocking {
        val resource = Any()
        val attempts = AtomicInteger()
        val freed = CompletableDeferred<Unit>()
        CoreMidiCleanup.dispose("retry fixture", resource, { if (attempts.incrementAndGet() < 3) -1 else 0 }) {
            freed.complete(Unit)
        }
        withTimeout(5_000) { freed.await() }
        assertEquals(3, attempts.get())
        assertTrue(!CoreMidiCleanup.isRetained(resource))
    }

    @Test
    fun callbackFailuresDoNotEscapeTheBoundary() {
        var reached = false
        containCallbackFailure { reached = true; error("expected test callback failure") }
        assertTrue(reached)
    }

    @Test
    fun packetLengthRejectsOversizedSendsBeforeNarrowing() {
        assumeTrue(coreMidiAvailable(), "CoreMIDI is not available on this machine")
        Arena.ofConfined().use { arena ->
            val packet = CoreMidi.packetList(arena, ByteArray(65_520))
            assertEquals(65_520, packet.get(ValueLayout.JAVA_SHORT.withByteAlignment(1), 12).toInt() and 0xffff)
            assertTrue(packet.byteSize() <= 65_536)
            assertFailsWith<MidiPortException> { CoreMidi.packetList(arena, ByteArray(65_521)) }
            assertFailsWith<MidiPortException> { CoreMidi.packetList(arena, ByteArray(65_536)) }
        }
    }

    @Test
    fun sendOnAClosedOutputThrowsAlsoForAnEmptyArray() = runBlocking<Unit>(Dispatchers.Default) {
        assumeTrue(coreMidiAvailable(), "CoreMIDI is not available on this machine")
        val devices = CoreMidiDevices(this, "KiteAudio closed output test")
        try {
            // Sending is never reached, so the output needs no real destination.
            val port = MidiPort("out:test", "KiteAudio closed output", null, MidiDirection.OUTPUT, MidiTransport.VIRTUAL)
            val output = CoreMidiOutput(devices, port, 0)
            output.sendRaw(ByteArray(0))
            output.close()
            val error = assertFailsWith<MidiPortException> { output.send(NoteOn(0, 60, 100)) }
            assertTrue("closed" in error.message.orEmpty(), error.message)
            assertFailsWith<MidiPortException> { output.sendRaw(ByteArray(0)) }
        } finally {
            devices.close()
        }
    }

    @Test
    fun aCallbackCanCloseItsInputAndOwnerAndDisableFurtherDelivery() = runBlocking(Dispatchers.Default) {
        assumeTrue(coreMidiAvailable(), "CoreMIDI is not available on this machine")
        val devices = coreMidiDevices(this)
        val virtual = VirtualSource("KiteAudio FFM callback close source")
        val input = AtomicReference<MidiInput?>()
        val deliveries = AtomicInteger()
        val closeReturned = CompletableDeferred<Unit>()
        try {
            devices.refresh()
            val port = devices.ports.value.first {
                it.name == "KiteAudio FFM callback close source" && it.direction == MidiDirection.INPUT
            }
            input.set(devices.openInput(port) {
                deliveries.incrementAndGet()
                input.get()?.close()
                devices.close()
                closeReturned.complete(Unit)
            })
            virtual.send(NoteOn(0, 60, 100).toBytes())
            withTimeout(5_000) { closeReturned.await() }
            virtual.send(NoteOn(0, 62, 100).toBytes())
            delay(250)
            assertEquals(1, deliveries.get(), "closed input must not deliver the second send")
            assertTrue(devices.ports.value.isEmpty())
            // This signal and bounded delivery window prove callback-close returns safely;
            // they do not assert completion of deferred native disposal or allocation release.
        } finally {
            input.get()?.close()
            devices.close()
            virtual.close()
        }
    }

    @Test
    fun aVirtualSourceIsListedAndItsNoteComesThrough() = runBlocking(Dispatchers.Default) {
        assumeTrue(coreMidiAvailable(), "CoreMIDI is not available on this machine")
        val devices = coreMidiDevices(this)
        val virtual = VirtualSource("KiteAudio test source")
        try {
            val port = withTimeout(5_000L) {
                var found = devices.ports.value.firstOrNull { it.name == "KiteAudio test source" && it.direction == MidiDirection.INPUT }
                while (found == null) {
                    delay(50L)
                    devices.refresh()
                    found = devices.ports.value.firstOrNull { it.name == "KiteAudio test source" && it.direction == MidiDirection.INPUT }
                }
                found
            }
            val heard = CompletableDeferred<NoteOn>()
            val input = devices.openInput(port) { timed -> (timed.message as? NoteOn)?.let { heard.complete(it) } }
            virtual.send(byteArrayOf(0x90.toByte(), 60, 100))
            assertEquals(NoteOn(0, 60, 100), withTimeout(5_000L) { heard.await() })
            input.close()
        } finally {
            virtual.close()
            devices.close()
        }
    }

    @Test
    fun aCallbackThatThrowsLosesOnlyThatMessage() = runBlocking(Dispatchers.Default) {
        assumeTrue(coreMidiAvailable(), "CoreMIDI is not available on this machine")
        val devices = coreMidiDevices(this)
        val virtual = VirtualSource("KiteAudio FFM throwing callback source")
        try {
            devices.refresh()
            val port = devices.ports.value.first {
                it.name == "KiteAudio FFM throwing callback source" && it.direction == MidiDirection.INPUT
            }
            val heard = CopyOnWriteArrayList<Any>()
            val input = devices.openInput(port) { timed ->
                if (timed.message == NoteOn(0, 60, 100)) error("expected test failure")
                heard += timed.message
            }
            // Both notes are in one packet, so the second one shows that the packet is read to its end.
            virtual.send(NoteOn(0, 60, 100).toBytes() + NoteOn(0, 62, 100).toBytes())
            virtual.send(NoteOn(0, 64, 100).toBytes())
            withTimeout(5_000L) { while (heard.size < 2) delay(10L) }
            assertEquals(listOf<Any>(NoteOn(0, 62, 100), NoteOn(0, 64, 100)), heard.toList())
            input.close()
        } finally {
            virtual.close()
            devices.close()
        }
    }

    @Test
    fun aSourceThatAppearsLaterIsSeenWithoutRefresh() = runBlocking(Dispatchers.Default) {
        assumeTrue(coreMidiAvailable(), "CoreMIDI is not available on this machine")
        val devices = coreMidiDevices(this)
        try {
            val virtual = VirtualSource("KiteAudio late source")
            try {
                withTimeout(5_000L) {
                    while (devices.ports.value.none { it.name == "KiteAudio late source" }) delay(50L)
                }
            } finally {
                virtual.close()
            }
            withTimeout(5_000L) {
                while (devices.ports.value.any { it.name == "KiteAudio late source" }) delay(50L)
            }
        } finally {
            devices.close()
        }
    }

    @Test
    fun laterDevicesSeeChangesAfterTheFirstOnesClosed() = runBlocking(Dispatchers.Default) {
        assumeTrue(coreMidiAvailable(), "CoreMIDI is not available on this machine")
        val name = "KiteAudio reopened source"
        suspend fun CoreMidiDevices.waitFor(present: Boolean) = withTimeout(5_000L) {
            while (ports.value.any { it.name == name } != present) delay(10L)
        }
        CoreMidiDevices(this, "KiteAudio first").close()
        val second = CoreMidiDevices(this, "KiteAudio second")
        val third = CoreMidiDevices(this, "KiteAudio third")
        try {
            val virtual = VirtualSource(name)
            try {
                // Both are open, so each notification has to reach its own object.
                second.waitFor(present = true)
                third.waitFor(present = true)
                second.close()
            } finally {
                virtual.close()
            }
            third.waitFor(present = false)
        } finally {
            second.close()
            third.close()
        }
    }

    @Test
    fun theRunLoopThreadReturnsResultsAndOutlivesAFailure() {
        assumeTrue(coreMidiAvailable(), "CoreMIDI is not available on this machine")
        val loop = CoreMidiLoop.shared
        assertFailsWith<MidiPortException> { loop.call { throw MidiPortException("expected test failure") } }
        // The inner call is already on the thread, so waiting for the queue would never end.
        val (outer, inner) = loop.call { Thread.currentThread() to loop.call { Thread.currentThread() } }
        assertEquals("KiteAudio-midi-coremidi", outer.name)
        assertEquals(outer, inner)
    }
}
