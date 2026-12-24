package io.github.yuroyami.kiteaudio.codec.internal.vorbis

import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.internal.bits.BitWriterLsb
import kotlin.math.exp

/**
 * The encoder's fixed configuration: its codebooks, floors, residues,
 * channel coupling and modes, and the three header packets that describe
 * them to a decoder.
 *
 * Vorbis leaves all of this to the encoder and ships it in the setup header,
 * so none of it has to match any other encoder. The design is deliberately
 * plain:
 *
 * - Two modes, one per block size, each with its own mapping, floor and
 *   residue, because a floor's points and a residue's extent are measured in
 *   bins of one block size.
 * - Floor 1 with points spread evenly on the Bark scale, coded with one book.
 * - Residue type 2 for stereo, so the coupled pair shares a classification,
 *   and type 1 otherwise. Nine classes by the largest value in a partition,
 *   from all zero up to a three-pass cascade.
 * - Square polar coupling of each left and right pair, which is lossless on
 *   the integers the residue codes.
 *
 * The residue's codeword lengths were counted, see [VorbisEncodeTables]. The
 * floor's come from a simple falling distribution. Lengths that fit the
 * material badly cost some size and nothing in correctness, since the decoder
 * reads whatever lengths the header gives.
 */
internal class VorbisEncoderSetup(
    val channels: Int,
    val sampleRate: Int,
) {
    val shortBlock: Int = if (sampleRate > 50_000) 512 else 256
    val longBlock: Int = if (sampleRate > 50_000) 4096 else 2048

    val books: List<VorbisEncodeBook>

    /** The book every floor correction is coded with. */
    val floorBook: VorbisEncodeBook

    val shortFloor = VorbisFloorEncoder(shortBlock / 2, sampleRate, interiorPoints = 15, classDimensions = 1, minimumSpacing = 1)
    val longFloor = VorbisFloorEncoder(longBlock / 2, sampleRate, interiorPoints = 20, classDimensions = 2, minimumSpacing = 2)

    val residueType: Int = if (channels == 2) 2 else 1

    val shortResidue: VorbisResidueEncoder
    val longResidue: VorbisResidueEncoder

    /** Pairs of channels coupled as magnitude and angle, in the stream's channel order. */
    val couplings: List<Pair<Int, Int>> = couplingsFor(channels)

    init {
        val list = ArrayList<VorbisEncodeBook>()
        floorBook = VorbisEncodeBook.scalar(DoubleArray(VorbisFloorEncoder.RANGE) { floorWeight(it) })
        list.add(floorBook)

        val tables = if (residueType == 2) VorbisEncodeTables.INTERLEAVED else VorbisEncodeTables.SEPARATE
        val classbook = list.size
        list.add(VorbisEncodeBook.scalar(tables.classWords, dimensions = CLASS_WORD_PARTITIONS))
        val lengths = tables.books.iterator()
        val classes = Array(CLASSES.size) { index ->
            val shape = CLASSES[index]
            val passes = IntArray(shape.passes.size) { pass ->
                val lattice = shape.passes[pass]
                list.add(VorbisEncodeBook.lattice(lattice.dimensions, lattice.half, lattice.delta, lengths.next()))
                list.size - 1
            }
            VorbisResidueEncoder.ResidueClass(shape.maximum, passes)
        }
        books = list

        val partition = if (residueType == 2) 16 else 8
        fun residueFor(block: Int): VorbisResidueEncoder {
            val size = if (residueType == 2) block / 2 * channels else block / 2
            return VorbisResidueEncoder(residueType, 0, size - size % partition, partition, classes, classbook, list)
        }
        shortResidue = residueFor(shortBlock)
        longResidue = residueFor(longBlock)
    }

    fun identificationHeader(): ByteArray {
        val writer = BitWriterLsb(64)
        writeSignature(writer, 1)
        writer.writeBits(0, 32)
        writer.writeBits(channels, 8)
        writer.writeBits(sampleRate, 32)
        writer.writeBits(0, 32) // no stated maximum,
        writer.writeBits(0, 32) // nominal
        writer.writeBits(0, 32) // or minimum bitrate
        writer.writeBits(shortBlock.countTrailingZeroBits(), 4)
        writer.writeBits(longBlock.countTrailingZeroBits(), 4)
        writer.writeBits(1, 1)
        return writer.toByteArray()
    }

    fun setupHeader(): ByteArray {
        val writer = BitWriterLsb(16 * 1024)
        writeSignature(writer, 5)
        writer.writeBits(books.size - 1, 8)
        for (book in books) book.writeHeader(writer)
        writer.writeBits(0, 6) // one time domain transform,
        writer.writeBits(0, 16) // of the only type there is

        writer.writeBits(2 - 1, 6)
        for (floor in listOf(shortFloor, longFloor)) {
            writer.writeBits(1, 16)
            floor.writeHeader(writer, book = 0)
        }

        writer.writeBits(2 - 1, 6)
        for (residue in listOf(shortResidue, longResidue)) {
            writer.writeBits(residue.type, 16)
            residue.writeHeader(writer)
        }

        // Two mappings, the same apart from which floor and residue they use.
        writer.writeBits(2 - 1, 6)
        for (index in 0 until 2) {
            writer.writeBits(0, 16)
            writer.writeBits(0, 1) // one submap
            if (couplings.isEmpty()) {
                writer.writeBits(0, 1)
            } else {
                writer.writeBits(1, 1)
                writer.writeBits(couplings.size - 1, 8)
                val bits = VorbisCodebook.ilog(channels - 1)
                for ((magnitude, angle) in couplings) {
                    writer.writeBits(magnitude, bits)
                    writer.writeBits(angle, bits)
                }
            }
            writer.writeBits(0, 2)
            writer.writeBits(0, 8)
            writer.writeBits(index, 8)
            writer.writeBits(index, 8)
        }

        writer.writeBits(2 - 1, 6)
        for (index in 0 until 2) {
            writer.writeBits(index, 1)
            writer.writeBits(0, 16)
            writer.writeBits(0, 16)
            writer.writeBits(index, 8)
        }
        writer.writeBits(1, 1)
        return writer.toByteArray()
    }

    /**
     * The decoder's reading of this setup, which the encoder draws its
     * windows and floor curves from, so that what it assumes the decoder will
     * do is what the decoder does.
     */
    val decoderConfig: VorbisConfig by lazy {
        val identification = VorbisConfig.parseIdentification(identificationHeader(), DecodeOptions.DEFAULT, 0)
        VorbisConfig.parseSetup(setupHeader(), identification, DecodeOptions.DEFAULT, 0)
    }

    private fun writeSignature(writer: BitWriterLsb, type: Int) {
        writer.writeBits(type, 8)
        for (character in "vorbis") writer.writeBits(character.code, 8)
    }

    companion object {
        /** The largest residue magnitude the classes can code. */
        const val MAX_RESIDUE = 8 * 289 + 8 * 17 + 8

        /** How many partitions one codeword of the classification book describes. */
        private const val CLASS_WORD_PARTITIONS = 3

        /** One pass over a partition: a lattice of [dimensions] axes from `-half * delta` to `half * delta`. */
        private class Lattice(val dimensions: Int, val half: Int, val delta: Int)

        private class ClassShape(val maximum: Int, vararg val passes: Lattice)

        /**
         * The residue classes, by the largest value each codes. The passes of
         * a cascade are coarsest first, and each finer one covers half a step
         * of the one before it.
         */
        private val CLASSES = listOf(
            ClassShape(0),
            ClassShape(1, Lattice(4, 1, 1)),
            ClassShape(2, Lattice(2, 2, 1)),
            ClassShape(4, Lattice(2, 4, 1)),
            ClassShape(8, Lattice(2, 8, 1)),
            ClassShape(4 * 5 + 2, Lattice(2, 4, 5), Lattice(2, 2, 1)),
            ClassShape(8 * 7 + 3, Lattice(2, 8, 7), Lattice(2, 3, 1)),
            ClassShape(8 * 17 + 8, Lattice(2, 8, 17), Lattice(2, 8, 1)),
            ClassShape(MAX_RESIDUE, Lattice(1, 8, 289), Lattice(2, 8, 17), Lattice(2, 8, 1)),
        )

        /**
         * Floor corrections: zero, a point left on its predicted line, is the
         * most common, then corrections falling slowly with size. The first
         * few, [VorbisFloorEncoder.TOLERANCE] steps either way, hardly happen,
         * because the fit leaves a point that close on the line.
         */
        private fun floorWeight(value: Int): Double = when {
            value == 0 -> 0.67
            value <= 2 * VorbisFloorEncoder.TOLERANCE -> 0.0002
            else -> 0.065 * exp(-(value - 2 * VorbisFloorEncoder.TOLERANCE - 1) / 4.4) + 0.0002
        }

        /** The coupled pairs for each channel count, in Vorbis channel order. */
        fun couplingsFor(channels: Int): List<Pair<Int, Int>> = when (channels) {
            2 -> listOf(0 to 1)
            3 -> listOf(0 to 2)
            4 -> listOf(0 to 1, 2 to 3)
            5, 6, 7 -> listOf(0 to 2, 3 to 4)
            8 -> listOf(0 to 2, 3 to 4, 5 to 6)
            else -> emptyList()
        }
    }
}
