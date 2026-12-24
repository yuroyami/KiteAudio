package io.github.yuroyami.kiteaudio.midi.devices

import kotlin.test.Test
import kotlin.test.assertEquals

class ScanOrderTest {

    /** Runs scans that start in order and finish in the order of [finish], and gives the last list published. */
    private fun lastPublished(vararg finish: Int): Int {
        val order = ScanOrder()
        val scans = List(finish.size) { order.start() }
        var published = -1
        for (index in finish) if (order.mayPublish(scans[index])) published = index
        return published
    }

    @Test
    fun theScanThatStartedLastWins() {
        assertEquals(2, lastPublished(0, 1, 2))
        assertEquals(2, lastPublished(2, 0, 1))
        assertEquals(2, lastPublished(1, 2, 0))
    }

    @Test
    fun anOlderScanPublishesWhileTheNewerOneStillReads() {
        val order = ScanOrder()
        val older = order.start()
        val newer = order.start()
        assertEquals(true, order.mayPublish(older))
        assertEquals(true, order.mayPublish(newer))
        assertEquals(false, order.mayPublish(older))
    }
}
