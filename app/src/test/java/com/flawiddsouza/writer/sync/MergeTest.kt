package com.flawiddsouza.writer.sync

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Quick Note's Web-UI/test/merge.test.js, plus every case in merge-cases.json, which Quick Note's
// own merge.js produced (see generate-quicknote-fixtures.mjs). Both apps must merge the same edits
// the same way, or two devices would settle on different text.
class MergeTest {
    private val base = "one\ntwo\nthree\nfour"

    private fun check(base: String, local: String, server: String, text: String, conflict: Boolean) {
        val result = Merge.mergeText(base, local, server)
        assertEquals("text for base=${base.debug()} local=${local.debug()} server=${server.debug()}", text, result.text)
        assertEquals("conflict for base=${base.debug()} local=${local.debug()} server=${server.debug()}", conflict, result.conflict)
    }

    private fun String.debug() = "\"" + replace("\n", "\\n") + "\""

    @Test
    fun takesTheSideThatChangedWhenOnlyOneDid() {
        check(base, base, "one\ntwo\nthree\nfour\nfive", "one\ntwo\nthree\nfour\nfive", false)
        check(base, "ONE\ntwo\nthree\nfour", base, "ONE\ntwo\nthree\nfour", false)
        check(base, base, base, base, false)
    }

    @Test
    fun combinesChangesToDifferentLines() {
        check(base, "ONE\ntwo\nthree\nfour", "one\ntwo\nthree\nFOUR", "ONE\ntwo\nthree\nFOUR", false)
        check(base, "one\ntwo\nthree\nfour\nmine", "zero\none\ntwo\nthree\nfour", "zero\none\ntwo\nthree\nfour\nmine", false)
        check(base, "one\nthree\nfour", "one\ntwo\nthree", "one\nthree", false)
    }

    @Test
    fun isNotAConflictWhenBothSidesMadeTheSameChange() {
        check(base, "one\ntwo\nthree\nfour\nsame", "one\ntwo\nthree\nfour\nsame", "one\ntwo\nthree\nfour\nsame", false)
    }

    @Test
    fun isAConflictWhenBothSidesChangedTheSameLineDifferently() {
        check(base, "one\nmine\nthree\nfour", "one\ntheirs\nthree\nfour", "one\nmine\nthree\nfour", true)
        check("", "mine", "theirs", "mine", true)
    }

    @Test
    fun handlesEmptySides() {
        check("", "", "theirs", "theirs", false)
        check("text", "", "text", "", false)
        check("text", "text", "", "", false)
    }

    @Test
    fun mergesALongNoteInReasonableTime() {
        val lines = (0 until 400).map { "line $it of a long note, with some words to make it look like prose" }
        val text = lines.joinToString("\n")
        val mine = (lines.take(3) + "a line added near the top" + lines.drop(3)).joinToString("\n")
        val theirs = (lines.dropLast(2) + "a line added near the end" + lines.takeLast(2)).joinToString("\n")

        val started = System.nanoTime()
        val result = Merge.mergeText(text, mine, theirs)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 500)
        assertFalse(result.conflict)
        assertTrue(result.text.contains("a line added near the top"))
        assertTrue(result.text.contains("a line added near the end"))
    }

    @Test
    fun mergeValueTakesTheChangedSideThisDeviceWhenBothChanged() {
        assertEquals("b", Merge.mergeValue("a", "a", "b"))
        assertEquals("b", Merge.mergeValue("a", "b", "a"))
        assertEquals("b", Merge.mergeValue("a", "b", "c"))
        assertEquals("c", Merge.mergeValue(null, null, "c"))
    }

    @Test
    fun mergesExactlyAsQuickNoteDoes() {
        val cases = JSONArray(javaClass.getResource("/quicknote/merge-cases.json")!!.readText())
        assertTrue(cases.length() > 1000)
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            check(case.getString("base"), case.getString("local"), case.getString("server"), case.getString("text"), case.getBoolean("conflict"))
        }
    }
}
