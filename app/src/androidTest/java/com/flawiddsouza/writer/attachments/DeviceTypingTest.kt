package com.flawiddsouza.writer.attachments

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.ImageSpan
import android.text.style.MetricAffectingSpan
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flawiddsouza.writer.EditorActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Random

// Typing in a long note costs what it costs in a short one: only the lines a letter touches are laid
// out again and looked at for attachments.
@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class DeviceTypingTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext

    private fun <T> onMain(block: () -> T): T {
        var value: T? = null
        instrumentation.runOnMainSync { value = block() }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun inEditor(text: String, then: (NoteEditText, InputConnection) -> Unit) {
        val scenario = ActivityScenario.launch<EditorActivity>(Intent(context, EditorActivity::class.java).putExtra("edit", false).putExtra("activeCategory", 1L))
        try {
            lateinit var field: NoteEditText
            lateinit var keyboard: InputConnection
            scenario.onActivity { activity ->
                field = activity.findViewById(com.flawiddsouza.writer.R.id.editText)
                field.setText(text)
                field.setSelection(text.length)
                field.requestFocus()
                keyboard = field.onCreateInputConnection(EditorInfo())!!
            }
            instrumentation.waitForIdleSync()
            then(field, keyboard)
        } finally {
            scenario.close()
        }
    }

    // Counts how often Android measures the text it is on, which it does each time it lays it out
    private class Measured : MetricAffectingSpan() {
        var times = 0
        override fun updateMeasureState(paint: TextPaint) { times++ }
        override fun updateDrawState(paint: TextPaint) {}
    }

    @Test
    fun aLetterLaysOutOnlyItsOwnParagraphAgain() {
        inEditor("first paragraph\n" + "words of a long note\n".repeat(200) + "last") { field, keyboard ->
            // AppCompat's own buffer lays everything out again only once its emoji font is loaded, which
            // a test cannot count on, so the buffer itself is checked too
            assertEquals(SpannableStringBuilder::class.java, onMain { field.text!!.javaClass })
            val first = Measured()
            val last = Measured()
            onMain {
                field.text!!.setSpan(first, 0, 5, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                field.text!!.setSpan(last, field.length() - 4, field.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            instrumentation.waitForIdleSync()
            first.times = 0
            last.times = 0
            for (part in listOf("w", "wo", "wor")) {
                onMain { keyboard.setComposingText(part, 1) }
                instrumentation.waitForIdleSync()
            }
            onMain { keyboard.commitText("word ", 1) }
            instrumentation.waitForIdleSync()
            assertTrue("the paragraph typed in was laid out", last.times > 0)
            assertEquals("times the first paragraph was laid out again", 0, first.times)
        }
    }

    // the key of the attachment a span shows
    private fun keyOf(span: ImageSpan): Any? {
        val shown = span.javaClass.getDeclaredField("shown").apply { isAccessible = true }.get(span)!!
        return shown.javaClass.getDeclaredField("key").apply { isAccessible = true }.get(shown)
    }

    // The editor looks only at the lines that changed, so after any mix of edits the pictures must
    // still be on exactly the lines that a look at the whole note finds, each showing its own line.
    @Test
    fun picturesStayOnTheirLinesThroughAnyEdits() {
        val images = List(3) { "![p$it](att:${AttachmentFormat.newKey()} \"40x30\")" }
        val pieces = images + listOf("\n", "\n", "\r\n", "\r", "a", "some words", "![x](att:", "\n${images[0]}\n", "${images[1]}\r\n${images[1]}\n")
        val random = Random(5)
        inEditor("one\n${images[0]}\ntwo\r\n${images[1]}\r${images[2]}\n\nend") { field, _ ->
            for (round in 1..250) {
                onMain {
                    val text = field.text!!
                    // sometimes several edits before the editor looks again
                    repeat(1 + random.nextInt(3)) {
                        val from = random.nextInt(text.length + 1)
                        val to = if (random.nextBoolean()) from else minOf(text.length, from + random.nextInt(if (text.length > 1500) 600 else 90))
                        text.replace(from, to, if (random.nextInt(3) == 0) "" else pieces[random.nextInt(pieces.size)])
                    }
                    if (random.nextInt(6) == 0) {
                        field.onTextContextMenuItem(android.R.id.undo)
                        if (random.nextBoolean()) field.onTextContextMenuItem(android.R.id.redo)
                    }
                }
                instrumentation.waitForIdleSync()
                val (expected, found) = onMain {
                    val text = field.text!!
                    AttachmentFormat.referenceLines(text).map { Triple(it.start, it.end, it.key) } to
                        text.getSpans(0, text.length, ImageSpan::class.java).map { Triple(text.getSpanStart(it), text.getSpanEnd(it), keyOf(it)) }.sortedBy { it.first }
                }
                assertEquals("round $round", expected, found)
            }
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 30_000
        while (!condition()) {
            assertTrue("timed out waiting for $what", SystemClock.elapsedRealtime() < until)
            Thread.sleep(50)
        }
    }

    // a video in the live store, kept as a cached copy, which no queue sends
    private fun cachedVideo(work: File): String {
        val source = File(work, "clip.mp4")
        instrumentation.context.assets.open("video-check/two-audio-aac.mp4").use { from -> source.outputStream().use { from.copyTo(it) } }
        val key = AttachmentFormat.newKey()
        val id = AttachmentFormat.attachmentId(key)
        val store = Attachments.store
        val generation = store.generation
        store.beginPrepare(id)
        try {
            store.startPreparing(id, generation)
            val result = VideoPrep.prepare(
                context, source, key, File(work, "parts").apply { mkdirs() },
                save = { n, bytes -> store.savePreparedPart(id, generation, n, bytes) },
                drop = { store.dropPreparedParts(id, generation) },
                cancelled = { false },
            )
            store.finishPreparing(id, generation, result.parts)
            store.setUpload(id, null)
        } finally {
            store.endPrepare(id)
        }
        return key
    }

    // whether each video line shows its preview, in the note's order
    private fun previews(field: NoteEditText) = onMain {
        val text = field.text!!
        text.getSpans(0, text.length, ImageSpan::class.java).sortedBy { text.getSpanStart(it) }.map { span ->
            val shown = span.javaClass.getDeclaredField("shown").apply { isAccessible = true }.get(span)!!
            fun value(name: String) = shown.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(shown)
            value("bitmap") != null && value("message") == null && value("playable") == true
        }
    }

    @Test
    fun aVideoKeepsItsPreviewThroughTypingCuttingPastingAndUndoAndPlays() {
        val work = File(context.cacheDir, "typing-test").apply { mkdirs() }
        val key = cachedVideo(work)
        val line = "![clip](att:$key)"
        val before = "above\n$line\nbelow"
        fun text(field: NoteEditText) = onMain { field.text.toString() }
        try {
            inEditor(before) { field, keyboard ->
                fun menu(id: Int) {
                    onMain { field.onTextContextMenuItem(id) }
                    instrumentation.waitForIdleSync()
                }
                fun type(at: Int, word: String) {
                    onMain { field.setSelection(at) }
                    for (n in 1..word.length) {
                        onMain { keyboard.setComposingText(word.take(n), 1) }
                    }
                    onMain { keyboard.finishComposingText() }
                    instrumentation.waitForIdleSync()
                }
                fun showsVideos(count: Int, where: String) {
                    waitFor("$count previews $where") { previews(field) == List(count) { true } }
                }
                showsVideos(1, "when opened")
                type(5, " it")
                type(text(field).length, " it")
                assertEquals("above it\n$line\nbelow it", text(field))
                showsVideos(1, "after typing above and below")

                val start = text(field).indexOf(line)
                onMain { field.setSelection(start, start + line.length) }
                menu(android.R.id.cut)
                assertEquals("above it\n\nbelow it", text(field))
                showsVideos(0, "after cutting")
                menu(android.R.id.undo)
                assertEquals("above it\n$line\nbelow it", text(field))
                showsVideos(1, "after undoing the cut")
                menu(android.R.id.redo)
                showsVideos(0, "after cutting again")
                menu(android.R.id.paste)
                showsVideos(1, "after pasting")
                onMain { field.setSelection(field.length()) }
                menu(android.R.id.paste)
                assertEquals("above it\n$line\nbelow it\n$line", text(field))
                showsVideos(2, "after pasting it again")
                onMain { field.text!!.delete(start, start + line.length + 1) }
                instrumentation.waitForIdleSync()
                showsVideos(1, "after deleting the first")
                type(0, "so ")
                showsVideos(1, "after typing once more")

                // a tap on the middle of the preview, where its play button is
                val monitor = instrumentation.addMonitor(VideoPlayerActivity::class.java.name, null, false)
                waitFor("the note to stand still") { onMain { !field.isLayoutRequested } }
                onMain {
                    val span = field.text!!.getSpans(0, field.length(), ImageSpan::class.java).single()
                    val at = field.text!!.getSpanStart(span)
                    val row = field.layout.getLineForOffset(at)
                    val x = field.totalPaddingLeft + span.drawable.bounds.width() / 2f
                    val y = field.totalPaddingTop - field.scrollY + field.layout.getLineBottom(row) - span.drawable.bounds.height() / 2f
                    val now = SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        MotionEvent.obtain(now, now + 10, action, x, y, 0).let { field.dispatchTouchEvent(it); it.recycle() }
                    }
                }
                val player = instrumentation.waitForMonitorWithTimeout(monitor, 15_000)
                assertNotNull("the player opened", player)
                try {
                    val view = VideoPlayerActivity::class.java.getDeclaredField("playerView").apply { isAccessible = true }.get(player) as androidx.media3.ui.PlayerView
                    waitFor("the video to play") { onMain { (view.player?.currentPosition ?: 0) > 300 && view.player?.playerError == null } }
                } finally {
                    onMain { player.finish() }
                }
            }
        } finally {
            Attachments.store.deleteEntry(AttachmentFormat.attachmentId(key))
            work.deleteRecursively()
        }
    }
}
