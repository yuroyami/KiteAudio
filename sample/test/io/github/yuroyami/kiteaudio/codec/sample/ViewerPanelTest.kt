package io.github.yuroyami.kiteaudio.codec.sample

import javax.swing.JTable
import io.github.yuroyami.kiteaudio.core.AudioFormat
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.EncodeTarget
import io.github.yuroyami.kiteaudio.codec.AudioKodec
import org.junit.Assume.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JLabel
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Paints the viewer off screen for a few files and saves each picture, so
 * that a person can look at the layout without a display. The pictures go to
 * the directory in `AUDIOKODEC_SAMPLE_SCREENS`, or to `build/sample-screens`.
 */
class ViewerPanelTest {
    private val directory = File(System.getenv("AUDIOKODEC_SAMPLE_SCREENS") ?: "build/sample-screens").apply { mkdirs() }

    /** Shows [file] as the window would and saves the picture as [name]. */
    private fun screen(name: String, file: File, playhead: Double = 0.0): Screen {
        val report = openSource(file).use { describe(file.name, it) }
        val outcome = if (report.looksDecodable) {
            runCatching { openDecoder(file).use { waveformPeaks(it, 2_000) } }
        } else {
            null
        }
        lateinit var image: BufferedImage
        lateinit var panel: ViewerPanel
        SwingUtilities.invokeAndWait {
            panel = ViewerPanel()
            panel.showReport(report)
            outcome?.onSuccess { peaks ->
                panel.showPeaks(peaks, report.info!!.format.sampleRate)
                panel.setPosition((peaks.totalFrames * playhead).toLong())
            }?.onFailure { panel.showDecodeProblem(readableProblem(it, report.container)) }
            image = panel.render(1040, 720)
        }
        ImageIO.write(image, "png", File(directory, "$name.png"))
        return Screen(panel, image)
    }

    /** A painted panel and its picture. */
    private class Screen(val panel: ViewerPanel, val image: BufferedImage) {
        /** The texts of the labels that the panel shows. */
        val labels: List<String> by lazy {
            fun texts(component: Component): List<String> = when {
                !component.isVisible -> emptyList()
                component is JLabel -> listOf(component.text)
                component is Container -> component.components.flatMap(::texts)
                else -> emptyList()
            }
            texts(panel)
        }

        /** The colors of one column of the waveform, from top to bottom, at [share] of its width. */
        fun waveformColumn(share: Double): List<Int> {
            val view = panel.waveform
            val corner = SwingUtilities.convertPoint(view, 0, 0, panel)
            return List(view.height) { image.getRGB(corner.x + (view.width * share).toInt(), corner.y + it) and 0xFFFFFF }
        }

        /** Fails when the audio did not decode into a waveform. */
        fun assertShowsAWaveform() {
            assertNotNull(panel.waveform.peaks, "$labels")
            assertNull(panel.waveform.message)
        }

        /** Fails unless [message] stands where the waveform would be. */
        fun assertShowsInsteadOfAWaveform(message: String) {
            assertNull(panel.waveform.peaks)
            assertEquals(message, panel.waveform.message)
            val drawn = waveformColumns().toSet()
            assertTrue(WAVEFORM_RMS !in drawn && WAVEFORM_RANGE !in drawn, "a waveform is drawn")
            assertTrue(drawn.size > 1, "no message is drawn")
        }

        private fun waveformColumns(): List<Int> = List(99) { waveformColumn((it + 1) / 100.0) }.flatten()
    }

    /** True when the band of rows from [top] to [bottom] holds more than [colours] distinct colours. */
    private fun BufferedImage.busy(top: Int, bottom: Int, colours: Int): Boolean {
        val seen = HashSet<Int>()
        for (y in top until bottom) for (x in 0 until width step 3) seen += getRGB(x, y)
        return seen.size > colours
    }

    @Test
    fun aTaggedFileShowsItsCoverTagsAndWaveform() {
        val flac = ViewerFixtures.library().first { it.label == "FLAC" }
        val screen = screen("tagged-flac", flac.file, playhead = 0.35)
        screen.assertShowsAWaveform()
        val image = screen.image
        // The waveform sits along the bottom: background, centre line, peaks, RMS and playhead.
        assertTrue(image.busy(image.height - 200, image.height - 60, 4))
        // The cover is drawn at the top left.
        assertTrue(image.busy(80, 280, 50))
    }

    @Test
    fun textFromAFileIsNeverShownAsAPage() {
        val page = "<html><img src=\"http://127.0.0.1:9/opened\"><b>Free music</b>"
        val wav = AudioKodec.encode(FloatArray(800), AudioFormat(8_000, 1), EncodeTarget.wav(16))
        val file = File.createTempFile("viewer", ".wav").apply { deleteOnExit() }
        file.writeBytes(AudioKodec.writeTags(wav, AudioKodec.readTags(wav).edit { set(TagField.TITLE, page) }))
        val report = openSource(file).use { describe(page, it) }
        SwingUtilities.invokeAndWait {
            val panel = ViewerPanel()
            panel.showReport(report)
            panel.setStatus(page)
            panel.render(1040, 720)
            fun all(component: Component): List<Component> =
                listOf(component) + if (component is Container) component.components.flatMap(::all) else emptyList()
            val parts = all(panel)
            val shown = parts.filterIsInstance<JLabel>().filter { it.text == page }
            assertTrue(shown.size >= 2, "the page is on ${shown.size} labels")
            for (label in shown) assertNull(label.getClientProperty("html"))
            val table = parts.filterIsInstance<JTable>().single()
            val row = (0 until table.rowCount).single { table.getValueAt(it, 1) == page }
            val cell = table.prepareRenderer(table.getCellRenderer(row, 1), row, 1) as JLabel
            assertEquals(page, cell.text)
            assertNull(cell.getClientProperty("html"))
        }
    }

    @Test
    fun surroundDrawsOneLanePerChannel() {
        val screen = screen("surround-wav", ViewerFixtures.surroundWav(), playhead = 0.5)
        screen.assertShowsAWaveform()
        val column = screen.waveformColumn(0.25)
        // Each lane has one unbroken line for its loudness, and a dark line parts it from the lane above.
        val loudness = column.indices.count { column[it] == WAVEFORM_RMS && (it == 0 || column[it - 1] != WAVEFORM_RMS) }
        assertEquals(6, loudness)
        assertEquals(5, column.count { it == LANE_BORDER })
    }

    @Test
    fun lossyFilesFromFfmpegShowTheirFormat() {
        val ffmpeg = Ffmpeg.find()
        assumeTrue("ffmpeg is not on PATH", ffmpeg != null)
        val files = ViewerFixtures.ffmpeg(ffmpeg!!)
        for (label in listOf("MP3", "CAF")) {
            val sample = files.first { it.label == label }
            val screen = screen("ffmpeg-${label.lowercase()}", sample.file)
            screen.assertShowsAWaveform()
            assertTrue(screen.labels.any { sample.container.displayName in it && sample.codec.displayName in it && "kHz" in it }, "${screen.labels}")
        }
    }

    @Test
    fun aFileWithoutADecoderAndADamagedFileShowWordsInsteadOfAWaveform() {
        val midi = screen("midi-not-decodable", ViewerFixtures.midi())
        midi.assertShowsInsteadOfAWaveform("No waveform: the audio cannot be decoded.")
        assertTrue(midi.labels.any { "This is a MIDI file, which AudioKodec cannot decode yet." in it }, "${midi.labels}")
        val truncated = screen("truncated-flac", ViewerFixtures.truncatedFlac())
        truncated.assertShowsInsteadOfAWaveform("No waveform: the audio could not be decoded.")
        assertTrue(truncated.labels.any { "This FLAC file ends early" in it }, "${truncated.labels}")
    }

    @Test
    fun beforeAFileIsOpenedThePanelSaysWhereToDropOne() {
        lateinit var image: BufferedImage
        SwingUtilities.invokeAndWait { image = ViewerPanel().render(1040, 720) }
        ImageIO.write(image, "png", File(directory, "empty.png"))
        assertTrue(image.busy(300, 380, 2))
    }

    private companion object {
        // The colors that WaveformView draws with.
        const val WAVEFORM_RANGE = 0x7E8CE0
        const val WAVEFORM_RMS = 0xC8D0FF
        const val LANE_BORDER = 0x101016
    }
}
