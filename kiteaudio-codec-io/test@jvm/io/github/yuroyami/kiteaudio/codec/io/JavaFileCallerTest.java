package io.github.yuroyami.kiteaudio.codec.io;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.github.yuroyami.kiteaudio.codec.AudioKodec;
import io.github.yuroyami.kiteaudio.codec.AudioSink;
import io.github.yuroyami.kiteaudio.codec.DecodedAudio;
import io.github.yuroyami.kiteaudio.codec.EncodeTarget;
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import kotlinx.io.files.PathsKt;
import org.junit.Assume;
import org.junit.Test;

/** A Java caller can catch what a file throws while audio is written to it. */
public class JavaFileCallerTest {

    private static DecodedAudio audio() throws Exception {
        return AudioKodec.INSTANCE.decode(AudioKodec.INSTANCE.encode(
            new float[2_000], new io.github.yuroyami.kiteaudio.core.AudioFormat(48_000, 1), EncodeTarget.wav()));
    }

    @Test
    public void aSinkThatCannotWriteIsCaughtByItsType() throws Exception {
        File directory = Files.createTempDirectory("java-caller").toFile();
        DecodedAudio audio = audio();
        AudioSink sink = AudioKodecIoKt.asAudioSink(PathsKt.Path(directory + "/absent/file.flac"));
        try {
            AudioKodec.INSTANCE.encode(audio, EncodeTarget.flac(), sink);
            fail("wrote into a directory that does not exist");
        } catch (IOException e) {
            assertNotNull(e);
        } finally {
            assertTrue(directory.delete());
        }
    }

    @Test
    public void aFullDiskThatShowsOnCloseIsReported() throws Exception {
        File full = new File("/dev/full");
        Assume.assumeTrue("/dev/full is only on Linux", full.exists());
        AudioSink sink = AudioKodecIoKt.asAudioSink(PathsKt.Path(full.getPath()));
        // Fewer than 64 KiB, so nothing reaches the file before the sink is closed.
        AudioKodec.INSTANCE.encode(audio(), EncodeTarget.wav(), sink);
        try {
            sink.close();
            throw new AssertionError("a full disk was not reported");
        } catch (Exception e) {
            // close() declares nothing, so Java can only catch it this way.
            assertTrue(String.valueOf(e), e instanceof IOException);
        }
    }

    @Test
    public void oneCallWritesAndTagsAFile() throws Exception {
        File file = File.createTempFile("java-caller", ".wav");
        try {
            AtomicAudioFileKt.encodeAudioAtomically(PathsKt.Path(file.getPath()), audio(), EncodeTarget.wav());
            AtomicAudioFileKt.writeTagsAtomically(PathsKt.Path(file.getPath()), TagBundle.getEMPTY());
            assertEquals(2_000, AudioKodec.INSTANCE.decode(Files.readAllBytes(file.toPath())).getFrames());
        } finally {
            assertTrue(file.delete());
        }
    }
}
