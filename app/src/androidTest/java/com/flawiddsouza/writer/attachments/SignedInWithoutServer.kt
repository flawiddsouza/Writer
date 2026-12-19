package com.flawiddsouza.writer.attachments

import android.content.Context
import android.os.Handler
import androidx.test.platform.app.InstrumentationRegistry
import com.flawiddsouza.writer.sync.QuickNoteApi
import com.flawiddsouza.writer.sync.SyncManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

// The API no sign in can reach, on the device itself. WriterTestRunner points the app at it
// before the app starts, so a sign in is refused on the device and never reaches a real server.
const val UNREACHABLE_API = "http://127.0.0.1:9"

// A test that changes Writer's own data, such as its sign in, notes or attachments, runs only on a
// device where Writer holds none of anyone's. Elsewhere it fails before touching anything, rather
// than changing that data or skipping without a word. `fresh` says whether this device is such a
// device, and `found` what was found when it is not.
fun requireFreshDevice(fresh: Boolean, found: String) {
    assertTrue("$found. This test changes Writer's own data, so run the device tests on a fresh emulator.", fresh)
}

// Runs `block` with Writer signed in to an encrypted account with attachments, on a server it
// cannot reach. Fails while Writer is signed in here (requireFreshDevice). The sync settings go
// back as they were, and so do the queue's session and the retries the failed sign ins left.
fun signedInWithoutServer(context: Context, block: () -> Unit) {
    assertEquals("the device tests run with WriterTestRunner", UNREACHABLE_API, QuickNoteApi.apiUrl)
    requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
    val prefs = context.getSharedPreferences("quick_note_sync", Context.MODE_PRIVATE)
    val saved = prefs.all.toMap()
    try {
        prefs.edit()
            .putString("email", "device-test@example.invalid")
            .putBoolean("encrypted", true)
            .putBoolean("attachments_enabled", true)
            .commit()
        block()
    } finally {
        val edit = prefs.edit().clear()
        for ((name, value) in saved) {
            when (value) {
                is String -> edit.putString(name, value)
                is Boolean -> edit.putBoolean(name, value)
                is Long -> edit.putLong(name, value)
                is Int -> edit.putInt(name, value)
                is Float -> edit.putFloat(name, value)
                is Set<*> -> edit.putStringSet(name, value.map { it.toString() }.toSet())
            }
        }
        edit.commit()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val manager = SyncManager::class.java
            val main = manager.getDeclaredField("main").apply { isAccessible = true }.get(SyncManager) as Handler
            val retry = manager.getDeclaredField("loginRetry").apply { isAccessible = true }.get(SyncManager) as Runnable
            main.removeCallbacks(retry)
            manager.getDeclaredField("loginRetryDelay").apply { isAccessible = true }.setLong(SyncManager, 5_000L)
            Attachments.remote.setSession(null)
            Attachments.updateShareTarget(SyncManager.canAttach)
        }
    }
}
