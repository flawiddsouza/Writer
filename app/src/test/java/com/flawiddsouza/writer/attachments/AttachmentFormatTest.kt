package com.flawiddsouza.writer.attachments

import com.flawiddsouza.writer.attachments.AttachmentFormat.FormatError
import com.flawiddsouza.writer.sync.QuickNoteCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

// The test vectors and rules of docs/attachments/format.md in the quick-note repository, as every
// client's tests reproduce them, byte for byte in both directions.
class AttachmentFormatTest {
    private val imageKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val imageId = "7dcb09b177f7686afe57b0b539668943"
    private val webp = Base64.getDecoder().decode("UklGRkAAAABXRUJQVlA4IDQAAADwAQCdASoBAAEAAQAcJaACdLoB+AAETAAA/vW4f/6aR40jxpHxcP/ugT90CfugT/3NoAAA")
    private val imagePart = QuickNoteCrypto.fromHex("01a0a1a2a3a4a5a6a7a8a9aaabe632070f31b272da405fa5ba6a1ba7bb5fdb3c72e2956e4eeb6742f217894f30fe542f9ac6453b497da635b55b33c5bf071b46483595582e170e337e907085b044bd85f2318fe5e0f5e2fe1893eb6cb8b9b1aa5cc5c5d57aee8bcb22ce64d7d302a7ed3af2de70751fe472597e28a2d5e9f061aeac2427096adeb09c6f70067f2bb6dbde")

    private val videoKey = "ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8"
    private val videoId = "aafc9e5efc686f5dd8e8cc7dc5b7d367"
    private val videoHead = QuickNoteCrypto.fromHex("02b0b1b2b3b4b5b6e04e909e7b7f03c0905d36c92753b7307a8b823b4aaca7540ce2b9fd81a9c402fca387cb8bad6fb6aa112d055558a080113fcea34d9f026de6f3c51fded799fbdfee9c20b41fa594cdc2f0bb12d9fa994ae472480ebe4135293649844cf52c824c6af5d2a2d4dce221a1b1f8ee864f46c4cff5756c781e1373dc0795e7845120112e59acea7dc8daf7b32ac7e0b9b4f39c75f53955461cf11d2d3fefe5d3c5d309865d541c051d9d836518ebce959c8527d08d2d4af99eefe252c704f6c44bbb2ce8e107c9e0ed9aa9ee1d31f38929dd1b16539e2340f0f9065c24071d6c2df9a0b5683a874e9f870fb9")
    private val videoPart1 = QuickNoteCrypto.fromHex("224bab699da89c87e3ca472187680fb5ba8094f90fac5d3e72faed01c71c721b747ddc202aab70c699de8f3974f696d7b2701043be9e4b48f94e")
    private val videoText = "not a real video, only for the cipher test"
    private val videoHeader = AttachmentFormat.VideoHeader("avc1.42E01E", 1, 1, 1000, 42, AttachmentFormat.PictureHeader("image/webp", 1, 1))

    private fun bytes(text: String) = text.toByteArray(Charsets.UTF_8)

    private fun assertFormatError(contains: String? = null, block: () -> Unit) {
        try {
            block()
            fail("expected a FormatError")
        } catch (e: FormatError) {
            if (contains != null) {
                assertTrue("\"${e.message}\" should contain \"$contains\"", e.message!!.contains(contains))
            }
        }
    }

    // ---------- test vectors

    @Test
    fun reproducesBothIds() {
        assertEquals(imageId, AttachmentFormat.attachmentId(imageKey))
        assertEquals(videoId, AttachmentFormat.attachmentId(videoKey))
        assertArrayEquals(ByteArray(32) { it.toByte() }, AttachmentFormat.keyBytes(imageKey))
        assertArrayEquals(ByteArray(32) { (it + 32).toByte() }, AttachmentFormat.keyBytes(videoKey))
    }

    @Test
    fun opensTheImageVector() {
        assertEquals(145, imagePart.size)
        assertEquals(72, webp.size)
        val head = AttachmentFormat.openPart0(imageKey, imagePart) as AttachmentFormat.ImageHead
        assertEquals(1, head.parts)
        assertEquals(AttachmentFormat.PictureHeader("image/webp", 1, 1), head.header)
        assertArrayEquals(webp, head.file)
    }

    @Test
    fun sealsTheImageVectorByteForByte() {
        val nonce = ByteArray(12) { (0xa0 + it).toByte() }
        assertArrayEquals(imagePart, AttachmentFormat.sealImage(imageKey, AttachmentFormat.PictureHeader("image/webp", 1, 1), webp, nonce))
        assertEquals("{\"type\":\"image/webp\",\"width\":1,\"height\":1}", AttachmentFormat.PictureHeader("image/webp", 1, 1).toJson())
    }

    @Test
    fun opensTheVideoVectorAndRefusesPart1UnderTheWrongLastFlag() {
        assertEquals(242, videoHead.size)
        assertEquals(58, videoPart1.size)
        val head = AttachmentFormat.openPart0(videoKey, videoHead) as AttachmentFormat.VideoHead
        assertEquals(videoHeader, head.header)
        assertEquals(2, head.parts)
        assertArrayEquals(webp, head.poster)
        assertEquals(videoText, String(AttachmentFormat.openDataPart(videoKey, head, 1, videoPart1), Charsets.UTF_8))

        // a size of 2,097,153 makes part 1 not the last, so it is opened with the flag 0x00
        val notLast = AttachmentFormat.VideoHead(head.header.copy(size = 2097153), head.poster, head.prefix)
        assertFormatError("decrypt") { AttachmentFormat.openDataPart(videoKey, notLast, 1, videoPart1) }
        assertFormatError("No such part") { AttachmentFormat.openDataPart(videoKey, head, 2, videoPart1) }
        // under the other key, or swapped into the head's place
        assertFormatError("decrypt") { AttachmentFormat.openPart0(imageKey, videoHead) }
        assertFormatError() { AttachmentFormat.openPart0(videoKey, videoPart1) }
    }

    @Test
    fun sealsTheVideoVectorByteForByte() {
        val sealer = AttachmentFormat.VideoSealer(videoKey, ByteArray(7) { (0xb0 + it).toByte() })
        assertArrayEquals(videoPart1, sealer.sealData(1, true, bytes(videoText)))
        assertArrayEquals(videoHead, sealer.sealHead(videoHeader, webp))
        assertEquals(
            "{\"type\":\"video/mp4\",\"codecs\":\"avc1.42E01E\",\"width\":1,\"height\":1,\"durationMs\":1000,\"size\":42,\"poster\":{\"type\":\"image/webp\",\"width\":1,\"height\":1}}",
            videoHeader.toJson(),
        )
    }

    @Test
    fun countsPartsAsTheNTableSays() {
        assertEquals(1L, AttachmentFormat.dataPartCount(1))
        assertEquals(2L, AttachmentFormat.videoPartCount(1))
        assertEquals(1L, AttachmentFormat.dataPartCount(2097152))
        assertEquals(2L, AttachmentFormat.videoPartCount(2097152))
        assertEquals(2L, AttachmentFormat.dataPartCount(2097153))
        assertEquals(3L, AttachmentFormat.videoPartCount(2097153))
        assertEquals(2147483647L, AttachmentFormat.videoPartCount(AttachmentFormat.SIZE_MAX))
        // the last part holds from 1 to 2,097,152 bytes, never size mod 2,097,152
        assertEquals(2097152, AttachmentFormat.dataPartLength(2097152, 1))
        assertEquals(1, AttachmentFormat.dataPartLength(2097153, 2))
        assertEquals(2097152, AttachmentFormat.dataPartLength(2097153, 1))
    }

    @Test
    fun sealsAndOpensAMultiPartVideo() {
        val key = AttachmentFormat.newKey()
        val size = 2097152L + 5
        val mp4 = ByteArray(size.toInt()) { (it % 251).toByte() }
        val sealer = AttachmentFormat.VideoSealer(key)
        val part1 = sealer.sealData(1, false, mp4.copyOfRange(0, 2097152))
        val part2 = sealer.sealData(2, true, mp4.copyOfRange(2097152, size.toInt()))
        assertEquals(AttachmentFormat.PART_MAX, part1.size)
        val header = AttachmentFormat.VideoHeader("hvc1.1.6.L120.90, mp4a.40.2", 1920, 1080, 61000, size, AttachmentFormat.PictureHeader("image/webp", 1, 1))
        val head = AttachmentFormat.openPart0(key, sealer.sealHead(header, webp)) as AttachmentFormat.VideoHead
        assertArrayEquals(mp4.copyOfRange(0, 2097152), AttachmentFormat.openDataPart(key, head, 1, part1))
        assertArrayEquals(mp4.copyOfRange(2097152, size.toInt()), AttachmentFormat.openDataPart(key, head, 2, part2))
        // parts cannot be swapped
        assertFormatError("decrypt") { AttachmentFormat.openDataPart(key, head, 2, part1) }
        // a data part but the last must be full
        try {
            sealer.sealData(1, false, ByteArray(10))
            fail()
        } catch (e: IllegalArgumentException) {
        }
    }

    // ---------- reference lines

    private val line = "![a](att:$imageKey)"
    // format.md's S: L with a shape
    private val shaped = "![a](att:$imageKey \"1600x1200\")"

    @Test
    fun findsLinesAndUsesAsTheTableSays() {
        val cases = listOf(
            Triple(line, 1, true),
            Triple(shaped, 1, true),
            Triple(shaped.replace("1600x1200", "0x1200"), 0, true),
            Triple(shaped.replace("1600x1200", "123456x1"), 0, true),
            Triple(shaped.replace(" \"", "\""), 0, true),
            Triple("x\r\n$line\r\ny", 1, true),
            Triple("$line\rmore", 1, true),
            Triple("$line\r\r\n", 1, true),
            Triple(line.replace("Hh8)", "Hh9)"), 0, false),
            Triple(" $line", 0, true),
            Triple("see $line here", 0, true),
        )
        for ((text, shown, used) in cases) {
            // through the scan the editor draws and the lists swap
            assertEquals(text, shown, AttachmentFormat.referenceLines(text).size)
            assertEquals(text, used, AttachmentFormat.keysUsed(text).isNotEmpty())
        }
        assertEquals(imageKey, AttachmentFormat.lineKey(line))
        assertNull(AttachmentFormat.lineKey("$line "))
        // the key still parses with a shape, and the shape is read
        assertEquals(imageKey, AttachmentFormat.lineKey(shaped))
        assertEquals(AttachmentFormat.Shape(1600, 1200), AttachmentFormat.referenceLines("x\n$shaped").single().shape)
        assertNull(AttachmentFormat.referenceLines(line).single().shape)
        // five digits at most, without a leading zero
        assertEquals(AttachmentFormat.Shape(99999, 1), AttachmentFormat.referenceLines(shaped.replace("1600x1200", "99999x1")).single().shape)
        assertEquals(0, AttachmentFormat.referenceLines(shaped.replace("1600x1200", "01600x1200")).size)
        // everything that decides whether a line is an attachment: the editor's whole-line rules
        // and the lists' swap
        assertEquals("x\n[attachment]", AttachmentFormat.withoutKeys("x\n$shaped"))
        assertEquals(listOf(AttachmentFormat.attachmentId(imageKey)), AttachmentFormat.idsUsed(null, shaped))
    }

    // The shape of a picked file: its width and height, scaled down keeping its ratio when a side
    // passes five digits.
    @Test
    fun writesTheShapeOfAPickedFile() {
        assertEquals(AttachmentFormat.Shape(4000, 3000), AttachmentFormat.shapeOf(4000, 3000))
        assertEquals(AttachmentFormat.Shape(99999, 10000), AttachmentFormat.shapeOf(200000, 20000))
        assertEquals(AttachmentFormat.Shape(99999, 1), AttachmentFormat.shapeOf(300000, 1))
        assertNull(AttachmentFormat.shapeOf(0, 10))
        assertEquals("![clip](att:$imageKey \"1080x1920\")", Attach.line("clip.mp4", true, imageKey, AttachmentFormat.Shape(1080, 1920)))
        // every shape written is one the line rule reads back
        for ((w, h) in listOf(1 to 1, 99999 to 99999, 123456 to 7, 7 to 123456)) {
            val written = Attach.line("a.png", false, imageKey, AttachmentFormat.shapeOf(w, h))
            assertEquals(written, AttachmentFormat.shapeOf(w, h), AttachmentFormat.referenceLines(written).single().shape)
        }
    }

    // The box an attachment is drawn in: its own size, one pixel to one dp, shrunk to the editor's
    // width and at most 60% of the window high, keeping its shape, never enlarged.
    @Test
    fun fitsTheBoxToTheWidthAndTheHeightLimit() {
        assertEquals(1000 to 750, fitBox(1000, 1440, AttachmentFormat.Shape(1600, 1200), 1f))
        // a portrait video is held to the height, keeping its shape
        assertEquals(810 to 1440, fitBox(1000, 1440, AttachmentFormat.Shape(1080, 1920), 1f))
        // a small image is drawn at its own size in dp, not stretched to the width
        assertEquals(48 to 30, fitBox(1000, 1440, AttachmentFormat.Shape(16, 10), 3f))
        // past the width it shrinks to it
        assertEquals(1000 to 625, fitBox(1000, 1440, AttachmentFormat.Shape(400, 250), 3f))
    }

    // Which pictures stay decoded: those whose box reaches into the view or into one view height
    // above or below it. The rest keep their space and let go of their picture.
    @Test
    fun holdsThePicturesOnOrNearTheScreen() {
        // a view 2000 high scrolled to 10000 holds from 8000 to 14000
        val held = heldRange(10000, 2000, 1)
        assertEquals(8000..14000, held)
        // in view, and within a view height above and below
        assertTrue(reaches(10500, 11500, held))
        assertTrue(reaches(8200, 9000, held))
        assertTrue(reaches(13000, 13900, held))
        // only its edge reaches in
        assertTrue(reaches(7000, 8001, held))
        assertTrue(reaches(13999, 15000, held))
        // ends where the range starts, or starts where it ends: out
        assertFalse(reaches(7000, 8000, held))
        assertFalse(reaches(14000, 15000, held))
        assertFalse(reaches(0, 500, held))
        // at the top of the note the range runs above it, which holds nothing more
        assertEquals(-2000..4000, heldRange(0, 2000, 1))
        // no view heights around it: the view alone, as when Writer leaves the screen
        assertEquals(10000..12000, heldRange(10000, 2000, 0))
        assertFalse(reaches(9000, 10000, heldRange(10000, 2000, 0)))
    }

    // A note's start, read cut at a limit for a label: the last line, which may be a reference
    // line cut in half, goes before the keys are swapped out.
    @Test
    fun theStartOfACutTextShowsNoKey() {
        val text = ("![" + "a".repeat(100) + "](att:$imageKey)\n").repeat(8)
        for (limit in listOf(300, 500, 777, 1000)) {
            val start = AttachmentFormat.startOf(text.take(limit), limit)
            val shown = AttachmentFormat.snippet(start, 80)
            assertFalse("$limit: $shown", shown.contains("att:"))
            assertFalse("$limit: $shown", shown.contains(imageKey.substring(0, 6)))
        }
        // a text shorter than the limit was not cut
        assertEquals("a\nb", AttachmentFormat.startOf("a\nb", 10))
        // one long line cut inside a key
        assertEquals("see ", AttachmentFormat.startOf("see att:${imageKey.take(20)}", 28))
    }

    @Test
    fun findsReferenceLinesWhereKotlinLinesSplits() {
        // CRLF, a lone CR, a lone LF, then a lone CR followed by CRLF (an empty line between)
        val text = "a\r\n$line\r$line\n$line\r\r\n$line"
        assertEquals(listOf("a", line, line, line, "", line), text.lines())
        val l = line.length
        val found = AttachmentFormat.referenceLines(text)
        assertEquals(listOf(3, 4 + l, 5 + 2 * l, 8 + 3 * l), found.map { it.start })
        found.forEach { assertEquals(line, text.substring(it.start, it.end)) }
    }

    @Test
    fun listsTheIdsANoteUsesSortedWithoutRepeats() {
        assertEquals(listOf(videoId, imageId).sorted(), AttachmentFormat.idsUsed("title $line", "$line\n![b](att:$videoKey)"))
        assertEquals(emptyList<String>(), AttachmentFormat.idsUsed("", "no attachments"))
        assertEquals(listOf(imageId), AttachmentFormat.idsUsed(line, line))
    }

    @Test
    fun writesAltTextFromAFileName() {
        assertEquals("Holiday 1", AttachmentFormat.cleanAlt("Holiday [1].jpg"))
        assertEquals("image", AttachmentFormat.cleanAlt(".jpg"))
        assertEquals("video", AttachmentFormat.cleanAlt("", "video"))
        assertEquals(100, AttachmentFormat.cleanAlt("x".repeat(150)).length)
        // code points, not UTF-16 units
        val emoji = "\uD83D\uDE00".repeat(150)
        assertEquals(100, AttachmentFormat.cleanAlt(emoji).let { it.codePointCount(0, it.length) })
        assertEquals("![ab](att:$imageKey)", AttachmentFormat.referenceLine(" a\nb ", imageKey))
    }

    // Through the line Attach writes for a picked file, so the name is cleaned once: cleaning twice
    // would turn "my.photo.jpg" into "my".
    @Test
    fun attachWritesTheLineFromAFileNameCleanedOnce() {
        // format.md's example in the <alt> rule
        assertEquals("![Report v2.1 final](att:$imageKey \"1600x1200\")", Attach.line("Report v2.1 [final].png", false, imageKey, AttachmentFormat.Shape(1600, 1200)))
        assertEquals("![my.photo](att:$imageKey)", Attach.line("my.photo.jpg", false, imageKey, null))
        assertEquals("![clip.final](att:$imageKey)", Attach.line("clip.final.mp4", true, imageKey, null))
        assertEquals("![video](att:$imageKey)", Attach.line(null, true, imageKey, null))
        assertEquals("![image](att:$imageKey)", Attach.line(".jpg", false, imageKey, null))
    }

    @Test
    fun makesKeysThatAreCanonical() {
        repeat(50) {
            val key = AttachmentFormat.newKey()
            assertEquals(key, AttachmentFormat.lineKey(AttachmentFormat.referenceLine("a", key)))
            // format.md: an id is 32 lowercase hex characters
            assertTrue(Regex("[0-9a-f]{32}").matches(AttachmentFormat.attachmentId(key)))
        }
    }

    @Test
    fun neverShowsAKeyInASnippetOrSearchText() {
        val text = "${"a".repeat(290)}\n$line\ninline att:$imageKey end"
        val safe = AttachmentFormat.withoutKeys(text)!!
        assertFalse(safe.contains(imageKey.substring(0, 10)))
        assertTrue(safe.contains("[attachment]"))
        assertFalse(safe.take(300).contains("AAECAwQF"))
        assertEquals("x\r\n[attachment]\r\ny", AttachmentFormat.withoutKeys("x\r\n$line\r\ny"))
        assertTrue(AttachmentFormat.searchMatches("x\n$line", "ATTACHMENT"))
        assertFalse(AttachmentFormat.searchMatches("x\n$line", "AAECAwQF"))
        assertTrue(AttachmentFormat.searchMatches("Hello World", "world"))
    }

    // ---------- headers

    @Test
    fun refusesNumbersThatAreNotIntegersAndHeadersThatAreNotObjects() {
        val image = { extra: String -> AttachmentFormat.parseHeader(bytes("{\"type\":\"image/webp\",\"width\":1,\"height\":1$extra}")) }
        assertEquals(AttachmentFormat.PictureHeader("image/webp", 1, 1), AttachmentFormat.checkImageHeader(image("")))
        for (width in listOf("1.5", "1e3", "-1", "123456789012345678901234", "\"1\"", "[1]", "null")) {
            assertFormatError("size") {
                AttachmentFormat.checkImageHeader(image("").toMutableMap().apply { put("width", AttachmentFormat.parseHeader(bytes("{\"w\":$width}"))["w"]) })
            }
        }
        // unknown fields are skipped whatever they hold, so a later field never breaks this reader
        for (extra in listOf(",\"fps\":29.97", ",\"x\":-1", ",\"x\":123456789012345678901234", ",\"x\":{\"y\":[1.5]}", ",\"x\":null")) {
            AttachmentFormat.checkImageHeader(image(extra))
        }
        assertFormatError("UTF-8") { AttachmentFormat.parseHeader(byteArrayOf(0x7b, 0xff.toByte(), 0x7d)) }
        // an overlong encoding and a lone surrogate encoded in UTF-8 are not UTF-8 either
        assertFormatError("UTF-8") { AttachmentFormat.parseHeader(byteArrayOf(0x7b, 0x22, 0xc0.toByte(), 0xaf.toByte(), 0x22, 0x3a, 0x31, 0x7d)) }
        assertFormatError("UTF-8") { AttachmentFormat.parseHeader(byteArrayOf(0x7b, 0x22, 0xed.toByte(), 0xa0.toByte(), 0x80.toByte(), 0x22, 0x3a, 0x31, 0x7d)) }
        assertFormatError() { AttachmentFormat.parseHeader(bytes("\uFEFF{}")) }
        assertFormatError("object") { AttachmentFormat.parseHeader(bytes("[1]")) }
        assertFormatError() { AttachmentFormat.parseHeader(bytes("{\"a\":")) }
        assertFormatError() { AttachmentFormat.parseHeader(bytes("")) }
    }

    // A header holds up to 65,535 bytes, enough to nest tens of thousands deep, which overflows the
    // stack of a parser that recurses. That is a broken header, not a crash. The thread's stack is
    // small, so that the PC's parser overflows at these depths too.
    @Test
    fun refusesAHeaderNestedTooDeep() {
        val image = { extra: String -> AttachmentFormat.parseHeader(bytes("{\"type\":\"image/webp\",\"width\":1,\"height\":1,\"x\":$extra}")) }
        var failed: Throwable? = null
        Thread(null, {
            AttachmentFormat.checkImageHeader(image("[".repeat(100) + "]".repeat(100)))
            assertFormatError("deep") { image("[".repeat(30000) + "]".repeat(30000)) }
            assertFormatError("deep") { image("{\"y\":".repeat(10000) + "null" + "}".repeat(10000)) }
        }, "small stack", 256 * 1024).apply {
            setUncaughtExceptionHandler { _, e -> failed = e }
            start()
            join()
        }
        failed?.let { throw it }
        // many brackets side by side are not deep
        AttachmentFormat.checkImageHeader(image("[" + "{\"y\":[]},".repeat(3000) + "null]"))
        // a defined field nested deeper than it belongs is refused, not taken
        assertFormatError("Preview frame size") {
            AttachmentFormat.checkVideoHeader(AttachmentFormat.parseHeader(bytes(
                "{\"type\":\"video/mp4\",\"codecs\":\"avc1.42E01E\",\"width\":1,\"height\":1,\"durationMs\":1,\"size\":1," +
                    "\"poster\":{\"type\":\"image/webp\",\"width\":[1],\"height\":1}}"
            )))
        }
    }

    @Test
    fun checksImageAndPreviewFrameLimits() {
        assertFormatError("type") { AttachmentFormat.checkImageHeader(mapOf("type" to "image/png", "width" to 1L, "height" to 1L)) }
        assertFormatError("4,194,304") { AttachmentFormat.checkImageHeader(mapOf("type" to "image/webp", "width" to 2049L, "height" to 2048L)) }
        AttachmentFormat.checkImageHeader(mapOf("type" to "image/jpeg", "width" to 2048L, "height" to 2048L))
        assertFormatError("size") { AttachmentFormat.checkImageHeader(mapOf("type" to "image/webp", "width" to 16385L, "height" to 1L)) }
        assertFormatError("size") { AttachmentFormat.checkImageHeader(mapOf("type" to "image/webp", "width" to 0L, "height" to 1L)) }
    }

    @Test
    fun checksVideoSizesAndCodecs() {
        val header = AttachmentFormat.VideoHeader("hvc1.1.6.L120.90, mp4a.40.2", 2160, 3840, 1, 1, AttachmentFormat.PictureHeader("image/jpeg", 360, 640))
        fun check(header: AttachmentFormat.VideoHeader) = AttachmentFormat.checkVideoHeader(AttachmentFormat.parseHeader(bytes(header.toJson())))
        assertEquals(header, check(header))
        assertFormatError("4K") { check(header.copy(width = 2161)) }
        assertFormatError("4K") { check(header.copy(height = 4097)) }
        // a codecs string a reader does not know is not a broken header
        check(header.copy(codecs = "hvc1.1,mp4a.40.2"))
        assertFalse(AttachmentFormat.codecsKnown("hvc1.1,mp4a.40.2"))
        assertFalse(AttachmentFormat.codecsKnown("mp4a.40.2, hvc1.1"))
        assertFalse(AttachmentFormat.codecsKnown("hev1.1.6.L120.90"))
        assertTrue(AttachmentFormat.codecsKnown("avc1.640028, opus"))
        assertTrue(AttachmentFormat.codecsKnown("avc1.640028"))
        assertFalse(AttachmentFormat.codecsKnown("avc1.640028, mp4a.40.5"))
        assertFalse(AttachmentFormat.codecsKnown("avc1.640028, opus, opus"))
        val parsed = mapOf(
            "type" to "video/mp4", "codecs" to 7L, "width" to 1L, "height" to 1L, "durationMs" to 1L, "size" to 1L,
            "poster" to mapOf("type" to "image/webp", "width" to 1L, "height" to 1L),
        )
        assertFormatError("codecs") { AttachmentFormat.checkVideoHeader(parsed) }
        assertFormatError("file size") { AttachmentFormat.checkVideoHeader(parsed + ("codecs" to "avc1.4") + ("size" to AttachmentFormat.SIZE_MAX + 1)) }
        assertFormatError("duration") { AttachmentFormat.checkVideoHeader(parsed + ("codecs" to "avc1.4") + ("durationMs" to 9007199254740992L)) }
        assertFormatError("preview") { AttachmentFormat.checkVideoHeader(parsed + ("codecs" to "avc1.4") + ("poster" to listOf(1L))) }
    }

    @Test
    fun refusesAPictureThatDoesNotMatchItsHeader() {
        val key = AttachmentFormat.newKey()
        // a header saying 2x1 over a 1x1 WebP: opening checks the file against it
        val sealed = AttachmentFormat.sealImage(key, AttachmentFormat.PictureHeader("image/webp", 2, 1), webp)
        assertFormatError("match") { AttachmentFormat.openPart0(key, sealed) }
        assertFormatError("Part 0 size") { AttachmentFormat.openPart0(imageKey, imagePart.copyOf(30)) }
        val unknownLayout = imagePart.copyOf().also { it[0] = 3 }
        assertFormatError("layout") { AttachmentFormat.openPart0(imageKey, unknownLayout) }
    }

    @Test
    fun readsJpegAndWebpSizes() {
        assertEquals(AttachmentFormat.PictureHeader("image/webp", 1, 1), AttachmentFormat.readPictureSize(webp))
        // SOI, an APP0 segment, then SOF0 for 300 wide and 200 high
        val jpeg = byteArrayOf(
            0xff.toByte(), 0xd8.toByte(),
            0xff.toByte(), 0xe0.toByte(), 0, 4, 0, 0,
            0xff.toByte(), 0xc0.toByte(), 0, 11, 8, 0, 200.toByte(), 0x01, 0x2c, 1, 0, 0, 0,
        )
        assertEquals(AttachmentFormat.PictureHeader("image/jpeg", 300, 200), AttachmentFormat.readPictureSize(jpeg))
        assertNull(AttachmentFormat.readPictureSize(ByteArray(40)))
    }

    @Test
    fun fitsPicturesToThePixelLimit() {
        assertEquals(1080 to 2400, AttachmentFormat.fitPixels(1080, 2400))
        val (w, h) = AttachmentFormat.fitPixels(4000, 3000)
        assertTrue(w.toLong() * h <= AttachmentFormat.PIXEL_LIMIT)
        assertTrue(w.toLong() * h > AttachmentFormat.PIXEL_LIMIT * 0.99)
        assertEquals(640 to 360, AttachmentFormat.fitPicture(1920, 1080, 640))
        assertEquals(1 to 1, AttachmentFormat.fitPixels(1, 1))
    }

    // the pixel limit alone leaves a very long image with a side WebP cannot encode, and
    // format.md allows sides up to 16,384 only
    @Test
    fun fitsAVeryLongImageToTheSideLimit() {
        for ((width, height) in listOf(1 to 4194304, 4194304 to 1, 500 to 200000, 1080 to 30000, 16384 to 10)) {
            val (w, h) = AttachmentFormat.fitPixels(width, height)
            assertTrue("$width x $height became $w x $h", maxOf(w, h) <= 16383)
            assertTrue(w.toLong() * h <= AttachmentFormat.PIXEL_LIMIT)
            AttachmentFormat.checkImageHeader(AttachmentFormat.parseHeader(bytes(AttachmentFormat.PictureHeader("image/webp", w, h).toJson())))
        }
        // shrunk to the limit, not further
        assertTrue(AttachmentFormat.fitPixels(204788, 500).first >= 16382)
        assertEquals(16383 to 9, AttachmentFormat.fitPixels(16384, 10))
    }

    // design.md, Note lists and snippets: the swap comes before the cut
    @Test
    fun aSnippetCutInsideAReferenceLineShowsNoKey() {
        val text = "${"a".repeat(290)}\n$line\nmore"
        // a cut that falls inside the key
        val length = 291 + line.indexOf("att:") + 10
        val snippet = AttachmentFormat.snippet(text, length)
        assertEquals("${"a".repeat(290)}\n[attachment]\nmore".take(length), snippet)
        assertFalse(snippet.contains("att:"))
        assertFalse(snippet.contains(imageKey.substring(0, 6)))
        assertEquals("", AttachmentFormat.snippet(null, 300))
    }

    // A note list row shows the start of its note's text. It reads the same from the cut start as
    // from the whole text: the swap comes before the cut, and line breaks, which a row with a title
    // leaves out, don't count towards the cut.
    @Test
    fun aListRowsStartShowsWhatTheWholeTextWould() {
        fun joined(text: String) = text.replace("\n", "").replace("\r", "")
        val long = "word ".repeat(5000)
        val texts = listOf(
            // a brief first line, then a long paragraph
            "Shopping\n$long",
            // many short lines, then more
            "- a\r\n".repeat(400) + long,
            // blank lines first
            "\n".repeat(700) + long,
            // images first, each far longer than what stands for it
            "$line\n".repeat(40) + long,
            // a key inside a sentence, and one the cut would fall in
            "see att:$imageKey here\n" + "a".repeat(95) + " att:$imageKey " + long,
            "short\nnote",
            "",
        )
        for (text in texts) {
            for (length in listOf(1, 10, 100, 130, 1000)) {
                val start = AttachmentFormat.listStart(text, length)
                val whole = AttachmentFormat.withoutKeys(text)!!
                assertTrue("$length: a start of the whole text", whole.startsWith(start))
                // a row with a title shows the text without its line breaks
                assertEquals("$length", joined(whole).take(length), joined(start))
                assertFalse("$length: $start", start.contains(imageKey.substring(0, 6)))
            }
        }
        // the cut comes right after the last character counted
        assertEquals("a\nb", AttachmentFormat.listStart("a\nb\n", 2))
        // a text that holds fewer stays whole, line breaks at its end included
        assertEquals("a\nb\n", AttachmentFormat.listStart("a\nb\n", 1000))
        assertEquals("a", AttachmentFormat.listStart("a\nb\n", 1))
        assertEquals("", AttachmentFormat.listStart(null, 1000))
    }

    // the inserted lines end with a line break unless one already follows, as in Quick Note
    @Test
    fun insertsLinesOnTheirOwnLines() {
        fun insert(text: String, at: Int) = AttachmentFormat.linesInsert(text, at, at, listOf("A", "B")).text
        assertEquals("A\nB\n", insert("", 0))
        assertEquals("\nA\nB\n", insert("xy", 2))
        assertEquals("\nA\nB", insert("x\ny", 1))
        assertEquals("A\nB", insert("\ny", 0))
        assertEquals("\nA\nB\n", insert("xy", 1))
        assertEquals("A\nB\n", insert("x\ny", 2))
        // a selection is replaced
        assertEquals("A\nB", AttachmentFormat.linesInsert("x\nsel\ny", 2, 5, listOf("A", "B")).text)
    }

    // reading a file takes a moment, and text selected meanwhile is not deleted by its line
    @Test
    fun linesReplaceOnlyTheSelectionTheFilesWereAskedForWith() {
        assertEquals(2 to 5, AttachmentFormat.insertRange(2 to 5, 2 to 5))
        // selected from its end to its start
        assertEquals(2 to 5, AttachmentFormat.insertRange(5 to 2, 5 to 2))
        assertEquals("selected meanwhile", 5 to 5, AttachmentFormat.insertRange(2 to 5, 0 to 0))
        assertEquals("after rotation", 5 to 5, AttachmentFormat.insertRange(2 to 5, null))
        assertEquals("a cursor", 3 to 3, AttachmentFormat.insertRange(3 to 3, 3 to 3))
    }

    // what is typed next must not join the last line, which would turn its picture back into text
    @Test
    fun typingAfterInsertedLinesLeavesThemWhole() {
        for ((text, from, to) in listOf(Triple("", 0, 0), Triple("xy", 1, 1), Triple("xy", 2, 2), Triple("x\n\ny", 2, 2), Triple("x\ny", 1, 1), Triple("x\nsel\ny", 2, 5))) {
            val insert = AttachmentFormat.linesInsert(text, from, to, listOf(line, line))
            val typed = StringBuilder(text).replace(from, to, insert.text).insert(insert.cursor, "typed")
            assertEquals("\"$text\" at $from", 2, AttachmentFormat.referenceLines(typed).size)
        }
    }

    @Test
    fun judgesPartLengthsWithoutTheKey() {
        assertTrue(AttachmentFormat.partLengthFits(0, 1, 31))
        assertFalse(AttachmentFormat.partLengthFits(0, 1, 30))
        assertFalse(AttachmentFormat.partLengthFits(0, 1, 0))
        assertTrue(AttachmentFormat.partLengthFits(1, 3, AttachmentFormat.PART_MAX.toLong()))
        assertFalse(AttachmentFormat.partLengthFits(1, 3, AttachmentFormat.PART_MAX - 1L))
        assertTrue(AttachmentFormat.partLengthFits(2, 3, 17))
        assertFalse(AttachmentFormat.partLengthFits(2, 3, 16))
    }
}
