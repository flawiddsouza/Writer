package com.flawiddsouza.writer.attachments

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

// A video cut off before its end is refused at attach (Attach.videoReadable), since making it would
// fail and leave its line unfinished.
class Mp4CutOffTest {
    private val folder = scratchDir()

    @After
    fun tearDown() {
        folder.deleteRecursively()
    }

    private fun box(type: String, body: Int) = ByteBuffer.allocate(8 + body).putInt(8 + body).put(type.toByteArray()).array()
    private fun longBox(type: String, body: Int) = ByteBuffer.allocate(16 + body).putInt(1).put(type.toByteArray()).putLong(16L + body).array()
    private fun cutOff(bytes: ByteArray) = File(folder, "file").apply { writeBytes(bytes) }.inputStream().use { Attach.mp4CutOff(it.channel) }

    @Test
    fun aFileShorterThanItsBoxesIsCutOff() {
        for (last in listOf(box("mdat", 1000), longBox("mdat", 1000))) {
            val whole = box("ftyp", 16) + box("moov", 100) + last
            assertFalse(cutOff(whole))
            assertTrue(cutOff(whole.copyOf(whole.size - 1)))
            assertTrue(cutOff(whole.copyOf(whole.size - 900)))
        }
    }

    @Test
    fun whatIsNotCutOffOrNoMp4Passes() {
        val start = box("ftyp", 16) + box("moov", 100)
        // a last box that runs to the file's end says 0, and a few stray bytes may follow the last box
        assertFalse(cutOff(start + ByteBuffer.allocate(50).putInt(0).put("mdat".toByteArray()).array()))
        assertFalse(cutOff(start + ByteArray(5)))
        assertFalse(cutOff(start + ByteArray(40)))
        // a Matroska file's first bytes
        assertFalse(cutOff(byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte()) + ByteArray(60)))
        assertFalse(cutOff(ByteArray(0)))
    }
}
