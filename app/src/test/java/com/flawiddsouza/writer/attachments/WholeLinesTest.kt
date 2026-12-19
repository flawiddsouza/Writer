package com.flawiddsouza.writer.attachments

import org.junit.Assert.assertEquals
import org.junit.Test

// Typing and deleting next to an image line, as Quick Note's whole-lines.test.js checks it.
class WholeLinesTest {
    private val a = "![a](att:AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8)"
    private val b = a.replace("[a]", "[b]")

    // `text` has | where the cursor is, or a pair of them around what the edit replaces
    private fun edit(text: String, inserted: String): String {
        val parts = text.split("|")
        val start = parts[0].length
        val end = if (parts.size == 3) start + parts[1].length else start
        val whole = parts.joinToString("")
        val breaks = WholeLines.breaks(whole, start, end, inserted)
        return whole.substring(0, start) + (if (breaks.ahead) "\n" else "") + inserted + (if (breaks.behind) "\n" else "") + whole.substring(end)
    }

    // the text with the selection marked, or null when the key may delete
    private fun delete(text: String, forward: Boolean = false): String? {
        val whole = text.replace("|", "")
        val (start, end) = WholeLines.insteadOfDeleting(whole, text.indexOf('|'), forward) ?: return null
        return if (start == end) whole.substring(0, start) + "|" + whole.substring(start)
        else whole.substring(0, start) + "|" + whole.substring(start, end) + "|" + whole.substring(end)
    }

    @Test
    fun typingGoesOnALineOfItsOwn() {
        assertEquals("$a\nh", edit("$a|", "h"))
        assertEquals("one\n$a\nh\ntwo", edit("one\n$a|\ntwo", "h"))
        assertEquals("one\nh\n$a", edit("one\n|$a", "h"))
        assertEquals("$a\nh\n$b", edit("$a\n|$b", "h"))
        // also in a note whose lines end in CRLF
        assertEquals("$a\nh\r\ntwo", edit("$a|\r\ntwo", "h"))
    }

    @Test
    fun noBreakGoesInWhereThereIsOne() {
        assertEquals("$a\n", edit("$a|", "\n"))
        assertEquals("\n$a", edit("|$a", "\n"))
        assertEquals("two\n$a", edit("|$a", "two\n"))
        assertEquals("one\ntwox", edit("one\ntwo|", "x"))
        assertEquals("see $a!", edit("see $a|", "!"))
    }

    @Test
    fun aPastedImageGoesOnALineOfItsOwn() {
        assertEquals("one\n$a", edit("one|", a))
        assertEquals("o\n$a\nne", edit("o|ne", a))
        assertEquals("$a\n$b", edit("$a|", b))
        assertEquals(a, edit("|", a))
    }

    @Test
    fun replacingOrDeletingASelectionKeepsImagesAtItsEdges() {
        assertEquals("one\nh\ntwo", edit("one\n|$a|\ntwo", "h"))
        assertEquals("one\n\ntwo", edit("one\n|$a|\ntwo", ""))
        assertEquals("o\n$a", edit("o|ne\n|$a", ""))
        assertEquals("$a\no", edit("$a|\ntw|o", ""))
        assertEquals("$a\n$b", edit("$a|\ntwo\n|$b", ""))
        assertEquals("wo", edit("|one\n$a\nt|wo", ""))
    }

    @Test
    fun deletingSelectsTheImageFirst() {
        assertEquals("|$a|\ntwo", delete("$a\n|two"))
        assertEquals("|$a|\r\ntwo", delete("$a\r\n|two"))
        assertEquals("|$a|", delete("$a|"))
        assertEquals("one\n|$a|", delete("one|\n$a", forward = true))
        assertEquals("|$a|", delete("|$a", forward = true))
        assertEquals("|$a|\n$b", delete("$a\n|$b"))
    }

    @Test
    fun deletingMovesOnWhenTheImageIsBehindTheCursor() {
        assertEquals("one|\n$a", delete("one\n|$a"))
        assertEquals("$a\n|two", delete("$a|\ntwo", forward = true))
    }

    @Test
    fun deletingWorksAsUsualElsewhere() {
        assertEquals(null, delete("$a\n|"))
        assertEquals(null, delete("$a\n|\ntwo"))
        assertEquals(null, delete("\n|$a"))
        assertEquals(null, delete("|\n$a", forward = true))
        assertEquals(null, delete("|$a"))
        assertEquals(null, delete("$a|", forward = true))
        assertEquals(null, delete("one\n|two"))
        assertEquals(null, delete("$a\ntw|o"))
        assertEquals(null, delete("|"))
    }
}
