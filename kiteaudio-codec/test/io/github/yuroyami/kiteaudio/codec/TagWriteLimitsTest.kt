package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagWriteOptions
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TagWriteLimitsTest {
    @Test
    fun theByteArrayOverloadHonoursTheDecodeLimits() {
        val file = TagBytes.id3(4, TagBytes.frame("PRIV", ByteArray(200_000))) + TagBytes.mp3Audio
        val strict = DecodeOptions(maxAllocationBytes = 100_000)
        assertFailsWith<AllocationGuardException> { AudioKodec.readTags(file, strict) }
        assertFailsWith<AllocationGuardException> {
            AudioKodec.writeTags(file, TagBundle.EMPTY, TagWriteOptions.DEFAULT, strict)
        }
        assertFailsWith<AllocationGuardException> { AudioKodec.writeTags(file, TagBundle.EMPTY, decodeOptions = strict) }
        assertTrue(AudioKodec.writeTags(file, TagBundle.EMPTY).isNotEmpty())
    }
}
