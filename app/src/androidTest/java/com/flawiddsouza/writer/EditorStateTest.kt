package com.flawiddsouza.writer

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import android.os.SystemClock
import android.widget.EditText
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.flawiddsouza.writer.attachments.NoteEditText
import com.flawiddsouza.writer.attachments.requireFreshDevice
import com.flawiddsouza.writer.sync.NoteStore
import com.flawiddsouza.writer.sync.SyncManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

// Android may end the editor while Writer is in the background and make it again when the user
// comes back. The note comes back whole: the text with what was typed and not saved yet, the title,
// the cursor and the place it was scrolled to. Android carries a stopped screen's saved state in one
// message of about half a megabyte at most and ends the app when the state is larger, so the note's
// text must not be in it, however long the note is (NoteDrafts). It adds notes to Writer's own
// database and deletes them again, so it fails while Writer is signed in here (requireFreshDevice).
@RunWith(AndroidJUnit4::class)
class EditorStateTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val helper = WriterDatabaseHandler.getInstance(context)
    private val draftFiles = File(context.noBackupFilesDir, "note-drafts")

    // half of what Android's message for a stopped screen's state holds
    private val stateBytesAllowed = 250_000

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

    private fun activity(scenario: ActivityScenario<EditorActivity>): EditorActivity {
        lateinit var found: EditorActivity
        scenario.onActivity { found = it }
        return found
    }

    private fun note(activity: EditorActivity) = activity.findViewById<NoteEditText>(R.id.editText)
    private fun title(activity: EditorActivity) = activity.supportActionBar!!.customView.findViewById<EditText>(R.id.actionBarTitle)

    // How large the saved state is that Android would carry for the screen as it is now. Asking for it
    // takes away the screen's Back handler, so make the screen again before going Back.
    private fun stateBytes(activity: EditorActivity): Int {
        val state = Bundle()
        onMain { instrumentation.callActivityOnSaveInstanceState(activity, state) }
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(state)
            return parcel.dataSize()
        } finally {
            parcel.recycle()
        }
    }

    private fun maxId() = helper.readableDatabase.rawQuery("SELECT coalesce(max(_id), 0) FROM entries", null).use { it.moveToFirst(); it.getLong(0) }
    private fun saved(id: Long) = helper.readableDatabase.rawQuery("SELECT title, body FROM entries WHERE _id = ?", arrayOf(id.toString())).use {
        if (it.moveToFirst()) it.getString(0) to it.getString(1) else null
    }

    private fun open(id: Long?): ActivityScenario<EditorActivity> {
        val intent = Intent(context, EditorActivity::class.java).putExtra("edit", id != null).putExtra("activeCategory", -1L)
        id?.let { intent.putExtra("id", it) }
        return ActivityScenario.launch(intent)
    }

    private fun parcelled(state: Bundle): ByteArray {
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(state)
            return parcel.marshall()
        } finally {
            parcel.recycle()
        }
    }

    // The screen made again from the state it left when it was stopped, as after Android ended Writer.
    // Stopping it sends that state to Android as leaving the app does: the step that ended Writer on a
    // state too large. recreate() alone would hand over a second state, saved as for turning the phone,
    // so the first one, through a parcel and back, takes its place. Writer's process stays the same
    // here, where Android really ends it.
    private fun endedAndMadeAgain(scenario: ActivityScenario<EditorActivity>): EditorActivity {
        val before = activity(scenario)
        var left: ByteArray? = null
        val application = context.applicationContext as Application
        val callbacks = object : LifecycleCallbacks() {
            override fun onActivityPostSaveInstanceState(activity: Activity, outState: Bundle) {
                if (activity === before && !activity.isChangingConfigurations) left = parcelled(outState)
            }

            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                val parcel = Parcel.obtain()
                try {
                    parcel.unmarshall(left!!, 0, left!!.size)
                    parcel.setDataPosition(0)
                    savedInstanceState!!.clear()
                    savedInstanceState.classLoader = context.classLoader
                    savedInstanceState.putAll(parcel.readBundle(context.classLoader)!!)
                } finally {
                    parcel.recycle()
                }
            }
        }
        application.registerActivityLifecycleCallbacks(callbacks)
        try {
            scenario.moveToState(Lifecycle.State.CREATED)
            // the state leaves a moment after the stop
            Thread.sleep(1500)
            assertTrue("the stopped editor's state is ${left!!.size} bytes", left!!.size < 400_000)
            scenario.recreate()
        } finally {
            application.unregisterActivityLifecycleCallbacks(callbacks)
        }
        scenario.moveToState(Lifecycle.State.RESUMED)
        val after = activity(scenario)
        assertTrue("the editor was made again", after !== before)
        waitFor("the note laid out", 20) { onMain { note(after).layout != null && !note(after).isLayoutRequested } }
        return after
    }

    private open class LifecycleCallbacks : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    @Test
    fun aLongNoteComesBackWholeWithItsUnsavedTyping() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        val marker = "long ${System.nanoTime()}"
        val before = maxId()
        var scenario: ActivityScenario<EditorActivity>? = null
        try {
            // 300,000 characters, with a character outside ASCII in every line
            val body = (1..10_000).joinToString("\n") { "line $it of the long n\u00f6te".padEnd(29, '.') }
            assertEquals(299_999, body.length)
            NoteStore.get(helper).addNote(marker, body, null)
            val id = maxId()
            assertNotEquals(before, id)
            onMain { draftFiles.listFiles()?.forEach { it.delete() } }

            val launched = open(id)
            scenario = launched
            val first = activity(launched)
            waitFor("the note laid out", 20) { onMain { note(first).layout != null } }
            // typing in the title and in the middle of the note, the cursor left a few lines further
            val at = body.indexOf("line 5000 ") + "line 5000 ".length
            val cursor = body.indexOf("line 5004 ") + " typed and not saved".length
            val typed = body.substring(0, at) + " typed and not saved" + body.substring(at)
            onMain {
                title(first).append(" changed")
                note(first).text!!.insert(at, " typed and not saved")
                note(first).requestFocus()
                note(first).setSelection(cursor)
            }
            // the page scrolled to a few lines above the cursor, as a finger leaves it
            onMain { note(first).let { it.scrollTo(0, it.layout.getLineTop(it.layout.getLineForOffset(cursor) - 3) + 7) } }
            Thread.sleep(500)
            val scrolled = onMain { note(first).scrollY }
            assertTrue("the page is scrolled, to $scrolled", scrolled > 100_000)
            val bytes = stateBytes(first)
            assertTrue("the saved state of a note of 300,000 characters is $bytes bytes", bytes < stateBytesAllowed)

            val second = endedAndMadeAgain(launched)
            assertEquals("the note with its unsaved typing", typed, onMain { note(second).text.toString() })
            assertEquals("the title with its unsaved typing", "$marker changed", onMain { title(second).text.toString() })
            assertEquals("the cursor", cursor to cursor, onMain { note(second).selectionStart to note(second).selectionEnd })
            waitFor("the page back at its place, $scrolled", 10) { onMain { note(second).scrollY } == scrolled }
            assertEquals("nothing is saved before Back", marker to body, saved(id))

            // A long text put in at once, as a paste does, is in the undo history, which is part of
            // the field's own saved state.
            val pasted = "pasted line\n".repeat(20_000)
            onMain { note(second).text!!.insert(0, pasted) }
            val bytesAfterPaste = stateBytes(second)
            assertTrue("the saved state after 240,000 characters were put in is $bytesAfterPaste bytes", bytesAfterPaste < stateBytesAllowed)
            onMain { note(second).setSelection(pasted.length + cursor) }
            Thread.sleep(500)
            // the page scrolled away from the cursor
            onMain { note(second).let { it.scrollTo(0, it.layout.getLineTop(9_000) + 7) } }
            Thread.sleep(500)
            val scrolledAway = onMain { note(second).scrollY }

            val third = endedAndMadeAgain(launched)
            assertEquals("the note after the long text was put in", pasted + typed, onMain { note(third).text.toString() })
            assertEquals("the cursor", pasted.length + cursor, onMain { note(third).selectionStart })
            waitFor("the page back at its place, $scrolledAway", 10) { onMain { note(third).scrollY } == scrolledAway }

            // Back saves the note, and its draft goes
            onMain { third.onBackPressedDispatcher.onBackPressed() }
            assertEquals("$marker changed" to pasted + typed, saved(id))
            assertEquals("drafts left after the note was saved", emptyList<String>(), draftFiles.list()?.toList() ?: emptyList<String>())
        } finally {
            scenario?.close()
            helper.writableDatabase.delete("entries", "_id > ?", arrayOf(before.toString()))
        }
    }

    @Test
    fun aNewNoteComesBackWithWhatWasTyped() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        val marker = "new ${System.nanoTime()}"
        val before = maxId()
        var scenario: ActivityScenario<EditorActivity>? = null
        try {
            val launched = open(null)
            scenario = launched
            val first = activity(launched)
            onMain {
                title(first).setText(marker)
                note(first).setText("first line\nsecond line")
                note(first).setSelection(5)
            }
            val second = endedAndMadeAgain(launched)
            assertEquals("first line\nsecond line", onMain { note(second).text.toString() })
            assertEquals(marker, onMain { title(second).text.toString() })
            assertEquals(5, onMain { note(second).selectionStart })
            assertEquals("nothing is saved before Back", before, maxId())

            onMain { second.onBackPressedDispatcher.onBackPressed() }
            assertEquals(marker to "first line\nsecond line", saved(maxId()))
        } finally {
            scenario?.close()
            helper.writableDatabase.delete("entries", "_id > ?", arrayOf(before.toString()))
        }
    }

    // A change from another device while the note is open in the background: Back merges it with what
    // was typed, as it does when Android did not end Writer.
    @Test
    fun aChangeFromElsewhereIsMergedWithWhatWasTyped() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        val marker = "merged ${System.nanoTime()}"
        val before = maxId()
        var scenario: ActivityScenario<EditorActivity>? = null
        try {
            NoteStore.get(helper).addNote(marker, "first\nsecond\nthird", null)
            val id = maxId()
            val launched = open(id)
            scenario = launched
            onMain { note(activity(launched)).text!!.append(" typed") }
            helper.writableDatabase.execSQL("UPDATE entries SET body = ? WHERE _id = ?", arrayOf<Any>("first changed\nsecond\nthird", id))
            val second = endedAndMadeAgain(launched)
            assertEquals("first\nsecond\nthird typed", onMain { note(second).text.toString() })
            onMain { second.onBackPressedDispatcher.onBackPressed() }
            assertEquals(marker to "first changed\nsecond\nthird typed", saved(id))
            assertEquals("no conflict copy", id, maxId())
        } finally {
            scenario?.close()
            helper.writableDatabase.delete("entries", "_id > ?", arrayOf(before.toString()))
        }
    }

    // With the disk full, what was typed comes back all the same, after turning the phone and after
    // Android ended Writer, and never the older typing of a draft written before the disk was full.
    @Test
    fun aDraftThatCannotBeWrittenLosesNoTyping() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        val marker = "full ${System.nanoTime()}"
        val before = maxId()
        var scenario: ActivityScenario<EditorActivity>? = null
        try {
            // words in no order, which compress about as well as real text, as long as the
            // longest note that 1.2.0 could leave
            val random = java.util.Random(1)
            val words = List(2000) { (1..2 + random.nextInt(8)).map { 'a' + random.nextInt(26) }.joinToString("") }
            val body = buildString { while (length < 165_000) append(words[random.nextInt(words.size)]).append(if (random.nextInt(12) == 0) "\n" else " ") }
            NoteStore.get(helper).addNote(marker, body, null)
            val id = maxId()
            val launched = open(id)
            scenario = launched
            onMain { note(activity(launched)).text!!.append("one") }
            endedAndMadeAgain(launched)
            assertEquals("the draft of the first stop", 1, draftFiles.list()?.size)
            // nothing can be written any more, and the older draft can still be read
            assertTrue(draftFiles.setWritable(false))

            onMain { note(activity(launched)).text!!.append(", two") }
            val first = activity(launched)
            launched.recreate()
            assertTrue("the editor was made again", activity(launched) !== first)
            assertEquals("after turning the phone", body + "one, two", onMain { note(activity(launched)).text.toString() })

            onMain { title(activity(launched)).append(" changed") }
            onMain { note(activity(launched)).text!!.append(", three") }
            val last = endedAndMadeAgain(launched)
            assertEquals("after Android ended Writer", body + "one, two, three", onMain { note(last).text.toString() })
            assertTrue(draftFiles.setWritable(true))
            onMain { last.onBackPressedDispatcher.onBackPressed() }
            assertEquals("$marker changed" to body + "one, two, three", saved(id))
        } finally {
            draftFiles.setWritable(true)
            scenario?.close()
            helper.writableDatabase.delete("entries", "_id > ?", arrayOf(before.toString()))
        }
    }

    // Random letters hardly compress. With the disk full they do not fit the state, and must not end
    // Writer by being put there: what comes back is the note as saved.
    @Test
    fun aTextThatHardlyCompressesNeverMakesTheStateTooLarge() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        val marker = "random ${System.nanoTime()}"
        val before = maxId()
        var scenario: ActivityScenario<EditorActivity>? = null
        try {
            val random = java.util.Random(1)
            fun letters(count: Int) = String(CharArray(count) { "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"[random.nextInt(52)] })
            val body = List(3_000) { letters(99) }.joinToString("\n", postfix = "\n")
            assertEquals(300_000, body.length)
            NoteStore.get(helper).addNote(marker, body, null)
            val id = maxId()
            val launched = open(id)
            scenario = launched
            // with room on the disk, the note and a long random paste come back, beside a title as long
            // as Android lets it be
            val typed = List(3_000) { letters(99) }.joinToString("\n")
            onMain {
                note(activity(launched)).text!!.append(typed)
                title(activity(launched)).setText(letters(300_000))
            }
            val longTitle = onMain { title(activity(launched)).text.toString() }
            assertEquals("Android cuts a field of one line, which is why no title fills the state", 5000, longTitle.length)
            val second = endedAndMadeAgain(launched)
            assertTrue("the note", body + typed == onMain { note(second).text.toString() })
            assertTrue("the title", longTitle == onMain { title(second).text.toString() })
            onMain { title(second).setText(marker) }

            // without room, and without a draft from before
            onMain { draftFiles.listFiles()?.forEach { it.delete() } }
            draftFiles.mkdirs()
            assertTrue(draftFiles.setWritable(false))
            val third = endedAndMadeAgain(launched)
            assertTrue("the note as saved", body == onMain { note(third).text.toString() })
        } finally {
            draftFiles.setWritable(true)
            scenario?.close()
            draftFiles.listFiles()?.forEach { it.delete() }
            helper.writableDatabase.delete("entries", "_id > ?", arrayOf(before.toString()))
        }
    }

    // A long text pasted over the note by mistake can be undone after turning the phone
    @Test
    fun aLongPasteIsUndoneAfterTurningThePhone() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        var scenario: ActivityScenario<EditorActivity>? = null
        try {
            val launched = open(null)
            scenario = launched
            val first = activity(launched)
            onMain { note(first).text!!.append("the note") }
            Thread.sleep(300)
            onMain { note(first).text!!.replace(0, "the note".length, "pasted line\n".repeat(10_000)) }
            launched.recreate()
            val second = activity(launched)
            assertTrue("the editor was made again", second !== first)
            assertEquals(120_000, onMain { note(second).length() })
            onMain { note(second).onTextContextMenuItem(android.R.id.undo) }
            val undone = onMain { note(second).text.toString() }
            assertTrue("undo leaves ${undone.length} characters", undone.length <= "the note".length)
            onMain { note(second).setText("") }
        } finally {
            scenario?.close()
            draftFiles.listFiles()?.forEach { it.delete() }
        }
    }

    // Back with a save that fails keeps the note open with its text, instead of closing over it.
    @Test
    fun aNoteThatCannotBeSavedStaysOpen() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        val marker = "unsaved ${System.nanoTime()}"
        val before = maxId()
        var scenario: ActivityScenario<EditorActivity>? = null
        try {
            NoteStore.get(helper).addNote(marker, "saved", null)
            val id = maxId()
            val launched = open(id)
            scenario = launched
            val editor = activity(launched)
            onMain { note(editor).text!!.append(" and typed") }
            helper.writableDatabase.execSQL("CREATE TEMP TRIGGER no_space BEFORE UPDATE ON entries BEGIN SELECT RAISE(ABORT, 'full'); END")
            onMain { editor.onBackPressedDispatcher.onBackPressed() }
            assertFalse("the editor closed", editor.isFinishing)
            assertEquals("saved and typed", onMain { note(editor).text.toString() })
            assertEquals(marker to "saved", saved(id))
            helper.writableDatabase.execSQL("DROP TRIGGER no_space")
            onMain { editor.onBackPressedDispatcher.onBackPressed() }
            assertTrue("the editor closed", editor.isFinishing)
            assertEquals(marker to "saved and typed", saved(id))
        } finally {
            helper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS no_space")
            scenario?.close()
            helper.writableDatabase.delete("entries", "_id > ?", arrayOf(before.toString()))
        }
    }

    // A draft whose editor is gone goes when the list starts new. The draft of a note that is open
    // stays when a list starts over it, as an installer's Open button does, and when a second window
    // of Writer starts.
    @Test
    fun aListThatStartsNewDeletesOnlyDraftsNobodyHasOpen() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        fun left() = draftFiles.list()?.toList() ?: emptyList<String>()
        NoteDrafts.of(context).save("left", NoteDraft("text", null))
        val editor = open(null)
        try {
            for ((flags, tasks) in listOf(0 to 1, (Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK) to 2)) {
                val open = activity(editor)
                onMain { open.startActivity(Intent(open, MainActivity::class.java).addFlags(flags)) }
                fun list() = onMain { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().singleOrNull() }
                waitFor("the list", 20) { list() != null }
                assertEquals("windows of Writer", tasks, context.getSystemService(ActivityManager::class.java).appTasks.size)
                assertEquals(tasks == 2, list()!!.isTaskRoot)
                assertTrue("a list deleted the draft of an open note, with $tasks windows", "left" in left())
                val started = list()!!
                onMain { if (tasks == 2) started.finishAndRemoveTask() else started.finish() }
                waitFor("the note again", 20) { onMain { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).any { it === open } } }
            }
        } finally {
            editor.close()
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                waitFor("the draft nobody has open to go", 10) { "left" !in left() }
            }
        } finally {
            NoteDrafts.of(context).deleteAll()
        }
    }

    // A draft that is gone when the editor is made again, such as after signing out deleted this
    // device's notes: the note as it is saved, not an empty one that Back would save over it.
    @Test
    fun withoutItsDraftTheNoteComesBackAsSaved() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        val marker = "gone ${System.nanoTime()}"
        val before = maxId()
        var scenario: ActivityScenario<EditorActivity>? = null
        try {
            NoteStore.get(helper).addNote(marker, "the saved text", null)
            val id = maxId()
            val launched = open(id)
            scenario = launched
            val first = activity(launched)
            onMain { note(first).text!!.append(" and typing") }
            // recreate() saves the state just before it makes the screen again, so the draft goes
            // between the two
            var deleted = 0
            val application = context.applicationContext as Application
            val deleter = object : LifecycleCallbacks() {
                override fun onActivityPostSaveInstanceState(activity: Activity, outState: Bundle) {
                    draftFiles.listFiles()?.forEach { if (it.delete()) deleted++ }
                }
            }
            application.registerActivityLifecycleCallbacks(deleter)
            try {
                launched.recreate()
            } finally {
                application.unregisterActivityLifecycleCallbacks(deleter)
            }
            assertEquals("the draft was written and deleted", 1, deleted)
            val second = activity(launched)
            assertTrue("the editor was made again", second !== first)
            assertEquals("the saved text", onMain { note(second).text.toString() })
            // the undo history of the typing that is gone must not touch the text that is there
            onMain { note(second).onTextContextMenuItem(android.R.id.undo) }
            assertEquals("the saved text", onMain { note(second).text.toString() })

            onMain { second.onBackPressedDispatcher.onBackPressed() }
            assertEquals(marker to "the saved text", saved(id))
        } finally {
            scenario?.close()
            helper.writableDatabase.delete("entries", "_id > ?", arrayOf(before.toString()))
        }
    }
}
