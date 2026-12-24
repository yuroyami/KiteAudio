package io.github.yuroyami.kiteaudio.core

import kotlin.jvm.JvmStatic

/**
 * One speaker position.
 *
 * The order of the entries is the canonical KiteAudio order, which is the
 * order WAV and SMPTE use. KiteAudio decoders remap to it before they emit
 * samples, so a caller never has to ask which codec put the center channel where.
 */
public enum class AudioChannel {
    FRONT_LEFT,
    FRONT_RIGHT,
    FRONT_CENTER,
    LOW_FREQUENCY,
    BACK_LEFT,
    BACK_RIGHT,
    FRONT_LEFT_OF_CENTER,
    FRONT_RIGHT_OF_CENTER,
    BACK_CENTER,
    SIDE_LEFT,
    SIDE_RIGHT,
    TOP_CENTER,
    TOP_FRONT_LEFT,
    TOP_FRONT_CENTER,
    TOP_FRONT_RIGHT,
    TOP_BACK_LEFT,
    TOP_BACK_CENTER,
    TOP_BACK_RIGHT,

    /** A channel whose position the file did not state. */
    UNKNOWN,
    ;

    /**
     * The bit this channel occupies in a WAV `dwChannelMask`, or 0 for
     * [UNKNOWN].
     */
    public val waveMaskBit: Int
        get() = if (this == UNKNOWN) 0 else 1 shl ordinal
}

/**
 * The speaker positions of a stream, in the order the samples are interleaved.
 *
 * Two layouts with the same channels in a different order are different
 * layouts. That distinction is what makes channel remapping checkable.
 */
public class ChannelLayout private constructor(
    channels: List<AudioChannel>,
) {
    /** Positions in interleaving order. */
    public val channels: List<AudioChannel> = channels.toList()

    /** Number of channels. */
    public val count: Int get() = channels.size

    /** True when no position is [AudioChannel.UNKNOWN]. */
    public val isPositional: Boolean get() = channels.none { it == AudioChannel.UNKNOWN }

    /** The WAV `dwChannelMask` for this layout, or 0 when it is not positional. */
    public val waveMask: Int
        get() = if (!isPositional) 0 else channels.fold(0) { acc, c -> acc or c.waveMaskBit }

    override fun equals(other: Any?): Boolean = other is ChannelLayout && other.channels == channels

    override fun hashCode(): Int = channels.hashCode()

    override fun toString(): String = "ChannelLayout(${channels.joinToString(", ")})"

    public companion object {
        /** A layout with the given positions, in interleaving order. */
        @JvmStatic
        @Throws(IllegalArgumentException::class)
        public fun of(vararg channels: AudioChannel): ChannelLayout = of(channels.toList())

        /** A layout with the given positions, in interleaving order. */
        @JvmStatic
        @Throws(IllegalArgumentException::class)
        public fun of(channels: List<AudioChannel>): ChannelLayout {
            require(channels.isNotEmpty()) { "a channel layout must not be empty" }
            require(channels.size <= MAX_CHANNELS) {
                "a channel layout cannot exceed $MAX_CHANNELS channels, was ${channels.size}"
            }
            val known = channels.filter { it != AudioChannel.UNKNOWN }
            require(known.distinct().size == known.size) {
                "a positional channel may appear only once: $channels"
            }
            return ChannelLayout(channels)
        }

        /** [count] channels whose positions the file did not state. */
        @JvmStatic
        @Throws(IllegalArgumentException::class)
        public fun unknown(count: Int): ChannelLayout {
            require(count in 1..MAX_CHANNELS) {
                "channel count must be 1..$MAX_CHANNELS, was $count"
            }
            return ChannelLayout(List(count) { AudioChannel.UNKNOWN })
        }

        @JvmStatic
        public val MONO: ChannelLayout = of(AudioChannel.FRONT_CENTER)

        @JvmStatic
        public val STEREO: ChannelLayout = of(AudioChannel.FRONT_LEFT, AudioChannel.FRONT_RIGHT)

        @JvmStatic
        public val SURROUND_3_0: ChannelLayout = of(
            AudioChannel.FRONT_LEFT, AudioChannel.FRONT_RIGHT, AudioChannel.FRONT_CENTER,
        )

        @JvmStatic
        public val QUAD: ChannelLayout = of(
            AudioChannel.FRONT_LEFT, AudioChannel.FRONT_RIGHT,
            AudioChannel.BACK_LEFT, AudioChannel.BACK_RIGHT,
        )

        @JvmStatic
        public val SURROUND_5_0: ChannelLayout = of(
            AudioChannel.FRONT_LEFT, AudioChannel.FRONT_RIGHT, AudioChannel.FRONT_CENTER,
            AudioChannel.BACK_LEFT, AudioChannel.BACK_RIGHT,
        )

        @JvmStatic
        public val SURROUND_5_1: ChannelLayout = of(
            AudioChannel.FRONT_LEFT, AudioChannel.FRONT_RIGHT, AudioChannel.FRONT_CENTER,
            AudioChannel.LOW_FREQUENCY, AudioChannel.BACK_LEFT, AudioChannel.BACK_RIGHT,
        )

        @JvmStatic
        public val SURROUND_7_1: ChannelLayout = of(
            AudioChannel.FRONT_LEFT, AudioChannel.FRONT_RIGHT, AudioChannel.FRONT_CENTER,
            AudioChannel.LOW_FREQUENCY, AudioChannel.BACK_LEFT, AudioChannel.BACK_RIGHT,
            AudioChannel.SIDE_LEFT, AudioChannel.SIDE_RIGHT,
        )

        /**
         * The layout a file with [count] channels and no explicit mask is
         * assumed to have.
         *
         * This is the WAV default assignment, which the other KiteAudio
         * containers follow as well. Above eight channels there is no
         * convention, so the result is [unknown].
         */
        @JvmStatic
        @Throws(IllegalArgumentException::class)
        public fun canonical(count: Int): ChannelLayout = when (count) {
            1 -> MONO
            2 -> STEREO
            3 -> SURROUND_3_0
            4 -> QUAD
            5 -> SURROUND_5_0
            6 -> SURROUND_5_1
            8 -> SURROUND_7_1
            else -> unknown(count)
        }

        /**
         * The layout a WAV `dwChannelMask` describes.
         *
         * Bits are read from the low bit upwards, which is the order the
         * samples are interleaved in. When the mask names fewer channels than
         * [count], the rest are [AudioChannel.UNKNOWN]; when it names more,
         * the extra bits are ignored, because the channel count is what
         * decides how many samples a frame has.
         */
        @JvmStatic
        @Throws(IllegalArgumentException::class)
        public fun fromWaveMask(mask: Int, count: Int): ChannelLayout {
            require(count in 1..MAX_CHANNELS) {
                "channel count must be 1..$MAX_CHANNELS, was $count"
            }
            if (mask == 0) return canonical(count)
            val named = ArrayList<AudioChannel>(count)
            for (channel in AudioChannel.entries) {
                if (channel == AudioChannel.UNKNOWN) continue
                if (named.size == count) break
                if (mask and channel.waveMaskBit != 0) named.add(channel)
            }
            while (named.size < count) named.add(AudioChannel.UNKNOWN)
            return ChannelLayout(named)
        }

        private const val MAX_CHANNELS: Int = 4096
    }
}

/**
 * The shape of a PCM stream: how many samples per second, how many channels,
 * and which speaker each channel drives.
 *
 * This does not describe how the samples are stored. KiteAudio carries PCM as
 * Float32, whatever the source held.
 */
public class AudioFormat @Throws(IllegalArgumentException::class) public constructor(
    /** Samples per second per channel. */
    public val sampleRate: Int,
    /** Speaker positions, in interleaving order. */
    public val channelLayout: ChannelLayout,
) {
    /** Number of channels. */
    public val channels: Int get() = channelLayout.count

    /** A format with the [ChannelLayout.canonical] layout for [channels] channels. */
    @Throws(IllegalArgumentException::class)
    public constructor(sampleRate: Int, channels: Int) :
        this(sampleRate, ChannelLayout.canonical(channels))

    init {
        require(sampleRate > 0) { "sampleRate must be positive, was $sampleRate" }
        require(channels > 0) { "channels must be positive, was ${channelLayout.count}" }
    }

    /**
     * How long [frames] frames last, in microseconds.
     *
     * The result rounds down. A negative count, or a result that does not fit a Long,
     * throws [IllegalArgumentException].
     */
    @Throws(IllegalArgumentException::class)
    public fun framesToMicros(frames: Int): Long = framesToMicros(frames.toLong())

    /**
     * How long [frames] frames last, in microseconds.
     *
     * The result rounds down. A negative count, or a result that does not fit a Long,
     * throws [IllegalArgumentException].
     */
    @Throws(IllegalArgumentException::class)
    public fun framesToMicros(frames: Long): Long {
        require(frames >= 0) { "frame count must not be negative, got $frames" }
        // Whole seconds and the rest apart, so no product overflows.
        val whole = frames / sampleRate
        val rest = frames % sampleRate * MICROS_PER_SECOND / sampleRate
        require(whole <= (Long.MAX_VALUE - rest) / MICROS_PER_SECOND) {
            "$frames frames at $sampleRate Hz last more microseconds than a Long holds"
        }
        return whole * MICROS_PER_SECOND + rest
    }

    /**
     * How many frames a duration of [micros] microseconds holds.
     *
     * The result rounds down to a whole frame. A negative duration, or a result that does
     * not fit a Long, throws [IllegalArgumentException].
     */
    @Throws(IllegalArgumentException::class)
    public fun microsToFrames(micros: Long): Long {
        require(micros >= 0) { "duration must not be negative, got $micros microseconds" }
        // Whole seconds and the rest apart, so no product overflows.
        val whole = micros / MICROS_PER_SECOND
        val rest = micros % MICROS_PER_SECOND * sampleRate / MICROS_PER_SECOND
        require(whole <= (Long.MAX_VALUE - rest) / sampleRate) {
            "$micros microseconds at $sampleRate Hz hold more frames than a Long holds"
        }
        return whole * sampleRate + rest
    }

    override fun equals(other: Any?): Boolean =
        other is AudioFormat && other.sampleRate == sampleRate && other.channelLayout == channelLayout

    override fun hashCode(): Int = sampleRate * 31 + channelLayout.hashCode()

    override fun toString(): String = "AudioFormat(${sampleRate}Hz, $channelLayout)"
}

private const val MICROS_PER_SECOND: Long = 1_000_000L
