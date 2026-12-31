package com.flawiddsouza.writer.attachments

import android.app.UiAutomation
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import android.os.SystemClock
import android.text.style.ImageSpan
import android.util.SparseArray
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flawiddsouza.writer.EditorActivity
import com.flawiddsouza.writer.R
import com.flawiddsouza.writer.WriterDatabaseHandler
import com.flawiddsouza.writer.sync.NoteStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

// Scrolling the note moves only the page (NoteEditText, scrolling). The swipes and taps are real
// touches on the editor's own window, and each check waits for the frames after the finger lifts,
// where the page used to jump.
@RunWith(AndroidJUnit4::class)
class DeviceScrollTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val helper = WriterDatabaseHandler.getInstance(context)

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 10_000
        while (!condition()) {
            assertTrue("waited for $what", SystemClock.elapsedRealtime() < until)
            Thread.sleep(50)
        }
    }

    private class Editor(val scenario: ActivityScenario<EditorActivity>) {
        // looked up each time, since turning the phone makes the editor again
        val field: NoteEditText get() = find(R.id.editText)
        val title: EditText get() = find(R.id.actionBarTitle)

        private fun <T : View> find(id: Int): T {
            lateinit var found: T
            scenario.onActivity { found = it.findViewById(id) }
            return found
        }
    }

    // where the page and the cursor are
    private data class At(val scrollY: Int, val start: Int, val end: Int)

    private fun Editor.at() = field.let { onMain { At(it.scrollY, it.selectionStart, it.selectionEnd) } }

    // the size and scroll have not changed for half a second, such as once the keyboard is open
    private fun Editor.settle() {
        var last: Any? = null
        var since = SystemClock.elapsedRealtime()
        waitFor("the note to stand still") {
            val now = field.let { onMain { listOf(it.scrollY, it.height, it.width, it.layout?.height) } }
            if (now != last) {
                last = now
                since = SystemClock.elapsedRealtime()
            }
            SystemClock.elapsedRealtime() - since > 500
        }
    }

    private fun touch(action: Int, x: Float, y: Float, down: Long) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
        event.recycle()
    }

    // a finger dragged from one height in the field to another, as shares of its height, and lifted
    private fun Editor.swipe(from: Float, to: Float, ms: Long = 200) {
        val (x, top, height) = place()
        val down = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_DOWN, x, top + height * from, down)
        val steps = maxOf(4, (ms / 16).toInt())
        for (step in 1..steps) {
            Thread.sleep(ms / steps)
            touch(MotionEvent.ACTION_MOVE, x, top + height * (from + (to - from) * step / steps), down)
        }
        touch(MotionEvent.ACTION_UP, x, top + height * to, down)
        settle()
    }

    private fun Editor.swipeUntil(from: Float, to: Float, there: () -> Boolean) {
        repeat(40) {
            if (there()) return
            swipe(from, to)
        }
        assertTrue("scrolled there", there())
    }

    private fun Editor.tap(at: Float) {
        val (x, top, height) = place()
        val down = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_DOWN, x, top + height * at, down)
        touch(MotionEvent.ACTION_UP, x, top + height * at, down)
        settle()
    }

    private fun Editor.place(): Triple<Float, Float, Float> = field.let {
        onMain {
            val at = IntArray(2).also(it::getLocationOnScreen)
            Triple(at[0] + it.width / 2f, at[1].toFloat(), it.height.toFloat())
        }
    }

    // a new height for the field, through its parent, as the keyboard opening or closing gives it
    private fun Editor.height(change: Int) {
        val parent = field.parent as View
        onMain { parent.setPadding(parent.paddingLeft, parent.paddingTop, parent.paddingRight, parent.paddingBottom - change) }
        settle()
    }

    private fun Editor.select(start: Int, end: Int = start) {
        val field = field
        onMain { field.setSelection(start, end) }
        settle()
    }

    private fun Editor.lineStart(line: Int) = field.let { onMain { it.layout.getLineStart(line) } }

    // the text in view, from its first pixel to its last
    private fun Editor.view() = field.let { onMain { it.scrollY..it.scrollY + it.height - it.totalPaddingTop - it.totalPaddingBottom } }

    private fun Editor.assertLineInView(line: Int) {
        val (top, bottom) = field.let { onMain { it.layout.getLineTop(line) to it.layout.getLineBottom(line) } }
        val view = view()
        assertTrue("line $line, $top to $bottom, is in $view", top >= view.first && bottom <= view.last)
    }

    // whether some of the cursor's line is in view
    private fun Editor.cursorInView() = field.let {
        onMain {
            val line = it.layout.getLineForOffset(it.selectionEnd)
            it.layout.getLineBottom(line) > it.scrollY && it.layout.getLineTop(line) < it.scrollY + it.height - it.totalPaddingTop - it.totalPaddingBottom
        }
    }

    // the text at the top of the view
    private fun Editor.topLine() = field.let { onMain { it.layout.getLineStart(it.layout.getLineForVertical(it.scrollY)) } }

    private fun text(from: Int, to: Int) = (from..to).joinToString("\n") { "line $it" }

    // Runs `then` on a saved note holding `text`, opened as from the list, with the cursor at |, each
    // PICTURE in it a tall screenshot's line and each PHOTO a photo's, drawn. The photo is lower than
    // half the view. The keyboard stays closed, since it opens too late for a test to count on, and
    // `height` stands in for it.
    private fun inEditor(text: String, then: Editor.() -> Unit) {
        val keys = ArrayList<String>()
        val title = "scroll check ${System.nanoTime()}"
        var scenario: ActivityScenario<EditorActivity>? = null
        try {
            val note = Regex("PICTURE|PHOTO").replace(text) {
                val (wide, tall) = if (it.value == "PHOTO") 1600 to 1200 else 1080 to 2400
                val key = AttachmentFormat.newKey()
                val bitmap = Bitmap.createBitmap(wide, tall, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(0, 160, 0)) }
                val (header, webp) = ImagePrep.encodePicture(bitmap)
                keys.add(key)
                Attachments.store.saveDownloadedPart(AttachmentFormat.attachmentId(key), 1, 0, AttachmentFormat.sealImage(key, header, webp), Attachments.store.generation)
                AttachmentFormat.referenceLine("photo", key, shape = AttachmentFormat.Shape(wide, tall))
            }
            NoteStore.get(helper).addNote(title, note.replace("|", ""), null)
            val id = helper.readableDatabase.rawQuery("SELECT _id FROM entries WHERE title = ?", arrayOf(title)).use { it.moveToFirst(); it.getLong(0) }
            val intent = Intent(context, EditorActivity::class.java).putExtra("edit", true).putExtra("id", id).putExtra("activeCategory", 1L)
            scenario = ActivityScenario.launch(intent)
            val editor = Editor(scenario)
            onMain {
                editor.field.showSoftInputOnFocus = false
                if (!note.endsWith("|")) {
                    editor.field.setSelection(note.indexOf('|'))
                }
                editor.field.requestFocus()
            }
            waitFor("the pictures") { drawn(editor.field) == keys.size }
            editor.settle()
            editor.then()
        } finally {
            scenario?.close()
            // never reached a server, so it leaves no tombstone
            helper.writableDatabase.delete("entries", "title = ?", arrayOf(title))
            keys.forEach { Attachments.store.deleteEntry(AttachmentFormat.attachmentId(it)) }
        }
    }

    // the pictures' AttachmentEditor.Shown
    private fun shown(field: NoteEditText) = onMain {
        field.text!!.getSpans(0, field.length(), ImageSpan::class.java).map {
            it.javaClass.getDeclaredField("shown").apply { isAccessible = true }.get(it)!!
        }
    }

    // How many pictures have their own box, rather than a box with a message. That is what the page's
    // height hangs on: a picture far from the screen keeps its box and holds no bitmap.
    private fun drawn(field: NoteEditText) = shown(field).count {
        fun value(name: String) = it.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(it)
        value("opened") != null && value("message") == null
    }

    // The page is where the finger left it, and the cursor where it was: slow and quick swipes, up
    // and back down, across a picture taller than the view and across text alone.
    @Test
    fun aSwipeMovesOnlyThePage() {
        for (note in listOf(text(1, 20) + "\nPICTURE\n" + text(21, 40) + "|", text(1, 90) + "|")) {
            inEditor(note) {
                val cursor = at()
                for ((from, to, ms) in listOf(Triple(0.2f, 0.8f, 500L), Triple(0.3f, 0.7f, 60L), Triple(0.3f, 0.8f, 200L), Triple(0.4f, 0.5f, 100L), Triple(0.8f, 0.4f, 200L))) {
                    val before = at().scrollY
                    val field = field
                    val height = onMain { field.height }
                    swipe(from, to, ms)
                    val after = at()
                    // the page moved with the finger, within the slop and the ends of the note
                    val moved = (height * (from - to)).toInt()
                    val most = onMain { field.layout.height - (field.height - field.totalPaddingTop - field.totalPaddingBottom) }
                    val expected = (before + moved).coerceIn(0, most)
                    assertTrue("from $before by $moved to ${after.scrollY}", Math.abs(after.scrollY - expected) <= 40)
                    assertEquals(cursor.end, after.end)
                    assertEquals(cursor.start, after.start)
                }
                assertFalse("the cursor is out of sight", cursorInView())
            }
        }
    }

    // a swipe with nowhere to scroll is no tap: the cursor does not go where the finger lifts
    @Test
    fun aSwipePastTheTopLeavesTheCursor() = inEditor(text(1, 3) + "|\n" + text(4, 90)) {
        val field = field
        onMain { field.scrollTo(0, 0) }
        settle()
        val before = at()
        assertEquals(0, before.scrollY)
        swipe(0.3f, 0.8f)
        assertEquals(before, at())
    }

    @Test
    fun aSwipeWhileTheTitleHasTheFocusLeavesItThere() = inEditor(text(1, 90) + "|") {
        val title = title
        onMain { title.requestFocus() }
        settle()
        val before = at()
        swipe(0.3f, 0.8f)
        assertTrue("the title keeps the focus", onMain { title.hasFocus() })
        assertEquals(before.end, at().end)
        assertTrue("the page moved", at().scrollY < before.scrollY)
    }

    @Test
    fun typingBringsTheCursorBack() = inEditor(text(1, 40) + "\nPICTURE\n" + text(41, 60) + "|") {
        repeat(4) { swipe(0.2f, 0.9f) }
        assertFalse(cursorInView())
        instrumentation.sendStringSync("a")
        settle()
        assertTrue(cursorInView())
    }

    // a key that moves the cursor shows it, also at the end of the note, where it moves no further
    @Test
    fun anArrowKeyBringsTheCursorBack() = inEditor(text(1, 90) + "|") {
        val end = at().end
        repeat(3) { swipe(0.2f, 0.9f) }
        assertFalse(cursorInView())
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
        settle()
        assertEquals(end, at().end)
        assertTrue(cursorInView())
    }

    // The keyboard opening and closing changes the view's height, which Android answers by showing
    // the cursor. A page scrolled away from it stays, and a tap on the cursor's own spot counts as
    // going back to it.
    @Test
    fun aNewHeightKeepsThePageUntilTheNoteIsTapped() = inEditor(text(1, 90) + "|") {
        swipe(0.3f, 0.9f)
        swipe(0.3f, 0.9f)
        val scrolled = at()
        height(-300)
        assertEquals(scrolled, at())
        height(300)
        assertEquals(scrolled, at())
        // back to the end of the note, and a tap past the end of its last line, where the cursor is already
        repeat(3) { swipe(0.9f, 0.1f) }
        val field = field
        tap(onMain {
            val line = field.layout.lineCount - 1
            val middle = (field.layout.getLineTop(line) + field.layout.getLineBottom(line)) / 2
            (middle + field.totalPaddingTop - field.scrollY).toFloat() / field.height
        })
        assertEquals(scrolled.end, at().end)
        height(-300)
        assertTrue("the tapped cursor is in view", cursorInView())
    }

    // A tap on a picture taller than the view puts the cursor on its line and leaves the page. When
    // the keyboard then opens over the tapped spot, the page moves just far enough to show it.
    @Test
    fun aTapOnATallPictureLeavesThePage() = inEditor(text(1, 20) + "\nPICTURE\n" + text(21, 60) + "|") {
        val field = field
        swipeUntil(0.4f, 0.6f) { onMain { field.layout.getLineForVertical(field.scrollY + field.height / 2) } == 20 }
        val before = at()
        // before the tap, which can open the keyboard and so change the height
        val spot = before.scrollY + onMain { field.height / 2 - field.totalPaddingTop }
        tap(0.5f)
        assertEquals("the cursor is on the picture's line", 20, onMain { field.layout.getLineForOffset(field.selectionEnd) })
        assertEquals(before.scrollY, at().scrollY)
        val less = onMain { field.height * 2 / 3 }
        height(-less)
        assertTrue("$spot is in ${view()}", spot in view())
        assertTrue("moved from ${before.scrollY} to ${at().scrollY}", at().scrollY - before.scrollY < less)
    }

    // The first layout of an editor made again gives its pictures their size. The page still follows
    // the tapped line when the keyboard opens, not the cursor from before the tap.
    @Test
    fun aTapAfterTheEditorIsMadeAgainKeepsItsLine() = inEditor(text(1, 20) + "\nPICTURE\n" + text(21, 60) + "|") {
        scenario.recreate()
        waitFor("the picture") { drawn(field) == 1 }
        settle()
        swipeUntil(0.2f, 0.8f) { at().scrollY == 0 }
        tap(0.1f)
        height(-300)
        assertTrue("the cursor is on a line at the top", at().end < onMain { field.layout.getLineStart(20) })
        assertEquals(0, at().scrollY)
    }

    // a note opens at its end, also when it ends in a picture that the keyboard makes too tall
    @Test
    fun aNoteEndingInATallPictureOpensAtItsEnd() = inEditor(text(1, 20) + "\nPICTURE|") {
        val field = field
        for (less in listOf(0, onMain { field.height * 2 / 5 })) {
            height(-less)
            val end = onMain { field.layout.height } - view().run { last - first }
            assertTrue(end > 0)
            assertEquals(end, at().scrollY)
        }
    }

    // The cursor after a tall picture comes back there with the editor made again, such as for the
    // dark theme, and shows the picture's end.
    @Test
    fun aCursorAfterATallPictureComesBackThere() = inEditor(text(1, 20) + "\nPICTURE\n" + text(21, 60) + "|") {
        select(lineStart(21) - 1)
        val before = at().end
        scenario.recreate()
        waitFor("the picture") { drawn(field) == 1 }
        height(-onMain { field.height * 2 / 5 })
        assertEquals(before, at().end)
        assertLineInView(21)
    }

    // Attaching, through the editor's own insert, shows where the new picture went, also between a
    // line of text and a picture taller than the view, where the cursor ends before that picture.
    @Test
    fun attachingAboveATallPictureShowsTheNewOne() = inEditor(text(1, 20) + "|\nPICTURE\n" + text(21, 60)) {
        val field = field
        height(-onMain { field.height * 2 / 5 })
        val attachments = EditorActivity::class.java.getDeclaredField("attachments").apply { isAccessible = true }.get(field.context)
        val insert = EditorAttachments::class.java.getDeclaredMethod("insertLines", List::class.java, Pair::class.java).apply { isAccessible = true }
        val line = AttachmentFormat.referenceLine("photo", AttachmentFormat.newKey(), shape = AttachmentFormat.Shape(1600, 1200))
        onMain { insert.invoke(attachments, listOf(line), null) }
        settle()
        assertEquals("the cursor is before the tall picture", lineStart(21), at().end)
        val (top, bottom) = onMain { field.layout.getLineTop(20) to field.layout.getLineBottom(20) }
        val view = view()
        val shows = minOf(bottom, view.last) - maxOf(top, view.first)
        assertTrue("$shows of the new picture, $top to $bottom, is in $view", shows >= (view.last - view.first) / 3)
    }

    // the title's Next key after a swipe that began under the picture the cursor is at the end of
    @Test
    fun theFocusComesBackToAPicturesEnd() = inEditor(text(1, 20) + "\nPICTURE|\n" + text(21, 60)) {
        val (field, title) = field to title
        height(-onMain { field.height * 2 / 5 })
        onMain { title.requestFocus() }
        settle()
        // the finger goes down on the text below the picture
        onMain { field.scrollTo(0, field.layout.getLineBottom(20) - field.height / 4) }
        swipe(0.7f, 0.4f)
        onMain { field.requestFocus(View.FOCUS_FORWARD) }
        settle()
        assertEquals(lineStart(21) - 1, at().end)
        assertLineInView(21)
    }

    // A tap on a photo lower than half the view, partly out of it, leaves the page too.
    @Test
    fun aTapOnAPhotoLeavesThePage() = inEditor(text(1, 20) + "\nPHOTO\n" + text(21, 90) + "|") {
        val field = field
        swipeUntil(0.4f, 0.55f) { onMain { field.layout.getLineForVertical(field.scrollY + field.height / 8) } == 20 }
        val before = at()
        tap(0.125f)
        assertEquals("the cursor is on the photo's line", 20, onMain { field.layout.getLineForOffset(field.selectionEnd) })
        assertEquals(before.scrollY, at().scrollY)
    }

    // A dragged handle reaches only lines in view, so a cursor or an end of a selection moved onto
    // a picture shows the line it is heading for beyond it, down and up.
    @Test
    fun aCursorMovedOntoAPictureShowsTheLineBeyond() {
        for (picture in listOf("PICTURE", "PHOTO")) {
            inEditor(text(1, 20) + "\n$picture\n" + text(21, 60) + "|") {
                // as low as the keyboard leaves it
                height(-onMain { field.height * 2 / 5 })
                for (anchor in listOf(null, 0, field.length())) {
                    select(anchor ?: lineStart(19), lineStart(19))
                    select(anchor ?: lineStart(20), lineStart(20))
                    assertLineInView(21)
                    select(anchor ?: lineStart(21), lineStart(21))
                    select(anchor ?: lineStart(20), lineStart(20))
                    assertLineInView(19)
                }
            }
        }
    }

    // a finger that long-presses at one height in the field, drags to another and holds there
    private fun Editor.pressAndDrag(from: Float, to: Float, across: Float = 0.05f, selects: Boolean = true) {
        val field = field
        val (x, top, _) = place()
        val near = x + onMain { field.width * (across - 0.5f) }
        val down = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_DOWN, near, top + from, down)
        Thread.sleep(1000)
        assertEquals("the long press selected something", selects, onMain { field.hasSelection() })
        for (step in 1..20) {
            touch(MotionEvent.ACTION_MOVE, near, top + from + (to - from) * step / 20, down)
            Thread.sleep(16)
        }
        for (step in 1..20) {
            touch(MotionEvent.ACTION_MOVE, near, top + to - step % 2 * 3, down)
            Thread.sleep(50)
        }
        touch(MotionEvent.ACTION_UP, near, top + to, down)
        settle()
    }

    // where a line's middle is in the field
    private fun Editor.middle(line: Int) = field.let {
        onMain { (it.layout.getLineTop(line) + it.layout.getLineBottom(line)) / 2f + it.totalPaddingTop - it.scrollY }
    }

    // A finger that drags on after a long press selects past a picture taller than the view, from the
    // line above it, and up and down from the picture itself. It ends a little past the view's edge,
    // since Android selects a little above the finger.
    @Test
    fun aLongPressDraggedOnSelectsPastATallPicture() = inEditor(text(1, 20) + "\nPICTURE\n" + text(21, 60) + "|") {
        val field = field
        val past = onMain { 2 * field.lineHeight }
        height(-onMain { field.height * 2 / 5 })
        swipeUntil(0.4f, 0.6f) { topLine() <= lineStart(17) }
        pressAndDrag(middle(19), onMain { field.height } + past.toFloat())
        assertTrue("from the line above to ${at()}", at().end >= lineStart(21))

        for (down in listOf(true, false)) {
            select(field.length())
            // the middle of the picture, which fills the view
            onMain { field.scrollTo(0, (field.layout.getLineTop(20) + field.layout.getLineBottom(20) - field.height) / 2) }
            settle()
            val height = onMain { field.height }
            pressAndDrag(height / 2f, if (down) height + past.toFloat() else -past.toFloat())
            val after = at()
            // where the finger went stays in view once it lifts
            assertLineInView(field.let { onMain { it.layout.getLineForOffset(if (down) maxOf(after.start, after.end) else minOf(after.start, after.end)) } })
            assertTrue("from the picture, down $down, to $after", if (down) after.end >= lineStart(21) else minOf(after.start, after.end) < lineStart(20))
        }
    }

    // Such a press, and a drag that stays on the picture, leave the page, also where little of the
    // picture shows. On its right half Android selects the line break, so the selection ends on the
    // next line.
    @Test
    fun aLongPressOnATallPictureLeavesThePage() = inEditor(text(1, 20) + "\nPICTURE\n" + text(21, 60) + "|") {
        val field = field
        height(-onMain { field.height * 2 / 5 })
        val height = onMain { field.height }
        for (across in listOf(0.05f, 0.9f)) {
            for ((top, from, to) in listOf(Triple(0.7f, 0.9f, 0.78f), Triple(0.2f, 0.5f, 0.7f), Triple(0.2f, 0.7f, 0.5f))) {
                select(field.length())
                onMain { field.scrollTo(0, field.layout.getLineTop(20) - (height * top).toInt()) }
                settle()
                val before = at().scrollY
                pressAndDrag(height * from, height * to, across)
                assertEquals("pressed at $from, dragged to $to, $across across", before, at().scrollY)
            }
        }
    }

    // A long press on the blank beside a line only puts the cursor there. The finger scrolls on from
    // it, over a tall picture and past the view's edge too, and the page stays where it lifts.
    @Test
    fun aScrollThatBeginsWithALongPressFollowsTheFinger() = inEditor(text(1, 20) + "\nPICTURE\n" + text(21, 60) + "|") {
        val field = field
        height(-onMain { field.height * 2 / 5 })
        onMain { field.scrollTo(0, field.layout.getLineTop(17)) }
        settle()
        val (from, before) = middle(19) to at().scrollY
        val to = onMain { field.height + 2 * field.lineHeight }.toFloat()
        pressAndDrag(from, to, 0.9f, selects = false)
        val expected = maxOf(0, before - (to - from).toInt())
        assertTrue("from $before to ${at().scrollY}, not $expected", Math.abs(at().scrollY - expected) <= 40)
    }

    // The same from the title: the note has the focus, for the Paste the press offers.
    @Test
    fun aLongPressThatMovesGivesTheNoteTheFocus() = inEditor(text(1, 90) + "|") {
        val (field, title) = field to title
        onMain { title.requestFocus() }
        settle()
        pressAndDrag(onMain { field.height } * 0.5f, onMain { field.height } * 0.6f, 0.9f, selects = false)
        assertTrue(onMain { field.hasFocus() })
    }

    // Text selected upwards low in the view, over which the keyboard then opens
    @Test
    fun aSelectionDraggedUpStaysInViewWhenTheKeyboardOpens() = inEditor(text(1, 90) + "|") {
        val field = field
        val height = onMain { field.height }
        val before = at().scrollY
        pressAndDrag(height * 0.9f, height * 0.85f)
        assertEquals("the lift leaves the page", before, at().scrollY)
        height(-height * 2 / 5)
        assertLineInView(field.let { onMain { it.layout.getLineForOffset(it.selectionStart) } })
    }

    // Text selected upwards past the view's top. Android swaps the selection's ends as the finger
    // lifts, and the page stays with the end the finger moved, also when the keyboard opens.
    @Test
    fun aSelectionDraggedUpPastTheTopStaysWithTheFinger() = inEditor(text(1, 90) + "|") {
        val field = field
        val height = onMain { field.height }
        pressAndDrag(height * 0.9f, -onMain { 2 * field.lineHeight }.toFloat())
        for (less in listOf(0, height * 2 / 5)) {
            height(-less)
            val (start, end) = onMain { field.layout.getLineForOffset(field.selectionStart) to field.layout.getLineTop(field.layout.getLineForOffset(field.selectionEnd)) }
            assertLineInView(start)
            assertTrue("where the press began, $end, is below ${view()}", end > view().last)
        }
    }

    @Test
    fun selectAllInANoteEndingInATallPictureLeavesThePage() = inEditor(text(1, 20) + "\nPICTURE|") {
        val field = field
        height(-onMain { field.height * 2 / 5 })
        val before = at().scrollY
        onMain { field.onTextContextMenuItem(android.R.id.selectAll) }
        settle()
        assertEquals(At(before, 0, field.length()), at())
    }

    // A swipe after a tap is where the user looks, not the tapped spot.
    @Test
    fun backspaceAfterATapAndASwipeLeavesThePage() = inEditor(text(1, 20) + "\nPICTURE\n" + text(21, 60) + "|") {
        val field = field
        height(-onMain { field.height * 2 / 5 })
        onMain { field.scrollTo(0, field.layout.getLineTop(20) - field.height / 10) }
        settle()
        tap(0.2f)
        swipe(0.8f, 0.4f)
        val before = at()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DEL)
        settle()
        assertTrue("the picture is selected", at().start != at().end)
        assertEquals(before.scrollY, at().scrollY)
    }

    // Backspace after a tap on a picture selects it where it is, also when little of it shows
    @Test
    fun backspaceAfterATapOnATallPictureLeavesThePage() = inEditor(text(1, 20) + "\nPICTURE\n" + text(21, 60) + "|") {
        val field = field
        height(-onMain { field.height * 2 / 5 })
        for (top in listOf(0.2f, 0.75f)) {
            onMain { field.scrollTo(0, field.layout.getLineTop(20) - (field.height * top).toInt()) }
            settle()
            tap(0.9f)
            val before = at()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DEL)
            settle()
            assertTrue("the picture is selected", at().start != at().end)
            assertEquals(before.scrollY, at().scrollY)
        }
    }

    // The title's Next key, after a swipe on the note, goes to the note's cursor and not to where
    // the finger went down.
    @Test
    fun theFocusComesBackToTheCursorAfterASwipe() = inEditor(text(1, 90) + "|") {
        val (field, title) = field to title
        val before = at()
        onMain { title.requestFocus() }
        settle()
        swipe(0.3f, 0.8f)
        onMain { field.requestFocus(View.FOCUS_FORWARD) }
        settle()
        assertEquals(before.end, at().end)
        assertTrue(cursorInView())
    }

    // the same when the note had the focus while it was swiped
    @Test
    fun theFocusComingBackShowsTheCursor() = inEditor(text(1, 90) + "|") {
        val (field, title) = field to title
        val before = at()
        repeat(3) { swipe(0.3f, 0.8f) }
        assertFalse(cursorInView())
        onMain { title.requestFocus() }
        onMain { field.requestFocus(View.FOCUS_FORWARD) }
        settle()
        assertEquals(before, at())
    }

    // Backspace on a blank line under a picture ends at the picture's end, which is what shows
    @Test
    fun backspaceUnderATallPictureKeepsItsEndInView() = inEditor(text(1, 20) + "\nPICTURE\n|\n" + text(21, 60)) {
        height(-onMain { field.height * 2 / 5 })
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DEL)
        settle()
        assertEquals("the cursor is on the picture's line", 20, field.let { onMain { it.layout.getLineForOffset(it.selectionEnd) } })
        assertLineInView(21)
    }

    // The place comes back from a state written out and read again, as after Android ended the app.
    @Test
    fun thePlaceSurvivesBeingWrittenOut() = inEditor(text(1, 60) + "\nPICTURE\n" + text(61, 90) + "|") {
        val field = field
        repeat(3) { swipe(0.3f, 0.8f) }
        val before = at()
        val written = onMain {
            val views = SparseArray<Parcelable>().also(field::saveHierarchyState)
            val parcel = Parcel.obtain()
            parcel.writeBundle(Bundle().apply { putSparseParcelableArray("views", views) })
            parcel.marshall().also { parcel.recycle() }
        }
        repeat(3) { swipe(0.8f, 0.3f) }
        assertTrue(at().scrollY != before.scrollY)
        onMain {
            val parcel = Parcel.obtain()
            parcel.unmarshall(written, 0, written.size)
            parcel.setDataPosition(0)
            val read = parcel.readBundle(null)!!
            parcel.recycle()
            field.restoreHierarchyState(read.getSparseParcelableArray("views", Parcelable::class.java)!!)
            field.requestLayout()
        }
        settle()
        assertEquals(before, at())
    }

    // A video being prepared draws its line again every few seconds, also while a selection's start
    // handle is dragged, when Android shows the start (TextView.onPreDraw).
    @Test
    fun aPictureDrawnAgainLeavesTheStartOfASelectionInView() = inEditor("PICTURE\n" + text(1, 90) + "|") {
        val field = field
        select(lineStart(40), field.length())
        onMain { field.bringPointIntoView(field.selectionStart) }
        settle()
        assertLineInView(40)
        val before = at()
        val shown = shown(field).single()
        onMain { shown.javaClass.getDeclaredMethod("resize").apply { isAccessible = true }.invoke(shown) }
        settle()
        assertEquals(before, at())
    }

    @Test
    fun turningThePhoneKeepsThePlace() = inEditor(text(1, 60) + "\nPICTURE\n" + text(61, 120) + "|") {
        try {
            instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
            settle()
            swipeUntil(0.2f, 0.9f) { topLine() <= onMain { field.text!!.indexOf("line 40\n") } }
            val (top, cursor) = topLine() to at().end
            for (rotation in listOf(UiAutomation.ROTATION_FREEZE_90, UiAutomation.ROTATION_FREEZE_0)) {
                instrumentation.uiAutomation.setRotation(rotation)
                waitFor("the editor made again") {
                    (field.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) == (rotation == UiAutomation.ROTATION_FREEZE_90) && drawn(field) == 1
                }
                settle()
                assertEquals("the line at the top", top, topLine())
                assertEquals(cursor, at().end)
            }
        } finally {
            instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
            instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE)
        }
    }

    // A picture grows by a note under it once the storage is full, which moves the text below it.
    // The page goes along with the line at its top.
    @Test
    fun aPictureThatGrowsAboveKeepsThePlace() = inEditor("PICTURE\n" + text(1, 60) + "|") {
        swipe(0.2f, 0.9f)
        val before = topLine()
        val shown = shown(field).single()
        val scrollY = at().scrollY
        onMain {
            shown.javaClass.getDeclaredField("note").apply { isAccessible = true }.set(shown, "Not uploaded: storage full")
            shown.javaClass.getDeclaredMethod("resize").apply { isAccessible = true }.invoke(shown)
        }
        settle()
        assertTrue("the text moved down", at().scrollY > scrollY)
        assertEquals(before, topLine())
    }

    // Each picture as: holds its bitmap, to: its box reaches into the view. On the main thread.
    private fun picturesNow(field: NoteEditText): List<Pair<Boolean, Boolean>> {
        val text = field.text!!
        val layout = field.layout
        val top = field.scrollY - field.totalPaddingTop
        return text.getSpans(0, text.length, ImageSpan::class.java).map { span ->
            val shown = span.javaClass.getDeclaredField("shown").apply { isAccessible = true }.get(span)!!
            val bottom = layout.getLineBottom(layout.getLineForOffset(text.getSpanStart(span)))
            val boxTop = bottom - span.drawable.bounds.height()
            (shown.javaClass.getDeclaredField("bitmap").apply { isAccessible = true }.get(shown) != null) to (bottom > top && boxTop < top + field.height)
        }
    }

    // A note of forty pictures holds only the ones on or near the screen. Every line keeps its
    // picture's space, so the note is as high, and the page where it was, while pictures are let go
    // and decoded again: after a jump to the top, after quick swipes, and when Android asks for
    // memory back.
    @Test
    fun aLongNoteHoldsOnlyThePicturesNearTheScreen() = inEditor((1..40).joinToString("\n") { "line $it\nPHOTO" } + "\nthe end|") {
        fun pictures() = field.let { onMain { picturesNow(it) } }
        fun held() = pictures().count { it.first }
        // every picture in view is held, and there is one
        fun inViewHeld() = pictures().let { all -> all.any { it.second } && all.all { !it.second || it.first } }
        fun height() = field.let { onMain { it.layout.height } }
        val height = height()
        // three view heights of them at most, each a third of a view high or more
        fun assertFewHeld(where: String) = held().let { assertTrue("held $where: $it of 40", it in 1..12) }

        waitFor("the pictures in view, at the end") { inViewHeld() }
        assertFewHeld("at the end")

        // far from everything held so far
        field.let { onMain { it.scrollTo(0, 0) } }
        waitFor("the pictures in view, at the top") { inViewHeld() }
        settle()
        assertEquals("the page stayed at the top", 0, at().scrollY)
        assertFewHeld("at the top")
        assertEquals("the note's height at the top", height, height())

        // quick swipes down the note and back up
        repeat(4) { swipe(0.85f, 0.15f, 40) }
        repeat(2) { swipe(0.15f, 0.85f, 40) }
        settle()
        waitFor("the pictures in view, after quick swipes") { inViewHeld() }
        assertFewHeld("after quick swipes")
        assertEquals("the note's height after quick swipes", height, height())

        val place = at().scrollY
        // What Android tells the editor's screen when it wants memory back, and what is held right
        // after it: read in the same turn of the main thread, since the next draw asks for the
        // pictures near the screen again.
        fun afterTrim(level: Int): List<Pair<Boolean, Boolean>> {
            val field = field
            lateinit var now: List<Pair<Boolean, Boolean>>
            scenario.onActivity {
                it.onTrimMemory(level)
                now = picturesNow(field)
            }
            return now
        }
        // Writer left the screen: only the pictures in view stay
        val hidden = afterTrim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertTrue("some were held off screen", hidden.any { it.first })
        assertTrue("only the pictures in view are held: $hidden", hidden.all { !it.first || it.second })
        // its process may be ended to make room: all of them go
        val background = afterTrim(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals("held once Android may end the process", 0, background.count { it.first })
        // they are back at the next draw, with the page where it was
        // while other pictures' reads are under way, such as slow downloads
        val downloads = java.util.concurrent.CountDownLatch(1)
        repeat(3) { Attachments.readExecutor.execute { downloads.await() } }
        try {
            field.let { onMain { it.invalidate() } }
            waitFor("the pictures in view, after memory was asked back") { inViewHeld() }
        } finally {
            downloads.countDown()
        }
        settle()
        assertEquals("the page after memory was asked back", place, at().scrollY)
        assertEquals("the note's height after memory was asked back", height, height())
    }
}
