package io.github.yuroyami.kiteaudio.midi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MidiTimelineTest {

    private fun timelineOf(vararg tracks: List<SmfEvent>): MidiTimeline =
        SmfFile(1, Division.Ppq(96), tracks.map { SmfTrack(it) }).toTimeline()

    @Test
    fun deltasBecomeAbsoluteTicks() {
        val timeline = timelineOf(listOf(
            SmfEvent(0, NoteOn(0, 60, 100)),
            SmfEvent(96, NoteOff(0, 60, 0)),
            SmfEvent(96, NoteOn(0, 62, 100)),
            SmfEvent(0, EndOfTrack),
        ))
        assertEquals(listOf(0L, 96L, 192L, 192L), timeline.events.map { it.tick })
    }

    @Test
    fun tracksMergeInTickOrderKeepingTheirIndex() {
        val timeline = timelineOf(
            listOf(SmfEvent(0, NoteOn(0, 60, 100)), SmfEvent(200, EndOfTrack)),
            listOf(SmfEvent(100, NoteOn(1, 64, 100)), SmfEvent(100, EndOfTrack)),
        )
        val ticks = timeline.events.map { it.tick }
        assertEquals(ticks.sorted(), ticks, "events must come out in tick order")
        assertEquals(1, timeline.events.first { it.event is NoteOn && it.event.key == 64 }.track)
    }

    @Test
    fun aNoteOffClosesTheMatchingNote() {
        val notes = timelineOf(listOf(
            SmfEvent(0, NoteOn(0, 60, 100)),
            SmfEvent(96, NoteOff(0, 60, 64)),
            SmfEvent(0, EndOfTrack),
        )).notes
        assertEquals(1, notes.size)
        assertEquals(MidiNote(0, 96, 60, 100, 64, 0, 0), notes[0])
    }

    @Test
    fun aNoteOnWithVelocityZeroClosesTheNote() {
        val notes = timelineOf(listOf(
            SmfEvent(0, NoteOn(0, 60, 100)),
            SmfEvent(96, NoteOn(0, 60, 0)),
            SmfEvent(0, EndOfTrack),
        )).notes
        assertEquals(1, notes.size)
        assertEquals(96L, notes[0].endTick)
    }

    @Test
    fun stackedNotesOnOneKeyPairFirstInFirstOut() {
        val notes = timelineOf(listOf(
            SmfEvent(0, NoteOn(0, 60, 100)),
            SmfEvent(48, NoteOn(0, 60, 80)),
            SmfEvent(48, NoteOff(0, 60, 0)),
            SmfEvent(48, NoteOff(0, 60, 0)),
            SmfEvent(0, EndOfTrack),
        )).notes.sortedBy { it.startTick }
        assertEquals(2, notes.size)
        assertEquals(0L, notes[0].startTick); assertEquals(96L, notes[0].endTick)
        assertEquals(48L, notes[1].startTick); assertEquals(144L, notes[1].endTick)
    }

    @Test
    fun aNoteOffWithNoOpenNoteIsIgnored() {
        val notes = timelineOf(listOf(
            SmfEvent(0, NoteOff(0, 60, 64)),
            SmfEvent(0, EndOfTrack),
        )).notes
        assertTrue(notes.isEmpty())
    }

    @Test
    fun aNoteStillOpenAtTheEndClosesAtTheLastTick() {
        val notes = timelineOf(listOf(
            SmfEvent(0, NoteOn(0, 60, 100)),
            SmfEvent(240, EndOfTrack),
        )).notes
        assertEquals(1, notes.size)
        assertEquals(240L, notes[0].endTick)
    }

    @Test
    fun notesOnDifferentChannelsDoNotPairWithEachOther() {
        val notes = timelineOf(listOf(
            SmfEvent(0, NoteOn(0, 60, 100)),
            SmfEvent(0, NoteOn(1, 60, 90)),
            SmfEvent(96, NoteOff(1, 60, 0)),
            SmfEvent(96, NoteOff(0, 60, 0)),
            SmfEvent(0, EndOfTrack),
        )).notes
        assertEquals(2, notes.size)
        assertEquals(96L, notes.first { it.channel == 1 }.endTick)
        assertEquals(192L, notes.first { it.channel == 0 }.endTick)
    }

    @Test
    fun theTempoMapComesFromEveryTrack() {
        val timeline = timelineOf(
            listOf(SmfEvent(0, SetTempo(400_000)), SmfEvent(96, EndOfTrack)),
            listOf(SmfEvent(48, SetTempo(300_000)), SmfEvent(48, EndOfTrack)),
        )
        assertEquals(400_000.0, 60_000_000.0 / timeline.tempoMap.bpmAt(0))
        assertEquals(300_000.0, 60_000_000.0 / timeline.tempoMap.bpmAt(48))
    }

    @Test
    fun readTimelineIsAShortcutForReadThenToTimeline() {
        assertEquals(KiteMidi.read(MINIMAL_SMF).toTimeline().notes, KiteMidi.readTimeline(MINIMAL_SMF).notes)
    }

    /** The rule in its plainest form: search every open press of the key, this track first. */
    private fun pairedBySearch(events: List<TimedEvent>): List<MidiNote> {
        val open = ArrayList<TimedEvent>()
        val notes = ArrayList<MidiNote>()
        fun close(start: TimedEvent, end: Long, offVelocity: Int) {
            val on = start.event as NoteOn
            notes += MidiNote(start.tick, end, on.key, on.velocity, offVelocity, on.channel, start.track)
        }
        for (timed in events) when (val event = timed.event) {
            is NoteOn -> open += timed
            is NoteOff -> {
                fun matches(it: TimedEvent) = (it.event as NoteOn).let { on -> on.key == event.key && on.channel == event.channel }
                val start = open.firstOrNull { matches(it) && it.track == timed.track } ?: open.firstOrNull(::matches) ?: continue
                open.remove(start)
                close(start, timed.tick, event.velocity)
            }
            else -> Unit
        }
        for (start in open) close(start, events.last { it.track == start.track }.tick, 0)
        return notes
    }

    @Test
    fun overlappingPressesPairAsASearchOfAllOpenOnesWould() {
        val random = kotlin.random.Random(224)
        repeat(300) { round ->
            val tracks = List(3) {
                SmfTrack(List(30) {
                    val key = 60 + random.nextInt(2)
                    // Every press has its own velocity and tick, so each note can be told apart.
                    SmfEvent(1 + random.nextInt(9), if (random.nextInt(5) < 3) NoteOn(0, key, 1 + random.nextInt(127)) else NoteOff(0, key, random.nextInt(128)))
                })
            }
            val timeline = SmfFile(1, Division.Ppq(96), tracks).toTimeline()
            val order = compareBy<MidiNote>({ it.startTick }, { it.key }, { it.track }, { it.endTick })
            assertEquals(pairedBySearch(timeline.events).sortedWith(order), timeline.notes.sortedWith(order), "round $round")
        }
    }
}
