package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.opus.OpusDecoder
import io.github.yuroyami.kiteaudio.codec.internal.opus.OpusEncoder
import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi
import kotlin.jvm.JvmOverloads

/**
 * Encodes Float32 PCM at 48 kHz into single Opus packets, with one frame in each packet and no container.
 *
 * Use it to send sound over a network in real time. To write an Ogg Opus file, use [AudioKodec.encode] with
 * [EncodeTarget.opus].
 *
 * The encoder uses the CELT mode of Opus at full bandwidth. One instance holds the state of one stream. It is
 * not thread safe.
 *
 * ```kotlin
 * val encoder = OpusPacketEncoder()
 * val packet = ByteArray(OpusPacketEncoder.MAX_PACKET_BYTES)
 * val length = encoder.encode(frame, 0, packet)   // frame holds 960 samples
 * ```
 *
 * @param channels the channels in a frame, 1 or 2.
 * @param bitrate the target bit rate in bits per second, from 6,000 to 510,000. With 2.5 ms frames and
 * [vbr] false the least is 8,000, because a smaller packet has no room for sound.
 * @param frameSamples the samples per channel in one frame: 120, 240, 480 or 960 (2.5, 5, 10 or 20 ms).
 * @param complexity the analysis effort, from 0 (the least processor time) to 10 (the best quality).
 * @param vbr true lets the packet size follow the signal, with [bitrate] as the average. False gives every
 * packet the same size.
 * @throws IllegalArgumentException when a value is outside its range.
 */
@ExperimentalKiteAudioApi
public class OpusPacketEncoder @Throws(IllegalArgumentException::class) @JvmOverloads public constructor(
    channels: Int = 1,
    bitrate: Int = 32_000,
    frameSamples: Int = 960,
    complexity: Int = 10,
    vbr: Boolean = true,
) {
    /** The channels in a frame, 1 or 2. */
    public val channels: Int = channels

    /** The samples per channel in one frame. */
    public val frameSamples: Int = frameSamples

    private val encoder: OpusEncoder

    init {
        require(channels == 1 || channels == 2) { "an Opus packet codes 1 or 2 channels, not $channels" }
        require(bitrate in 6_000..510_000) { "the Opus bit rate is 6000 to 510000 bit/s, not $bitrate" }
        require(frameSamples == 120 || frameSamples == 240 || frameSamples == 480 || frameSamples == 960) {
            "an Opus frame is 120, 240, 480 or 960 samples here, not $frameSamples"
        }
        require(vbr || frameSamples != 120 || bitrate >= 8_000) {
            "a constant $bitrate bit/s leaves no room for sound in a packet of 120 samples. The least is 8000 bit/s"
        }
        require(complexity in 0..10) { "the Opus complexity is 0 to 10, not $complexity" }
        encoder = OpusEncoder(
            channels, bitrate, vbr, frameSamples, complexity = complexity, maxPacketBytes = MAX_PACKET_BYTES,
        )
    }

    /**
     * Encodes one frame from [pcm] into [out]. Returns the packet length in bytes.
     *
     * The frame starts at [pcmOffset] and holds [frameSamples] samples per channel. The samples are interleaved
     * and in the range -1 to 1. The packet starts at index 0 of [out], which must hold [MAX_PACKET_BYTES] bytes.
     *
     * @throws IllegalArgumentException when [pcm] holds less than one frame after [pcmOffset], or [out] is too
     * small.
     */
    @Throws(AudioKodecException::class, IllegalArgumentException::class)
    public fun encode(pcm: FloatArray, pcmOffset: Int, out: ByteArray): Int {
        require(pcmOffset >= 0 && pcm.size - pcmOffset >= frameSamples * channels) {
            "a frame is ${frameSamples * channels} samples, and pcm holds ${pcm.size - pcmOffset} after the offset"
        }
        require(out.size >= MAX_PACKET_BYTES) { "out must hold $MAX_PACKET_BYTES bytes, not ${out.size}" }
        return encoder.encode(pcm, pcmOffset, out)
    }

    public companion object {
        /** The largest packet that [encode] writes, in bytes. */
        public const val MAX_PACKET_BYTES: Int = 1275
    }
}

/**
 * Decodes single Opus packets into Float32 PCM, and hides lost packets.
 *
 * It decodes every Opus mode, not only the packets of [OpusPacketEncoder]. One instance holds the state of one
 * stream. It is not thread safe.
 *
 * Call [decode] for each packet that arrives, in order. Call [conceal] in place of each packet that is lost.
 * When the packet after a lost one has arrived, [recover] can do better, if the sender puts a copy of each
 * speech frame into the next packet.
 *
 * @param sampleRate the output sample rate: 8,000, 12,000, 16,000, 24,000 or 48,000.
 * @param channels the output channels, 1 or 2.
 * @throws IllegalArgumentException when a value is outside its range.
 */
@ExperimentalKiteAudioApi
public class OpusPacketDecoder @Throws(IllegalArgumentException::class) @JvmOverloads public constructor(sampleRate: Int = 48_000, channels: Int = 1) {
    private val channels: Int = channels
    private val decoder = OpusDecoder(sampleRate, channels)

    /**
     * Decodes one packet into [pcm]. Returns the samples per channel.
     *
     * The packet is the [length] bytes of [packet] that start at [offset]. The samples are interleaved and start
     * at index 0 of [pcm]. A packet holds at most 120 ms of sound, and a packet of [OpusPacketEncoder] holds
     * one frame.
     *
     * A packet of 1 byte holds no sound. The Opus format uses such a packet for a frame that was not sent, and
     * this function refuses it. Call [conceal] in its place.
     *
     * @throws IllegalArgumentException when [length] is less than 2, the range is outside [packet], or [pcm] is
     * too small for the packet.
     * @throws CorruptStreamException when the packet breaks the rules of the Opus format.
     */
    @Throws(AudioKodecException::class, IllegalArgumentException::class)
    public fun decode(packet: ByteArray, offset: Int, length: Int, pcm: FloatArray): Int {
        requirePacket(packet, offset, length)
        return decoder.decode(packet, offset, length, pcm, pcm.size / channels, decodeFec = false)
    }

    /**
     * Fills [pcm] with [frameSamples] samples that hide one lost packet. Returns [frameSamples].
     *
     * The decoder continues the last sound that it decoded and fades it out. Before the first packet, the
     * result is silence. [frameSamples] counts samples per channel and is a multiple of 2.5 ms.
     *
     * @throws IllegalArgumentException when [frameSamples] is not a multiple of 2.5 ms, or [pcm] is too small.
     */
    @Throws(AudioKodecException::class, IllegalArgumentException::class)
    public fun conceal(frameSamples: Int, pcm: FloatArray): Int {
        requireRoom(frameSamples, pcm)
        return decoder.decode(null, 0, 0, pcm, frameSamples, decodeFec = false)
    }

    /**
     * Rebuilds the lost sound before [nextPacket] from the copy that [nextPacket] carries. Returns [frameSamples].
     *
     * Senders of speech can put a copy of each frame, at a low bit rate, into the next packet. Opus calls this
     * in-band forward error correction. libopus and WebRTC can do it. [OpusPacketEncoder] cannot. When
     * [nextPacket] carries no copy, this function hides the loss as [conceal] does.
     *
     * Call it in place of [conceal], after the packet that follows the loss has arrived. Then give that packet to
     * [decode] as usual.
     *
     * The next packet is the [length] bytes of [nextPacket] that start at [offset]. [frameSamples] counts the
     * lost samples per channel, and is a multiple of 2.5 ms. The copy covers one frame directly before
     * [nextPacket]. When more was lost, the part before that frame is concealed.
     *
     * @throws IllegalArgumentException when [length] is less than 2, the range is outside [nextPacket],
     * [frameSamples] is not a multiple of 2.5 ms, or [pcm] is too small.
     * @throws CorruptStreamException when the packet breaks the rules of the Opus format.
     */
    @Throws(AudioKodecException::class, IllegalArgumentException::class)
    public fun recover(nextPacket: ByteArray, offset: Int, length: Int, frameSamples: Int, pcm: FloatArray): Int {
        requirePacket(nextPacket, offset, length)
        requireRoom(frameSamples, pcm)
        return decoder.decode(nextPacket, offset, length, pcm, frameSamples, decodeFec = true)
    }

    private fun requirePacket(packet: ByteArray, offset: Int, length: Int) {
        require(length >= 2) { "a packet of $length bytes holds no sound. Call conceal() for a lost packet" }
        require(offset >= 0 && length <= packet.size - offset) {
            "$length bytes at $offset are outside a packet array of ${packet.size} bytes"
        }
    }

    private fun requireRoom(frameSamples: Int, pcm: FloatArray) {
        require(frameSamples > 0 && pcm.size / channels >= frameSamples) {
            "pcm holds ${pcm.size} samples, too few for $frameSamples per channel"
        }
    }

    /** Forgets the stream. Call it before the first packet of a new stream. */
    public fun reset() {
        decoder.reset()
    }
}
