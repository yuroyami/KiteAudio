package io.github.yuroyami.kiteaudio.input

import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi
import io.github.yuroyami.kiteaudio.input.internal.CaptureEngine
import io.github.yuroyami.kiteaudio.input.internal.CaptureHost
import io.github.yuroyami.kiteaudio.input.internal.CaptureSink
import io.github.yuroyami.kiteaudio.input.internal.EngineInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Checks every order of a start, a notice of the system and a stop, with a fake engine and a queue that runs by hand. */
@OptIn(ExperimentalKiteAudioApi::class)
class EngineInputTest {

    private val processing = VoiceProcessing(echoCanceller = true, noiseSuppressor = true, gainControl = false)

    private inner class FakeEngine : CaptureEngine {
        lateinit var sink: CaptureSink
        var running = false
        var releases = 0

        override fun prepare(sink: CaptureSink): VoiceProcessing {
            this.sink = sink
            inPrepare()
            return processing
        }

        override fun start() {
            assertEquals(0, releases, "a freed engine must not start")
            beforeStart()
            running = true
            afterStart()
        }

        override fun release() {
            releases++
            running = false
        }
    }

    private var inPrepare: () -> Unit = {}
    private var beforeStart: () -> Unit = {}
    private var afterStart: () -> Unit = {}
    private val engines = ArrayList<FakeEngine>()
    private val queue = ArrayDeque<() -> Unit>()
    private var thread = "app"

    private fun drain() {
        val caller = thread
        thread = "control"
        while (queue.isNotEmpty()) queue.removeFirst()()
        thread = caller
    }

    private val host = object : CaptureHost {
        override fun newEngine(): CaptureEngine = FakeEngine().also { engines += it }
        override fun later(block: () -> Unit) { queue += block }
        override fun now(block: () -> Unit) {
            check(thread != "control") { "a wait for the queue on the queue never ends" }
            queue += block
            drain()
        }
        override fun currentThread(): Any = thread
    }

    private val events = ArrayList<AudioInputEvent>()
    private var onEvent: (AudioInputEvent) -> Unit = {}
    private val input = EngineInput(120, host) {
        events += it
        onEvent(it)
    }
    private var frames = 0

    /** Delivers [count] samples as the platform does, on its own thread. */
    private fun sound(engine: FakeEngine, count: Int = 120) {
        val caller = thread
        thread = "tap"
        engine.sink.buffer { engine.sink.push(FloatArray(count), count); null }
        thread = caller
    }

    /** The input holds no stream: the next start records, and its stop ends it. */
    private fun assertRecordsAgain() {
        inPrepare = {}
        beforeStart = {}
        afterStart = {}
        assertFalse(input.isRunning)
        assertTrue(engines.all { !it.running && it.releases == 1 }, "every engine is freed once")
        events.clear()
        frames = 0
        input.start { _, _ -> frames++ }
        drain()
        assertTrue(input.isRunning)
        sound(engines.last())
        assertEquals(1, frames)
        input.stop()
        assertEquals(listOf(AudioInputEvent.Started(processing), AudioInputEvent.Stopped), events)
        assertFalse(engines.last().running)
        assertEquals(1, engines.last().releases)
    }

    @Test
    fun aStreamStartsDeliversAndStops() {
        assertRecordsAgain()
        assertRecordsAgain()
    }

    @Test
    fun aNoticeAtAnyTimeOfAStartEndsTheStreamForGood() {
        val moments = listOf<(() -> Unit) -> Unit>({ inPrepare = it }, { beforeStart = it }, { afterStart = it })
        for ((index, moment) in moments.withIndex()) for (drained in listOf(true, false)) {
            events.clear()
            inPrepare = {}
            beforeStart = {}
            afterStart = {}
            moment {
                engines.last().sink.lost("a call came in")
                engines.last().sink.lost("a second notice")
                if (drained) drain()
            }
            input.start { _, _ -> frames++ }
            assertFalse(input.isRunning, "moment $index")
            drain()
            assertEquals(listOf(AudioInputEvent.DeviceLost("a call came in"), AudioInputEvent.Stopped), events, "moment $index")
            assertRecordsAgain()
        }
    }

    @Test
    fun aStopFromAnotherThreadDuringAStartFreesTheEngine() {
        val moments = listOf<(() -> Unit) -> Unit>({ inPrepare = it }, { beforeStart = it }, { afterStart = it })
        for (moment in moments) {
            events.clear()
            moment { input.stop() }
            input.start { _, _ -> frames++ }
            assertFalse(input.isRunning)
            drain()
            assertEquals<List<AudioInputEvent>>(listOf(AudioInputEvent.Stopped), events)
            assertRecordsAgain()
        }
    }

    @Test
    fun aStopRightAfterAStartNeverSendsStoppedBeforeStarted() {
        input.start { _, _ -> }
        input.stop()
        drain()
        assertEquals<List<AudioInputEvent>>(listOf(AudioInputEvent.Stopped), events)
        assertRecordsAgain()
    }

    @Test
    fun aFailedStartSendsFailedAloneAndCanBeRetried() {
        beforeStart = { error("no engine") }
        input.start { _, _ -> }
        drain()
        assertEquals("the microphone would not start", (events.single() as AudioInputEvent.Failed).reason)
        assertRecordsAgain()
    }

    @Test
    fun aNoticeAndAFailedStartEndTheStreamOnce() {
        beforeStart = {
            engines.last().sink.lost("the media services were reset")
            error("no engine")
        }
        input.start { _, _ -> }
        drain()
        assertEquals(listOf(AudioInputEvent.DeviceLost("the media services were reset"), AudioInputEvent.Stopped), events)
        assertRecordsAgain()
    }

    @Test
    fun aCallbackThatStopsTheInputGetsNoMoreFrames() {
        input.start { _, _ ->
            frames++
            input.stop()
        }
        drain()
        sound(engines.last(), 960)
        assertEquals(1, frames)
        assertFalse(input.isRunning)
        assertEquals(0, engines.last().releases, "the engine is not freed under its own callback")
        drain()
        assertEquals(AudioInputEvent.Stopped, events.last())
        assertRecordsAgain()
    }

    @Test
    fun aCallbackThatThrowsAndAConverterThatFailsEndTheStream() {
        input.start { _, _ -> error("the callback broke") }
        drain()
        sound(engines.last())
        drain()
        assertEquals("the callback broke", (events[1] as AudioInputEvent.Failed).cause?.message)
        assertRecordsAgain()

        events.clear()
        input.start { _, _ -> }
        drain()
        engines.last().sink.buffer { "no conversion" }
        drain()
        assertEquals<List<AudioInputEvent>>(
            listOf(AudioInputEvent.Started(processing), AudioInputEvent.Failed("no conversion"), AudioInputEvent.Stopped), events,
        )
        assertRecordsAgain()
    }

    @Test
    fun theObserverCanStopFromStartedAndStartFromStopped() {
        var restarts = 0
        onEvent = {
            if (it is AudioInputEvent.Started && restarts == 0) input.stop()
            if (it is AudioInputEvent.Stopped && restarts++ == 0) input.start { _, _ -> frames++ }
        }
        input.start { _, _ -> }
        drain()
        assertTrue(input.isRunning)
        assertEquals(
            listOf(AudioInputEvent.Started(processing), AudioInputEvent.Stopped, AudioInputEvent.Started(processing)), events,
        )
        onEvent = {}
        input.stop()
        assertRecordsAgain()
    }

    @Test
    fun aCloseDuringAStartEndsTheInput() {
        inPrepare = { input.close() }
        input.start { _, _ -> }
        drain()
        assertFalse(input.isRunning)
        assertEquals(1, engines.single().releases)
        assertFalse(engines.single().running)
        assertNull(events.firstOrNull { it is AudioInputEvent.Started })
        assertFailsWith<IllegalStateException> { input.start { _, _ -> } }
        input.close()
    }
}
