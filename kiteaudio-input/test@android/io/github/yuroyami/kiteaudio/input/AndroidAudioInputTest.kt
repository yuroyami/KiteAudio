package io.github.yuroyami.kiteaudio.input

import android.media.AudioDeviceInfo
import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The Android microphone on the host JVM, with a fake record in place of `AudioRecord`. */
@OptIn(ExperimentalKiteAudioApi::class)
class AndroidAudioInputTest {

    /**
     * A record that delivers silence in real time: a read returns when its samples were recorded.
     * After [fullReads] reads it returns the error code of a dead `AudioRecord`.
     */
    private class FakeRecord(
        override val processing: VoiceProcessing = VoiceProcessing(true, true, false),
        private val fullReads: Int = Int.MAX_VALUE,
        private val starts: Boolean = true,
    ) : AndroidPcmRecord {
        @Volatile var recording = false
        @Volatile var released = false
        val preferred = CopyOnWriteArrayList<String>()
        private val reads = AtomicInteger()
        val largestRead = AtomicInteger()
        private var recordedTo = 0L
        override val bufferSizeInFrames: Int = 3840
        override fun startRecording(): Boolean {
            recording = starts
            recordedTo = System.nanoTime()
            return starts
        }
        override fun stop() { recording = false }
        override fun release() {
            recording = false
            released = true
        }
        override fun read(data: ShortArray, offset: Int, count: Int): Int {
            if (reads.incrementAndGet() > fullReads) return -6
            largestRead.accumulateAndGet(count, ::maxOf)
            recordedTo = maxOf(recordedTo, System.nanoTime() - 80_000_000L) + count * 1_000_000_000L / 48_000
            while (recording && System.nanoTime() < recordedTo) LockSupport.parkNanos(recordedTo - System.nanoTime())
            return if (recording) count else 0
        }
        override fun raiseWorkerPriority() {}
        override fun preferDevice(device: AudioDeviceInfo?): Boolean {
            preferred += if (device == null) "null" else "a device"
            return true
        }
    }

    private class Events {
        val list = CopyOnWriteArrayList<AudioInputEvent>()
        val stopped = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val observer: (AudioInputEvent) -> Unit = {
            list += it
            if (it is AudioInputEvent.Stopped) stopped.countDown()
            if (it is AudioInputEvent.Failed) failed.countDown()
        }
    }

    @Test
    fun aRecordDeliversExactFrames() {
        for (frameSamples in intArrayOf(120, 240, 480, 960)) {
            val events = Events()
            val record = FakeRecord()
            val sizes = CopyOnWriteArrayList<Int>()
            val ten = CountDownLatch(10)
            val input = AndroidAudioInput(frameSamples, { record }, events.observer)
            assertEquals(frameSamples, input.frameSamples)
            input.start { _, frames ->
                sizes += frames
                ten.countDown()
            }
            assertTrue(ten.await(2, TimeUnit.SECONDS), "10 frames of $frameSamples samples: ${events.list}")
            assertTrue(input.isRunning)
            input.stop()
            assertFalse(input.isRunning)
            assertFalse(record.recording)
            assertEquals(frameSamples, record.largestRead.get(), "one frame for each read")
            assertTrue(sizes.all { it == frameSamples }, "$frameSamples: $sizes")
            assertEquals(AudioInputEvent.Started(VoiceProcessing(true, true, false)), events.list.first())
            assertEquals(AudioInputEvent.Stopped, events.list.last())
            input.close()
        }
    }

    @Test
    fun stopIsSafeTwice() {
        val events = Events()
        val record = FakeRecord()
        val input = AndroidAudioInput(960, { record }, events.observer)
        val first = CountDownLatch(1)
        input.start { _, _ -> first.countDown() }
        assertTrue(first.await(2, TimeUnit.SECONDS), "a frame arrives")
        input.stop()
        input.stop()
        input.close()
        input.close()
        assertTrue(record.released)
        assertEquals(1, events.list.count { it is AudioInputEvent.Stopped })
    }

    @Test
    fun anInputRecordsAgainAfterAStop() {
        val events = Events()
        val input = AndroidAudioInput(960, { FakeRecord() }, events.observer)
        for (round in 1..2) {
            val first = CountDownLatch(1)
            input.start { _, _ -> first.countDown() }
            assertTrue(first.await(2, TimeUnit.SECONDS), "a frame arrives in round $round")
            input.stop()
        }
        input.close()
        assertEquals(2, events.list.count { it is AudioInputEvent.Started })
        assertEquals(2, events.list.count { it is AudioInputEvent.Stopped })
    }

    @Test
    fun aCallbackThatStopsTheInputGetsNoMoreFrames() {
        val events = Events()
        val calls = AtomicInteger()
        lateinit var input: AudioInput
        input = AndroidAudioInput(120, { FakeRecord() }, events.observer)
        input.start { _, _ ->
            calls.incrementAndGet()
            input.stop()
        }
        assertTrue(events.stopped.await(2, TimeUnit.SECONDS), "Stopped arrives: ${events.list}")
        input.close()
        assertEquals(1, calls.get())
    }

    @Test
    fun theObserverStartsTheNextStreamFromStopped() {
        val events = Events()
        val again = CountDownLatch(1)
        lateinit var input: AudioInput
        input = AndroidAudioInput(960, { FakeRecord() }) { event ->
            events.observer(event)
            if (event is AudioInputEvent.Stopped && events.list.count { it is AudioInputEvent.Stopped } == 1) {
                input.start { _, _ -> again.countDown() }
                // The next stream waits with its Started until this observer has returned.
                Thread.sleep(50)
                events.list += AudioInputEvent.Failed("the observer returns")
            }
        }
        input.start { _, _ -> input.stop() }
        assertTrue(again.await(2, TimeUnit.SECONDS), "a frame of the second stream arrives: ${events.list}")
        assertTrue(input.isRunning)
        input.close()
        assertEquals(
            listOf("Started", "Stopped", "Failed", "Started", "Stopped"),
            events.list.map { it::class.simpleName },
        )
    }

    @Test
    fun aReadErrorIsReportedLost() {
        val events = Events()
        val input = AndroidAudioInput(960, { FakeRecord(fullReads = 3) }, events.observer)
        input.start { _, _ -> }
        assertTrue(events.stopped.await(2, TimeUnit.SECONDS), "Stopped arrives: ${events.list}")
        assertFalse(input.isRunning)
        assertIs<AudioInputEvent.DeviceLost>(events.list[events.list.size - 2])
        assertEquals(AudioInputEvent.Stopped, events.list.last())
        input.close()
    }

    @Test
    fun aStartAfterALossMakesANewRecordAndKeepsTheDevice() {
        val events = Events()
        val records = listOf(FakeRecord(fullReads = 3), FakeRecord(starts = false), FakeRecord())
        val opens = AtomicInteger()
        val frame = CountDownLatch(1)
        val input: AudioInput = AndroidAudioInput(960, { records[opens.getAndIncrement()] }, events.observer)
        // The constructor of AudioDeviceInfo is not public.
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
        val device = unsafe.allocateInstance(AudioDeviceInfo::class.java) as AudioDeviceInfo
        assertTrue(input.preferDevice(device))
        input.start { _, _ -> }
        assertTrue(events.stopped.await(2, TimeUnit.SECONDS), "Stopped arrives: ${events.list}")
        input.start { _, _ -> }
        assertIs<AudioInputEvent.Failed>(events.list.last())
        input.start { _, _ -> frame.countDown() }
        assertTrue(frame.await(2, TimeUnit.SECONDS), "the new record delivers: ${events.list}")
        input.close()
        assertEquals(3, opens.get())
        assertTrue(records.all { it.released && it.preferred.size == 1 })
        assertEquals(1, events.list.count { it is AudioInputEvent.DeviceLost })
    }

    @Test
    fun aRecordThatDoesNotStartIsReportedAsFailed() {
        val events = Events()
        val input = AndroidAudioInput(960, { FakeRecord(starts = false) }, events.observer)
        input.start { _, _ -> }
        assertTrue(events.failed.await(2, TimeUnit.SECONDS), "Failed arrives: ${events.list}")
        assertFalse(input.isRunning)
        input.close()
    }

    @Test
    fun aCallbackThatThrowsIsReportedAndEndsTheStream() {
        val events = Events()
        val input = AndroidAudioInput(960, { FakeRecord() }, events.observer)
        input.start { _, _ -> throw IllegalStateException("the callback broke") }
        assertTrue(events.stopped.await(2, TimeUnit.SECONDS), "Stopped arrives: ${events.list}")
        assertIs<IllegalStateException>(assertIs<AudioInputEvent.Failed>(events.list[events.list.size - 2]).cause)
        input.close()
    }

    @Test
    fun aDeviceChoiceReachesTheRecord() {
        val record = FakeRecord()
        val input: AudioInput = AndroidAudioInput(960, { record }) {}
        assertTrue(input.preferDevice(null))
        assertEquals(listOf("null"), record.preferred.toList())
        input.close()
    }

    @Test
    fun aDeviceChoiceOnAnotherInputDoesNothing() {
        val other = object : AudioInput {
            override val frameSamples: Int = 960
            override val isRunning: Boolean = false
            override fun start(callback: AudioCaptureCallback) {}
            override fun stop() {}
            override fun close() {}
        }
        assertFalse(other.preferDevice(null))
    }
}
