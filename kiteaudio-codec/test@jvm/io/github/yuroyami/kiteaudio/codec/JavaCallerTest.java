package io.github.yuroyami.kiteaudio.codec;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.github.yuroyami.kiteaudio.codec.tag.TagBundle;
import io.github.yuroyami.kiteaudio.codec.tag.TagWriteOptions;
import io.github.yuroyami.kiteaudio.core.AudioFormat;
import io.github.yuroyami.kiteaudio.core.ChannelLayout;
import org.junit.Test;

/** What a Java caller writes: defaults left out, factories without Companion, and errors that can be caught. */
public class JavaCallerTest {

    private static final float[] SAMPLES = {0f, 0.25f, -0.5f, 0.125f};

    private static byte[] flac() throws AudioKodecException {
        return AudioKodec.INSTANCE.encode(SAMPLES, new AudioFormat(48_000, ChannelLayout.getSTEREO()), EncodeTarget.flac());
    }

    @Test
    public void defaultsCanBeLeftOut() throws AudioKodecException {
        byte[] file = flac();
        DecodedAudio audio = AudioKodec.INSTANCE.decode(file);
        assertArrayEquals(SAMPLES, audio.getSamples(), 0f);
        assertEquals(2, AudioKodec.INSTANCE.probe(file).getFormat().getChannels());

        DecodeOptions tolerant = new DecodeOptions(true);
        assertTrue(tolerant.getTolerant());
        assertTrue(DecodeOptions.getDEFAULT().copy(true, true).getReuseBuffers());
        assertEquals(3, new TagWriteOptions(3).getId3Version());
        try (AudioDecoder decoder = AudioKodec.INSTANCE.open(file, tolerant)) {
            assertEquals(1, decoder.seek(1));
            assertEquals(1, decoder.nextFrame().getFrameCount());
        }

        LoudnessMeter meter = new LoudnessMeter(48_000, 2);
        meter.add(SAMPLES);
        assertArrayEquals(new int[] {0, 8192, -16384, 4096}, Pcm.INSTANCE.intFromFloat(SAMPLES, 16));
        assertTrue(AudioKodec.INSTANCE.writeTags(file, TagBundle.getEMPTY()).length > 0);
    }

    @Test
    public void aBadFileIsCaughtByItsType() {
        try {
            AudioKodec.INSTANCE.decode(new byte[] {'f', 'L', 'a', 'C', 0, 0});
            fail("decoded a file that is only a signature");
        } catch (AudioKodecException e) {
            assertTrue(e.getMessage(), !e.getMessage().isEmpty());
        }
    }
}
