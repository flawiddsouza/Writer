package com.flawiddsouza.writer.attachments

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.job.JobScheduler
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.flawiddsouza.writer.EditorActivity
import com.flawiddsouza.writer.R
import com.flawiddsouza.writer.ShareActivity
import com.flawiddsouza.writer.WriterDatabaseHandler
import com.flawiddsouza.writer.sync.NoteStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// The share target's "Add to an existing note": the line goes in after the shared file is copied,
// and meanwhile the note can change. AGENTS.md in the quick-note repository (a line put in after a
// wait) and in Writer (an action on a note's id handles the row being gone, with a message).
@RunWith(AndroidJUnit4::class)
class DeviceShareTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val helper = WriterDatabaseHandler.getInstance(context)
    private val notes = NoteStore.get(helper)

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

    // the dialog item on the screen showing exactly `text`, read through the accessibility service
    // the tests run as. Only a dialog's list item, since the open editor's title can show the same text.
    private fun node(text: String): AccessibilityNodeInfo? {
        val automation = instrumentation.uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        return automation.windows.firstNotNullOfOrNull { window ->
            window.root?.findAccessibilityNodeInfosByText(text)?.firstOrNull {
                // refreshed, since a node read from the cache can lack the list's click action
                it.text?.toString() == text && it.viewIdResourceName == "android:id/text1" && it.refresh()
            }
        }
    }

    // taps a dialog's item, as a user does
    private fun tap(text: String) = waitFor("\"$text\" to be tapped", 10) {
        var target = node(text)
        while (target != null && !target.isClickable) {
            target = target.parent
        }
        target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun body(localId: Long): String? =
        helper.readableDatabase.rawQuery("SELECT body FROM entries WHERE _id = ?", arrayOf(localId.toString())).use { if (it.moveToFirst()) it.getString(0) else null }

    private fun idsByTitle(title: String): List<Long> =
        helper.readableDatabase.rawQuery("SELECT _id FROM entries WHERE title = ?", arrayOf(title)).use { buildList { while (it.moveToNext()) add(it.getLong(0)) } }

    // notes from `fromId` on holding `text`. A deleted note's id can be given again.
    private fun bodiesHolding(text: String, fromId: Long): List<String> =
        helper.readableDatabase.rawQuery("SELECT body FROM entries WHERE _id >= ? AND instr(body, ?) > 0", arrayOf(fromId.toString(), text))
            .use { buildList { while (it.moveToNext()) add(it.getString(0)) } }

    // A note titled with a marker no other note has, holding "first line", and a photo in
    // MediaStore, a content URI with its type, as a gallery shares one. Signed in on a server the
    // device cannot reach. Notes and attachments the test made go after.
    private fun withNoteAndPhoto(block: (marker: String, localId: Long, photo: Uri) -> Unit) = signedInWithoutServer(context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        requireFreshDevice(scheduler.getPendingJob(7301) == null, "Writer has an upload job pending here")
        val marker = "share check ${System.nanoTime()}"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "share-check.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/device-check")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val photo = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)!!
        val entriesBefore = Attachments.store.allEntries().map { it.id }.toSet()
        val notesBefore = helper.readableDatabase.rawQuery("SELECT _id FROM entries", null).use { buildSet { while (it.moveToNext()) add(it.getLong(0)) } }
        try {
            resolver.openOutputStream(photo)!!.use { Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }.compress(Bitmap.CompressFormat.PNG, 100, it) }
            resolver.update(photo, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            notes.addNote(marker, "first line", null)
            block(marker, idsByTitle(marker).single(), photo)
        } finally {
            (Attachments.store.allEntries().map { it.id } - entriesBefore).forEach { Attach.cancel(it) }
            scheduler.cancel(7301)
            // a failed delete leaves a photo on the test device, and must not hide the test's own failure
            runCatching { resolver.delete(photo, null, null) }.exceptionOrNull()?.let { Log.w("WriterDeviceCheck", "Could not delete the shared photo", it) }
            // notes this test made have never reached a server, so they leave no tombstone
            val db = helper.writableDatabase
            db.rawQuery("SELECT _id FROM entries", null).use { buildList { while (it.moveToNext()) add(it.getLong(0)) } }
                .filter { it !in notesBefore }
                .forEach { db.delete("entries", "_id = ?", arrayOf(it.toString())) }
        }
    }

    // Shares `photo` to Writer and adds it to the note titled `marker`, as a user does, and runs
    // `during` while the photo is copied, before its line goes in. Returns what the device said
    // once the line went in.
    private fun shareToNote(marker: String, photo: Uri, during: () -> Unit): String {
        val copying = CountDownLatch(1)
        val release = CountDownLatch(1)
        val normal = Attach.workOutput
        Attach.workOutput = { file ->
            copying.countDown()
            release.await(30, TimeUnit.SECONDS)
            normal(file)
        }
        // Started as another app's share starts it, on top of what Writer shows. ActivityScenario
        // would clear Writer's task first, the open editor with it.
        val share = Intent(context, ShareActivity::class.java)
            .setAction(Intent.ACTION_SEND)
            .setType("image/png")
            .putExtra(Intent.EXTRA_STREAM, photo)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(share)
        try {
            tap("Add to an existing note")
            tap(marker)
            assertTrue("the photo is copied", copying.await(30, TimeUnit.SECONDS))
            during()
            val said = instrumentation.uiAutomation.executeAndWaitForEvent(
                { release.countDown() },
                // a toast, not the upload job's notification
                { it.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && it.className?.toString() == android.widget.Toast::class.java.name },
                30_000,
            )
            waitFor("the share to close by itself", 10) { onMain { shareActivities() }.isEmpty() }
            // the toast's text, then the app's name
            return said.text.first().toString()
        } finally {
            release.countDown()
            Attach.workOutput = normal
            onMain { shareActivities().forEach { it.finish() } }
        }
    }

    // the share target's activities still open. Call on the main thread.
    private fun shareActivities(): List<ShareActivity> =
        Stage.values().filter { it != Stage.DESTROYED }
            .flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }
            .filterIsInstance<ShareActivity>()
            .filter { !it.isFinishing }

    // "Add to which note?" has a search box that matches as the note list's search does, and Back
    // there returns to the first step rather than closing the share.
    @Test
    fun theNoteListSearchesAndBackReturnsToTheFirstStep() = withNoteAndPhoto { marker, _, photo ->
        val other = "other note ${System.nanoTime()}"
        notes.addNote(other, "", null)
        val share = Intent(context, ShareActivity::class.java)
            .setAction(Intent.ACTION_SEND)
            .setType("image/png")
            .putExtra(Intent.EXTRA_STREAM, photo)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(share)
        try {
            tap("Add to an existing note")
            waitFor("the list", 10) { node(marker) != null && node(other) != null }
            val search = waitForSearchBox()
            // the marker's distinct end, in capitals: ASCII letters match either way
            val query = "CHECK " + marker.substringAfterLast(' ')
            assertTrue(search.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
            }))
            waitFor("only the matching note", 10) { node(marker) != null && node(other) == null }
            fun back() = instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            back()
            // a keyboard on screen takes the first Back
            val firstStep = runCatching { waitFor("the first step again", 3) { node("Add to an existing note") != null } }
            if (firstStep.isFailure) {
                back()
                waitFor("the first step again", 10) { node("Add to an existing note") != null }
            }
            assertTrue("the share is still open", onMain { shareActivities() }.isNotEmpty())
        } finally {
            onMain { shareActivities().forEach { it.finish() } }
        }
    }

    // the search box on the screen, an editable field whose hint is "Search notes"
    private fun waitForSearchBox(): AccessibilityNodeInfo {
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isEditable && node.hintText?.toString() == "Search notes") return node
            return (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it)) }
        }
        var box: AccessibilityNodeInfo? = null
        waitFor("the search box", 10) {
            box = instrumentation.uiAutomation.windows.firstNotNullOfOrNull { find(it.root) }
            box != null
        }
        return box!!
    }

    // Sync or the note list deleting the chosen note while the photo is copied: the device says so,
    // and a new note holds the line.
    @Test
    fun aNoteDeletedWhileTheShareCopiesSaysSoAndANewNoteHoldsTheLine() = withNoteAndPhoto { marker, localId, photo ->
        val said = shareToNote(marker, photo) { notes.deleteNote(localId) }
        assertEquals("That note was deleted, so a new note holds the attachments.", said)
        assertEquals("the chosen note stays deleted", emptyList<Long>(), idsByTitle(marker))
        val holding = bodiesHolding("](att:", localId)
        assertEquals("one new note holds the line: $holding", 1, holding.size)
        val body = holding.single()
        val line = AttachmentFormat.referenceLines(body).single().let { body.substring(it.start, it.end) }
        assertEquals("the new note holds only the line", line, body)
    }

    // The chosen note open in the editor, and typed in at its end, where the editor puts the
    // cursor, while the photo is copied: once the editor saves, the note holds both the typed text
    // and the line, with no conflict copy.
    @Test
    fun aNoteEditedWhileTheShareCopiesKeepsBothTexts() = withNoteAndPhoto { marker, localId, photo ->
        val editor = ActivityScenario.launch<EditorActivity>(
            Intent(context, EditorActivity::class.java).putExtra("edit", true).putExtra("id", localId).putExtra("activeCategory", 1L)
        )
        try {
            lateinit var field: NoteEditText
            editor.onActivity { field = it.findViewById(R.id.editText) }
            assertEquals("first line", onMain { field.text.toString() })
            val said = shareToNote(marker, photo) {
                onMain { field.text!!.insert(field.selectionEnd, " typed") }
            }
            assertEquals("Added to the note", said)
            val appended = body(localId)!!
            val line = AttachmentFormat.referenceLines(appended).single().let { appended.substring(it.start, it.end) }
            assertEquals("first line\n$line", appended)

            // back in front once the share closed, where the back key saves it
            waitFor("the editor to be back in front", 10) { editor.state == Lifecycle.State.RESUMED }
            assertEquals("first line typed", onMain { field.text.toString() })
            // saves on the main thread before this returns
            editor.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            assertEquals("first line typed\n$line", body(localId))
            assertEquals("no conflict copy", emptyList<Long>(), idsByTitle(NoteStore.conflictTitle(marker)))
        } finally {
            editor.close()
        }
    }

    // The chosen note open in the editor, typed in, and closed with Back while the photo is copied,
    // as a user does who goes back to Writer meanwhile: the editor saves what was typed, then the
    // line lands after it, with no text lost and no conflict copy.
    @Test
    fun aNoteClosedWhileTheShareCopiesKeepsTheTypingAndTheLine() = withNoteAndPhoto { marker, localId, photo ->
        val editor = ActivityScenario.launch<EditorActivity>(
            Intent(context, EditorActivity::class.java).putExtra("edit", true).putExtra("id", localId).putExtra("activeCategory", 1L)
        )
        try {
            lateinit var field: NoteEditText
            editor.onActivity { field = it.findViewById(R.id.editText) }
            assertEquals("first line", onMain { field.text.toString() })
            val said = shareToNote(marker, photo) {
                onMain { field.text!!.insert(field.selectionEnd, " typed") }
                // saves on the main thread before this returns
                editor.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                assertEquals("saved before the line lands", "first line typed", body(localId))
            }
            assertEquals("Added to the note", said)
            waitFor("the editor to close", 10) { editor.state == Lifecycle.State.DESTROYED }
            val appended = body(localId)!!
            val line = AttachmentFormat.referenceLines(appended).single().let { appended.substring(it.start, it.end) }
            assertEquals("first line typed\n$line", appended)
            assertEquals("no conflict copy", emptyList<Long>(), idsByTitle(NoteStore.conflictTitle(marker)))
        } finally {
            editor.close()
        }
    }
}
