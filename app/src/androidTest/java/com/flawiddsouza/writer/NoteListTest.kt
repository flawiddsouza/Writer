package com.flawiddsouza.writer

import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.flawiddsouza.writer.attachments.AttachmentFormat
import com.flawiddsouza.writer.attachments.requireFreshDevice
import com.flawiddsouza.writer.sync.NoteStore
import com.flawiddsouza.writer.sync.SyncManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

// The note list reads no note's text for its cursor, and each row it shows reads only the start of
// its own (EntryCursorAdapter). A row must look as it would with the whole text: the same lines,
// cut at the same places, at the width of the device the test runs on. It adds notes to Writer's own
// database and deletes them again, so it fails while Writer is signed in here (requireFreshDevice).
@RunWith(AndroidJUnit4::class)
class NoteListTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val helper = WriterDatabaseHandler.getInstance(context)

    private fun <T> onMain(block: () -> T): T {
        var value: T? = null
        instrumentation.runOnMainSync { value = block() }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun waitFor(what: String, seconds: Int, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + seconds * 1000L
        while (!condition()) {
            assertTrue("timed out waiting for $what", SystemClock.elapsedRealtime() < until)
            Thread.sleep(100)
        }
    }

    // What a text view shows: each line it has room for, with where it is cut by "…"
    private fun shown(view: TextView): List<String> {
        val layout = view.layout
        return (0 until minOf(layout.lineCount, view.maxLines)).map { line ->
            val text = view.text.substring(layout.getLineStart(line), layout.getLineVisibleEnd(line))
            if (layout.getEllipsisCount(line) > 0) text.take(layout.getEllipsisStart(line)) + "…" else text
        }
    }

    // The row as it was drawn from the note's whole text, laid out at the list's width
    private fun wholeTextRow(list: ListView, title: String, body: String): View {
        val twoLines = title.isNotEmpty() && body.isNotEmpty()
        val row = LayoutInflater.from(list.context).inflate(if (twoLines) R.layout.list_item_2 else R.layout.list_item_1, list, false)
        val whole = AttachmentFormat.withoutKeys(body)!!
        if (twoLines) {
            row.findViewById<TextView>(R.id.text1).text = AttachmentFormat.withoutKeys(title)
            row.findViewById<TextView>(R.id.text2).text = whole.replace("\n", "").replace("\r", "")
        } else {
            row.findViewById<TextView>(R.id.text1).text = if (title.isEmpty()) whole else AttachmentFormat.withoutKeys(title)
        }
        row.measure(View.MeasureSpec.makeMeasureSpec(list.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        row.layout(0, 0, row.measuredWidth, row.measuredHeight)
        return row
    }

    // The row the list's adapter makes for a position, asked as a list asks: the row's type first
    private fun listRow(list: ListView, position: Int): View {
        list.adapter.getItemViewType(position)
        val row = list.adapter.getView(position, null, list)
        row.measure(View.MeasureSpec.makeMeasureSpec(list.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        row.layout(0, 0, row.measuredWidth, row.measuredHeight)
        return row
    }

    private fun lines(row: View) = listOfNotNull(row.findViewById<TextView>(R.id.text1), row.findViewById<TextView?>(R.id.text2)).map { shown(it) }

    @Test
    fun aRowShowsWhatTheNotesWholeTextWould() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        val marker = "list ${System.nanoTime()}"
        val key = AttachmentFormat.newKey()
        val line = AttachmentFormat.referenceLine("photo", key, shape = AttachmentFormat.Shape(1600, 1200))
        val long = "A paragraph that goes on for much longer than a row of the list shows. ".repeat(400)
        val notes = listOf(
            // a brief first line, then a long paragraph
            "Brief first line $marker" to "Shopping\n$long",
            // without a title the row shows the first line, cut by "…" when more follows
            "" to "First line $marker\n$long",
            "" to "$marker $long",
            "" to "$marker one line",
            // images first: each shows as [attachment], never as its key
            "Images first $marker" to "$line\n$line\n$long",
            "" to "$line\n$marker\n$long",
            // a key inside a sentence
            "Key inside $marker" to "see att:$key here, then $long",
            // blank lines and many short lines first
            "Short lines $marker" to "\n\n" + "- a\r\n".repeat(600) + long,
            "Line breaks only $marker" to "\n\n",
            "Only a title $marker" to "",
        )
        val store = NoteStore.get(helper)
        val before = helper.readableDatabase.rawQuery("SELECT coalesce(max(_id), 0) FROM entries", null).use { it.moveToFirst(); it.getLong(0) }
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            for ((title, body) in notes) {
                store.addNote(title, body, null)
                // the list is newest first, by a time in milliseconds
                Thread.sleep(3)
            }
            scenario = ActivityScenario.launch(MainActivity::class.java)
            var activity: MainActivity? = null
            scenario.onActivity { activity = it }
            val list = activity!!.findViewById<ListView>(R.id.mainListView)
            val adapter = activity!!.entryCursorAdapter
            waitFor("the list to show its rows", 10) { onMain { list.childCount > 0 && list.width > 0 } }
            val added = notes.reversed()
            for ((position, note) in added.withIndex()) {
                val (title, body) = note
                onMain {
                    val row = listRow(list, position)
                    val whole = wholeTextRow(list, title, body)
                    val name = title.ifEmpty { body.take(30) }
                    assertEquals(name, lines(whole), lines(row))
                    assertEquals("$name: height", whole.measuredHeight, row.measuredHeight)
                    assertTrue("$name: shows no key", lines(row).flatten().none { it.contains(key.take(6)) })
                }
            }
            // the same rows as the list drew them itself
            onMain {
                val first = list.firstVisiblePosition
                for (index in 0 until list.childCount) {
                    val (title, body) = added.getOrNull(first + index) ?: break
                    assertEquals(title.ifEmpty { body.take(30) }, lines(wholeTextRow(list, title, body)), lines(list.getChildAt(index)))
                }
            }

            // a search fills the same rows
            onMain { adapter.filter.filter(marker) }
            waitFor("the search to show its matches", 10) { onMain { adapter.count == notes.size } }
            onMain {
                for ((position, note) in added.withIndex()) {
                    assertEquals(note.first.ifEmpty { note.second.take(30) }, lines(wholeTextRow(list, note.first, note.second)), lines(listRow(list, position)))
                }
            }

            // a note deleted since the list was read, such as by sync, shows as a row without text
            // rather than failing
            onMain {
                val gone = adapter.getItemId(added.size - 1)
                adapter.swapCursor(activity!!.createEntriesCursor())?.close()
                val position = (0 until adapter.count).first { adapter.getItemId(it) == gone }
                helper.writableDatabase.delete("entries", "_id = ?", arrayOf(gone.toString()))
                assertEquals(listOf(listOf("Brief first line $marker")), lines(listRow(list, position)))
            }
        } finally {
            scenario?.close()
            helper.writableDatabase.delete("entries", "_id > ?", arrayOf(before.toString()))
        }
    }

    // A tap on an item of the action bar's menu. What it returns says nothing: the list answers
    // false for the cancel item although it acts on it.
    private fun menuAction(activity: MainActivity, id: Int) = onMain { activity.findViewById<Toolbar>(R.id.toolbar).menu.performIdentifierAction(id, 0) }.let { }

    // Android may end the list while a note is open over it and make it again on Back, such as
    // after it ended Writer's process in the background. The list comes back as it was left: the
    // category, the search with its text, and the place it was scrolled to.
    @Test
    fun theListComesBackAsItWasLeft() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        val marker = "back ${System.nanoTime()}"
        val store = NoteStore.get(helper)
        val before = helper.readableDatabase.rawQuery("SELECT coalesce(max(_id), 0) FROM entries", null).use { it.moveToFirst(); it.getLong(0) }
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            store.addCategory("Category $marker")
            val (category, categorySyncId) = helper.readableDatabase.rawQuery("SELECT _id, sync_id FROM categories WHERE name = ?", arrayOf("Category $marker")).use { it.moveToFirst(); it.getLong(0) to it.getString(1) }
            // 80 notes in the category, every second one a match for the search, and 2 in Main
            for (n in 1..80) {
                store.addNote("Note $n $marker" + if (n % 2 == 0) " pear" else "", "text of note $n", categorySyncId)
            }
            store.addNote("In Main 1 $marker", "", null)
            store.addNote("In Main 2 $marker pear", "", null)

            // As after a finger scrolled the list. Outside touch mode setSelectionFromTop selects its
            // row, and a list with a selected row comes back by that row instead of by its place.
            instrumentation.setInTouchMode(true)
            val launched = ActivityScenario.launch(MainActivity::class.java)
            scenario = launched
            fun activity(): MainActivity {
                lateinit var found: MainActivity
                launched.onActivity { found = it }
                return found
            }
            fun list() = activity().findViewById<ListView>(R.id.mainListView)
            fun count() = activity().let { onMain { it.entryCursorAdapter.count } }
            fun searchBox() = activity().let { onMain { it.supportActionBar!!.customView as? EditText } }
            // the note at the top of the list, and how far its row is scrolled out
            fun place() = list().let { onMain { it.adapter.getItemId(it.firstVisiblePosition) to it.getChildAt(0).top } }

            val first = activity()
            val drawer = first.findViewById<ListView>(R.id.navList)
            onMain {
                val position = (0 until drawer.adapter.count).first { drawer.adapter.getItemId(it) == category }
                drawer.performItemClick(null, position, category)
            }
            waitFor("the category's notes", 10) { count() == 80 }
            menuAction(first, R.id.action_search)
            val box = searchBox()!!
            onMain { box.setText("pear") }
            waitFor("the search's matches", 10) { count() == 40 }
            list().let { onMain { it.setSelectionFromTop(23, -17) } }
            waitFor("the list to scroll", 10) { list().let { onMain { it.firstVisiblePosition == 23 && it.childCount > 0 && !it.isLayoutRequested } } }
            val left = place()
            assertEquals(-17, left.second)

            launched.recreate()
            waitFor("the list made again", 10) { list().let { onMain { it.childCount > 0 && !it.isLayoutRequested } } }
            assertTrue("the list was made again", activity() !== first)
            assertEquals("the search box's text", "pear", searchBox()?.text?.toString())
            assertEquals("notes of the category that match the search", 40, count())
            assertEquals("the note at the top and how far it is scrolled", left, place())
            // onResume reads the list again, in the background while a search is on: still there after it
            Thread.sleep(1500)
            assertEquals("notes after the list was read again", 40, count())
            assertEquals("the place after the list was read again", left, place())

            // the search goes, the category stays
            menuAction(activity(), R.id.action_cancel_search)
            waitFor("the category's notes without the search", 10) { count() == 80 }
            launched.recreate()
            waitFor("the list made again without a search", 10) { list().let { onMain { it.childCount > 0 } } }
            assertEquals("no search box", null, searchBox())
            assertEquals("the category's notes", 80, count())

            // a category deleted while the list was stopped, such as by sync: Main, not an empty list
            launched.moveToState(Lifecycle.State.CREATED)
            store.deleteCategory(category)
            launched.recreate()
            launched.moveToState(Lifecycle.State.RESUMED)
            waitFor("Main's notes", 10) { count() == 2 }
        } finally {
            scenario?.close()
            helper.writableDatabase.delete("entries", "_id > ?", arrayOf(before.toString()))
            helper.writableDatabase.delete("categories", "name = ?", arrayOf("Category $marker"))
        }
    }

    // Started by the icon, the list hands on to one Writer starts itself, which Android makes again
    // without its white start-up window. Back leaves Writer with that list as it is, and the icon
    // brings the same one back.
    @Test
    fun startedByTheIconTheListStaysOneAndOutlivesBack() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        fun started() {
            // the shell is another app to Writer, as the launcher is
            instrumentation.uiAutomation.executeShellCommand("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f 0x10200000 -n ${context.packageName}/com.flawiddsouza.writer.MainActivity").close()
        }
        fun shown() = onMain { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().singleOrNull() }
        started()
        waitFor("the list", 20) { shown()?.intent?.getBooleanExtra("ownList", false) == true }
        val list = shown()!!
        try {
            assertTrue("it is the only screen of its task", list.isTaskRoot)
            onMain { list.onBackPressedDispatcher.onBackPressed() }
            waitFor("Back to leave Writer", 10) { shown() == null }
            assertFalse("Back closed the list", list.isFinishing)
            started()
            waitFor("the list again", 20) { shown() != null }
            assertTrue("another list was started", shown() === list)
        } finally {
            onMain { list.finish() }
        }
    }

    // A note pasted into the search box by mistake ends neither the list nor its next start
    @Test
    fun aLongTextInTheSearchBoxOutlivesTurningThePhone() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        instrumentation.setInTouchMode(true)
        ActivityScenario.launch(MainActivity::class.java).use { launched ->
            fun activity(): MainActivity {
                lateinit var found: MainActivity
                launched.onActivity { found = it }
                return found
            }
            menuAction(activity(), R.id.action_search)
            val first = activity()
            onMain { (first.supportActionBar!!.customView as EditText).text.append("\u00fc%pasted ".repeat(40_000)) }
            Thread.sleep(500)
            launched.recreate()
            assertTrue("the list was made again", activity() !== first)
            assertEquals("the search box's text", 5000, activity().let { onMain { (it.supportActionBar!!.customView as EditText).length() } })
            // leaving Writer sends the state to Android
            launched.moveToState(Lifecycle.State.CREATED)
            Thread.sleep(1500)
            launched.moveToState(Lifecycle.State.RESUMED)
        }
    }
}
