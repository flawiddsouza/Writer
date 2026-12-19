package com.flawiddsouza.writer.attachments

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flawiddsouza.writer.WriterDatabaseHandler
import com.flawiddsouza.writer.sync.NoteStore
import com.flawiddsouza.writer.sync.SyncManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

// What an attachment says while the account's sign in is on its way, failed or done, and what the
// sign-out warning counts, on the device's own SyncManager and databases.
@RunWith(AndroidJUnit4::class)
class DeviceAccountTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext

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

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().readText()

    // Signed in, nothing cached: "Log in to load" only while signed out. While a sign in is on its
    // way the line stays loading, once it failed to reach the server it says "Connect to load"
    // ("Connect to play video" in the player), and a network that comes back signs in at once
    // rather than at the next retry.
    @Test
    fun anAttachmentSaysWhatTheSignInIsDoing() = signedInWithoutServer(context) {
        val key = AttachmentFormat.newKey()
        val id = AttachmentFormat.attachmentId(key)
        fun kind(): AttachmentRemote.Kind? = try {
            Attachments.remote.loadHead(key, id)
            null
        } catch (e: AttachmentRemote.Problem) {
            e.kind
        }
        val manager = SyncManager::class.java
        val signInAgain = manager.getDeclaredMethod("signInAgain").apply { isAccessible = true }
        val airplaneBefore = shell("cmd connectivity airplane-mode").trim() == "enabled"
        try {
            onMain {
                // the next retry ten minutes away, so only the network coming back signs in sooner
                manager.getDeclaredField("loginRetryDelay").apply { isAccessible = true }.setLong(SyncManager, 600_000L)
                // as after the server refused the token
                signInAgain.invoke(SyncManager)
                assertEquals(AttachmentRemote.Kind.SIGNING_IN, kind())
                // design.md, Showing: "Loading", in the line as in the player
                assertEquals("Loading", AttachmentMessages.line(kind()!!))
                assertEquals("Loading", AttachmentMessages.player(kind()))
            }
            waitFor("the sign in to fail", 30) { Attachments.remote.noSession == AttachmentRemote.NoSession.OFFLINE }
            assertEquals(AttachmentRemote.Kind.OFFLINE, kind())
            assertEquals("Connect to load", AttachmentMessages.line(kind()!!))
            assertEquals("Connect to play video", AttachmentMessages.player(kind()))

            val failedAt = SyncManager.lastFailedAt
            assertTrue(failedAt > 0)
            shell("cmd connectivity airplane-mode enable")
            Thread.sleep(3000)
            shell("cmd connectivity airplane-mode disable")
            waitFor("a sign in once the network is back", 60) { SyncManager.lastFailedAt > failedAt }
            assertEquals(AttachmentRemote.Kind.OFFLINE, kind())
        } finally {
            // as it was before the test, on or off
            shell("cmd connectivity airplane-mode ${if (airplaneBefore) "enable" else "disable"}")
        }
        onMain { Attachments.remote.setSession(null) }
        assertEquals("Log in to load", AttachmentMessages.line(kind()!!))
    }

    // The video player says the same, and reads again whenever the sign in moves on, so what it
    // says follows the sign in rather than staying as it was when the player opened.
    @Test
    fun theVideoPlayerSaysWhatTheSignInIsDoing() = signedInWithoutServer(context) {
        val manager = SyncManager::class.java
        val inFlight = manager.getDeclaredField("loginInFlight").apply { isAccessible = true }
        onMain {
            // no retry while the test runs, only the sign in the app's start makes
            manager.getDeclaredField("loginRetryDelay").apply { isAccessible = true }.setLong(SyncManager, 600_000L)
            Attachments.remote.setSession(null, AttachmentRemote.NoSession.OFFLINE)
        }
        val scenario = androidx.test.core.app.ActivityScenario.launch<VideoPlayerActivity>(VideoPlayerActivity.intent(context, AttachmentFormat.newKey()))
        fun shown(): String {
            var text = ""
            scenario.onActivity { text = it.findViewById<android.widget.TextView>(androidx.media3.ui.R.id.exo_error_message)?.text?.toString() ?: "" }
            return text
        }
        try {
            waitFor("Connect to play video", 30) { shown() == "Connect to play video" && !onMain { inFlight.getBoolean(SyncManager) } }
            onMain { Attachments.remote.setSession(null, AttachmentRemote.NoSession.SIGNING_IN) }
            waitFor("Loading", 30) { shown() == "Loading" }
            onMain { Attachments.remote.setSession(null) }
            waitFor("Log in to load", 30) { shown() == "Log in to load" }
        } finally {
            scenario.close()
        }
    }

    // The warning before signing out of an encrypted account, which deletes everything here. It
    // says everything stays in the account only when nothing here is missing from it: a category
    // added here and a note or category deleted here count as changes that have not synced. Uses
    // the live databases, so it fails unless Writer is signed out here and holds no notes or
    // unsynced changes (requireFreshDevice), and so never touches anyone's own.
    @Test
    fun theSignOutWarningCountsWhatHasNotSynced() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        val helper = WriterDatabaseHandler.getInstance(context)
        val db = helper.writableDatabase
        fun count(table: String) = helper.readableDatabase.rawQuery("SELECT count(*) FROM $table", null).use { it.moveToFirst(); it.getInt(0) }
        fun changes() = SyncManager.signOutWarning().changes
        val store = NoteStore.get(helper)
        requireFreshDevice(
            count("entries") == 0 && store.unsyncedCount() == 0 && Attachments.store.unsyncedCount() == 0,
            "Writer holds notes, unsynced changes or attachments here")
        val categories = db.rawQuery("SELECT _id FROM categories", null).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
        try {
            assertFalse(SyncManager.signOutWarning().anythingAtRisk)

            store.addCategory("device check")
            val added = db.rawQuery("SELECT _id FROM categories WHERE name = 'device check'", null).use { it.moveToFirst(); it.getLong(0) }
            assertEquals(1, changes())
            assertEquals("1 change hasn't synced yet. Signing out deletes your notes and attachments from this device and loses it.",
                SyncManager.signOutWarning().message)

            // one the server has, deleted here: only its tombstone is left, and the deletion counts
            db.execSQL("UPDATE categories SET version = 3, dirty = 0 WHERE _id = $added")
            assertEquals(0, changes())
            store.deleteCategory(added)
            assertEquals(1, count("sync_deleted"))
            assertEquals(1, changes())
            db.delete("sync_deleted", null, null)

            // a note added here, then one the server has, deleted offline
            store.addNote("", "deleted offline", null)
            assertEquals(1, changes())
            db.execSQL("UPDATE entries SET version = 1, dirty = 0")
            val note = db.rawQuery("SELECT _id FROM entries", null).use { it.moveToFirst(); it.getLong(0) }
            store.deleteNote(note)
            assertEquals(1, changes())
        } finally {
            db.delete("entries", null, null)
            db.delete("sync_deleted", null, null)
            db.delete("categories", if (categories.isEmpty()) null else "_id NOT IN (${categories.joinToString(",")})", null)
        }
    }
}