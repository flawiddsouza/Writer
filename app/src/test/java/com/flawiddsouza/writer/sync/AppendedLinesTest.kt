package com.flawiddsouza.writer.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The editor saving a note the share target added lines to meanwhile (NoteStore.saveEditedNote):
// the added lines are found apart from the rest, and go after what was typed.
class AppendedLinesTest {
    @Test
    fun aLineMergeCallsTypingOnTheLastLineAndAnAppendAConflict() {
        // why saveEditedNote looks for appended lines at all
        assertTrue(Merge.mergeText("first line", "first line typed", "first line\nLINE").conflict)
    }

    @Test
    fun findsTheLinesAddedAtTheEnd() {
        assertEquals("LINE", NoteStore.linesAppended("first line", "first line\nLINE"))
        assertEquals("LINE\nLINE 2", NoteStore.linesAppended("first line", "first line\nLINE\nLINE 2"))
        assertEquals("LINE", NoteStore.linesAppended("first line\n", "first line\nLINE"))
        assertEquals("LINE", NoteStore.linesAppended("", "LINE"))
    }

    @Test
    fun anyOtherChangeIsNoAppend() {
        assertNull(NoteStore.linesAppended("first line", "first line"))
        assertNull(NoteStore.linesAppended("first line", "first line more"))
        assertNull(NoteStore.linesAppended("first line", "changed line\nLINE"))
        assertNull(NoteStore.linesAppended("first line", "first line\n"))
    }

    @Test
    fun theLinesGoAfterWhatWasTyped() {
        assertEquals("first line typed\nLINE", NoteStore.withLines("first line typed", "LINE"))
        assertEquals("first line\nLINE", NoteStore.withLines("first line\n", "LINE"))
        assertEquals("LINE", NoteStore.withLines("", "LINE"))
    }
}
