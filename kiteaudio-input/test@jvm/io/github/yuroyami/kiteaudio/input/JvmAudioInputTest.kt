package io.github.yuroyami.kiteaudio.input

import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.TargetDataLine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * Checks the Java Sound microphone. The tests with "aLine" in the name need a real input line and are
 * skipped on a machine with none. The other tests use a fake line.
 */
@OptIn(ExperimentalKiteAudioApi::class)
class JvmAudioInputTest {

    /**
     * A line that delivers silence in real time: a read returns when its samples were recorded.
     * After [fullReads] reads it returns no bytes, as a line does that the system stopped.
     */
    private class FakeLine(private val fullReads: Int = Int.MAX_VALUE) {
        @Volatile private var running = false
        private val reads = AtomicInteger()
        val largestRead = AtomicInteger()
        private var recordedTo = 0L

        val line: TargetDataLine = Proxy.newProxyInstance(
            TargetDataLine::class.java.classLoader, arrayOf(TargetDataLine::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "start" -> { running = true; recordedTo = System.nanoTime(); null }
                "stop", "close" -> { running = false; null }
                "flush" -> null
                "isOpen" -> true
                "getBufferSize" -> 4 * 960 * 2
                "read" -> if (reads.incrementAndGet() > fullReads) 0 else {
                    val bytes = arguments[2] as Int
                    largestRead.accumulateAndGet(bytes / 2, ::maxOf)
                    // The line keeps 80 ms. Older sound is gone.
                    recordedTo = maxOf(recordedTo, System.nanoTime() - 80_000_000L) + bytes / 2 * 1_000_000_000L / 48_000
                    while (running && System.nanoTime() < recordedTo) LockSupport.parkNanos(recordedTo - System.nanoTime())
                    if (running) bytes else 0
                }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments[0]
                "toString" -> "FakeLine"
                else -> throw UnsupportedOperationException(method.name)
            }
        } as TargetDataLine
    }

    private class Events {
        val list = CopyOnWriteArrayList<AudioInputEvent>()
        val stopped = CountDownLatch(1)
        val observer: (AudioInputEvent) -> Unit = {
            list += it
            if (it is AudioInputEvent.Stopped) stopped.countDown()
        }
    }

    @Test
    fun availabilityNeverThrows() {
        val available: Boolean = audioInputAvailable()
        println("a microphone line is available: $available")
    }

    @Test
    fun withoutALineTheOpenFailsClearly() {
        assumeTrue(!audioInputAvailable(), "this machine has a microphone line")
        assertFailsWith<UnsupportedOperationException> { openAudioInput() }
    }

    @Test
    fun aLineDeliversExactFrames() {
        assumeTrue(audioInputAvailable(), "this machine has no microphone line")
        val events = Events()
        val sizes = CopyOnWriteArrayList<Int>()
        val ten = CountDownLatch(10)
        val input = openAudioInput(onEvent = events.observer)
        try {
            assertEquals(960, input.frameSamples)
            input.start { _, frames ->
                sizes += frames
                ten.countDown()
            }
            assertTrue(ten.await(2, TimeUnit.SECONDS), "10 frames in 2 s, got ${sizes.size} with the events ${events.list}")
            assertTrue(input.isRunning)
            assertTrue(sizes.all { it == 960 }, "every frame has 960 samples: $sizes")
        } finally {
            input.stop()
            input.close()
        }
        assertFalse(input.isRunning)
        assertTrue(events.stopped.await(2, TimeUnit.SECONDS), "Stopped arrives: ${events.list}")
        assertEquals(AudioInputEvent.Started(VoiceProcessing(false, false, false)), events.list.first())
        assertEquals(AudioInputEvent.Stopped, events.list.last())
    }

    @Test
    fun aBadFrameSizeIsRefusedBeforeTheLineOpens() {
        assertFailsWith<IllegalArgumentException> { openAudioInput(frameSamples = 1000) }
    }

    @Test
    fun stopIsSafeTwice() {
        val events = Events()
        val input = JvmAudioInput(960, { FakeLine().line }, events.observer)
        val first = CountDownLatch(1)
        input.start { _, _ -> first.countDown() }
        assertTrue(first.await(2, TimeUnit.SECONDS), "a frame arrives")
        input.stop()
        input.stop()
        assertFalse(input.isRunning)
        input.close()
        input.close()
        assertEquals(1, events.list.count { it is AudioInputEvent.Stopped })
    }

    @Test
    fun anInputRecordsAgainAfterAStop() {
        val events = Events()
        val input = JvmAudioInput(960, { FakeLine().line }, events.observer)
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
    fun theObserverStartsTheNextStreamFromStopped() {
        val events = Events()
        val again = CountDownLatch(1)
        lateinit var input: AudioInput
        input = JvmAudioInput(960, { FakeLine().line }) { event ->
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
    fun framesKeepTheirSizeForEveryFrameSize() {
        for (frameSamples in intArrayOf(120, 240, 480, 960)) {
            val sizes = CopyOnWriteArrayList<Int>()
            val enough = CountDownLatch(8)
            val input = JvmAudioInput(frameSamples, { FakeLine().line }) {}
            input.start { _, frames ->
                sizes += frames
                enough.countDown()
            }
            assertTrue(enough.await(2, TimeUnit.SECONDS), "8 frames of $frameSamples samples")
            input.close()
            assertTrue(sizes.all { it == frameSamples }, "$frameSamples: $sizes")
        }
    }

    @Test
    fun aShortFrameIsReadAsSoonAsItIsRecorded() {
        for (frameSamples in intArrayOf(120, 240, 480, 960)) {
            val fake = FakeLine()
            val times = LongArray(41)
            val calls = AtomicInteger()
            val enough = CountDownLatch(times.size)
            val input = JvmAudioInput(frameSamples, { fake.line }) {}
            input.start { _, _ ->
                val call = calls.getAndIncrement()
                if (call < times.size) times[call] = System.nanoTime()
                enough.countDown()
            }
            assertTrue(enough.await(5, TimeUnit.SECONDS), "${times.size} frames of $frameSamples samples")
            input.close()
            assertEquals(frameSamples, fake.largestRead.get())
            // The frames come one by one. In bursts of 20 ms, the median gap of a short frame is about 0.
            val gaps = List(times.size - 1) { times[it + 1] - times[it] }.sorted()
            assertTrue(gaps[gaps.size / 2] > frameSamples * 1_000_000_000L / 48_000 / 2, "$frameSamples: $gaps")
        }
    }

    @Test
    fun aCallbackThatStopsTheInputGetsNoMoreFrames() {
        val events = Events()
        val calls = AtomicInteger()
        lateinit var input: AudioInput
        input = JvmAudioInput(120, { FakeLine().line }, events.observer)
        input.start { _, _ ->
            calls.incrementAndGet()
            input.stop()
        }
        assertTrue(events.stopped.await(2, TimeUnit.SECONDS), "Stopped arrives: ${events.list}")
        input.close()
        assertEquals(1, calls.get())
    }

    @Test
    fun aLineThatStopsDeliveringIsReportedLost() {
        val events = Events()
        val input = JvmAudioInput(960, { FakeLine(fullReads = 3).line }, events.observer)
        input.start { _, _ -> }
        assertTrue(events.stopped.await(2, TimeUnit.SECONDS), "Stopped arrives: ${events.list}")
        assertFalse(input.isRunning)
        assertIs<AudioInputEvent.DeviceLost>(events.list[events.list.size - 2])
        assertEquals(AudioInputEvent.Stopped, events.list.last())
        input.close()
    }

    @Test
    fun aStartAfterALossOpensANewLine() {
        val events = Events()
        val opens = AtomicInteger()
        val stops = LinkedBlockingQueue<Unit>()
        val frame = CountDownLatch(1)
        // The first line dies, the second open fails, and the third line works.
        val open: () -> TargetDataLine = {
            when (opens.incrementAndGet()) {
                1 -> FakeLine(fullReads = 3).line
                2 -> throw LineUnavailableException("the microphone is still gone")
                else -> FakeLine().line
            }
        }
        val input = JvmAudioInput(960, open) {
            events.observer(it)
            if (it is AudioInputEvent.Stopped) stops += Unit
        }
        input.start { _, _ -> }
        assertTrue(stops.poll(2, TimeUnit.SECONDS) != null, "the first stream ends: ${events.list}")
        input.start { _, _ -> }
        assertFalse(input.isRunning)
        assertIs<LineUnavailableException>(assertIs<AudioInputEvent.Failed>(events.list.last()).cause)
        input.start { _, _ -> frame.countDown() }
        assertTrue(frame.await(2, TimeUnit.SECONDS), "the new line delivers: ${events.list}")
        input.close()
        assertEquals(3, opens.get())
        assertEquals(1, events.list.count { it is AudioInputEvent.DeviceLost })
    }

    @Test
    fun aCallbackThatThrowsIsReportedAndEndsTheStream() {
        val events = Events()
        val input = JvmAudioInput(960, { FakeLine().line }, events.observer)
        input.start { _, _ -> throw IllegalStateException("the callback broke") }
        assertTrue(events.stopped.await(2, TimeUnit.SECONDS), "Stopped arrives: ${events.list}")
        assertFalse(input.isRunning)
        val failed = assertIs<AudioInputEvent.Failed>(events.list[events.list.size - 2])
        assertIs<IllegalStateException>(failed.cause)
        input.close()
    }

    @Test
    fun aCallbackSlowerThanTheLineBufferIsReportedAsAnOverrun() {
        val events = Events()
        val calls = AtomicInteger()
        val second = CountDownLatch(2)
        val input = JvmAudioInput(960, { FakeLine().line }, events.observer)
        // The fake line holds 80 ms. The first callback keeps the thread for 150 ms.
        input.start { _, _ ->
            if (calls.getAndIncrement() == 0) Thread.sleep(150)
            second.countDown()
        }
        assertTrue(second.await(2, TimeUnit.SECONDS), "a second frame arrives")
        input.close()
        val overrun = events.list.filterIsInstance<AudioInputEvent.Overrun>().firstOrNull()
        assertTrue(overrun != null && overrun.droppedFrames >= 3000, "70 ms or more were lost: ${events.list}")
    }

    @Test
    fun aStartAfterACloseIsRefused() {
        val input = JvmAudioInput(960, { FakeLine().line }) {}
        input.close()
        assertFailsWith<IllegalStateException> { input.start { _, _ -> } }
    }
}
