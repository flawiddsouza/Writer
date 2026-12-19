package com.flawiddsouza.writer.attachments

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// The size a video re-encode writes (design.md in the quick-note repository, Videos): within 4K,
// never enlarged, and even, one pixel smaller where odd, as Quick Note's video.js planVideo makes it.
class VideoSizesTest {
    private fun encoded(width: Int, height: Int) = VideoPrep.sizes(width, height).let { it.encodeWidth to it.encodeHeight }

    @Test
    fun anOddSideLosesOnePixel() {
        assertEquals(642 to 362, encoded(643, 363))
        assertEquals(1078 to 1920, encoded(1079, 1920))
        assertEquals(1920 to 1080, encoded(1920, 1080))
        // the size as displayed, which the copy decision uses, stays as it is
        assertEquals(643, VideoPrep.sizes(643, 363).width)
        assertEquals(1.0, VideoPrep.sizes(643, 363).scale, 0.0)
    }

    @Test
    fun aLargerVideoFitsIn4K() {
        assertEquals(3840 to 2160, encoded(7680, 4320))
        assertEquals(2160 to 3840, encoded(4320, 7680))
        // a short side worked out from the long one would round up to 1502, and the long side
        // from that short side to 4099, past 4096
        assertEquals(4096 to 1502, encoded(8192, 3002))
    }

    @Test
    fun neverPassesALimitNorEnlarges() {
        for (width in 2..9000 step 37) {
            for (height in listOf(2, 3, 361, 1079, 1501, 2159, 2161, 3001, 3002, 4095, 4097, 4321, 8191)) {
                val (w, h) = encoded(width, height)
                val what = "$width x $height became $w x $h"
                assertTrue(what, w % 2 == 0 && h % 2 == 0)
                assertTrue(what, minOf(w, h) <= 2160 && maxOf(w, h) <= 4096)
                assertTrue(what, w <= width && h <= height)
            }
        }
    }
}
