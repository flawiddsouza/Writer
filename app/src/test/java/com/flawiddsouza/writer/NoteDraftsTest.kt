package com.flawiddsouza.writer

import com.flawiddsouza.writer.attachments.scratchDir
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

// The file that holds an open note's text while its editor is stopped. What was typed comes back
// exactly, and a draft that is missing or damaged reads as no draft, never as part of a note.
class NoteDraftsTest {
    private val dir = scratchDir()
    private val failures = ArrayList<IOException>()
    private val drafts = NoteDrafts(File(dir, "note-drafts")) { failures.add(it) }

    @After
    fun remove() {
        dir.deleteRecursively()
    }

    private fun assertSame(expected: NoteDraft, actual: NoteDraft?) {
        assertEquals(expected.body, actual?.body)
        assertEquals(expected.openedBody, actual?.openedBody)
    }

    @Test
    fun theTextComesBackExactly() {
        // line ends of both kinds, an accent, a character pair, half of a pair standing alone
        val typed = "first line\r\nsecond\n\nüber \uD83D\uDE00 and \uD83D alone\n"
        val edited = NoteDraft(typed, "first line\n")
        assertTrue(drafts.save("a", edited))
        assertSame(edited, drafts.load("a"))

        // a new note has nothing it was opened as
        val new = NoteDraft(typed, null)
        drafts.save("b", new)
        assertSame(new, drafts.load("b"))
        assertSame(edited, drafts.load("a"))

        val empty = NoteDraft("", "")
        drafts.save("c", empty)
        assertSame(empty, drafts.load("c"))
        for (draft in listOf(edited, new, empty)) {
            assertSame(draft, NoteDrafts.unpack(NoteDrafts.pack(draft)))
        }
        assertTrue(failures.isEmpty())
    }

    @Test
    fun aNoteTooLongForAndroidsSavedState() {
        val body = "line of the long note \u00e9\n".repeat(13_000)
        assertTrue(body.length > 300_000)
        val draft = NoteDraft(body + "typed", body)
        drafts.save("long", draft)
        assertSame(draft, drafts.load("long"))
    }

    @Test
    fun aSaveReplacesTheLastOne() {
        drafts.save("a", NoteDraft("one", "opened"))
        drafts.save("a", NoteDraft("one two", "opened"))
        assertEquals("one two", drafts.load("a")?.body)
        assertEquals(listOf("a"), File(dir, "note-drafts").list()?.toList())
    }

    @Test
    fun aMissingOrDamagedDraftIsNoDraft() {
        assertNull(drafts.load("never saved"))

        drafts.save("a", NoteDraft("the note's text", "as opened"))
        val file = File(dir, "note-drafts/a")
        val whole = file.readBytes()
        // cut short at every length, as a write the phone stopped in would leave it
        for (length in 0 until whole.size) {
            file.writeBytes(whole.copyOf(length))
            assertNull("cut to $length of ${whole.size} bytes", drafts.load("a"))
        }
        // a length that the file cannot hold
        file.writeBytes(byteArrayOf(0x7f, 0x7f, 0x7f, 0x7f) + whole.drop(4))
        assertNull(drafts.load("a"))
        file.writeBytes(byteArrayOf(-1, -1, -1, -1) + whole.drop(4))
        assertNull(drafts.load("a"))
        file.writeBytes(whole)
        assertEquals("the note's text", drafts.load("a")?.body)
    }

    @Test
    fun deletesOneOrAll() {
        drafts.save("a", NoteDraft("a", null))
        drafts.save("b", NoteDraft("b", null))
        drafts.save("c", NoteDraft("c", null))
        drafts.delete("b")
        assertNull(drafts.load("b"))
        assertEquals("a", drafts.load("a")?.body)
        drafts.delete("b")

        drafts.deleteAll()
        assertNull(drafts.load("a"))
        assertNull(drafts.load("c"))
        assertEquals(0, File(dir, "note-drafts").list()?.size)
        // with no folder yet, as before the first note was ever left open
        NoteDrafts(File(dir, "none")).deleteAll()
    }

    @Test
    fun aSaveThatFailsSaysSoWithoutThrowing() {
        // nowhere to write: a file stands where the folder would be
        val blocked = File(dir, "blocked").apply { writeText("") }
        val failures = ArrayList<IOException>()
        val drafts = NoteDrafts(blocked) { failures.add(it) }
        assertFalse(drafts.save("a", NoteDraft("typed", null)))
        assertEquals(1, failures.size)
        assertNull(drafts.load("a"))
    }
}
