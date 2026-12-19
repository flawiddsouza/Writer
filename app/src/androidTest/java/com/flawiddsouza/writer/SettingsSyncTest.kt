package com.flawiddsouza.writer

import android.os.SystemClock
import android.view.View
import android.widget.Button
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flawiddsouza.writer.attachments.Attachments
import com.flawiddsouza.writer.attachments.requireFreshDevice
import com.flawiddsouza.writer.attachments.signedInWithoutServer
import com.flawiddsouza.writer.sync.SyncManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

// The Sync screen while an account action runs.
@RunWith(AndroidJUnit4::class)
class SettingsSyncTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun waitFor(what: String, seconds: Int, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + seconds * 1000L
        while (!condition()) {
            assertTrue("timed out waiting for $what", SystemClock.elapsedRealtime() < until)
            Thread.sleep(100)
        }
    }

    // Signing out of an encrypted account shows the signed-out form at once, while the device is
    // still being cleared. Until the clear ends, Sign in, Create account and Reset show they are
    // unavailable rather than doing nothing when tapped. Signs out on the live databases, so it
    // fails unless Writer holds no notes or attachments here (requireFreshDevice).
    @Test
    fun accountButtonsAreUnavailableWhileSignOutClearsTheDevice() = signedInWithoutServer(context) {
        val helper = WriterDatabaseHandler.getInstance(context)
        val notes = helper.readableDatabase.rawQuery("SELECT count(*) FROM entries", null).use { it.moveToFirst(); it.getInt(0) }
        requireFreshDevice(notes == 0 && Attachments.store.allEntries().isEmpty() &&
            java.io.File(context.filesDir, "attachments").list().isNullOrEmpty(),
            "Writer holds notes or attachments here")
        // the clear runs on the account executor, so a task ahead of it holds it back
        val executor = SyncManager::class.java.getDeclaredField("accountExecutor").apply { isAccessible = true }.get(SyncManager) as ExecutorService
        val release = CountDownLatch(1)
        val buttons = listOf(R.id.sign_in_button, R.id.register_button, R.id.reset_button)
        val scenario = ActivityScenario.launch(SettingsSyncActivity::class.java)
        fun enabled(activity: SettingsSyncActivity) = buttons.map { activity.findViewById<Button>(it).isEnabled }
        try {
            executor.execute { release.await(30, TimeUnit.SECONDS) }
            // the sign out the confirmation's button starts
            scenario.onActivity { it.javaClass.getDeclaredMethod("signOut").apply { isAccessible = true }.invoke(it) }
            scenario.onActivity { activity ->
                assertEquals("signed out at once", View.VISIBLE, activity.findViewById<View>(R.id.signed_out).visibility)
                assertEquals(listOf(false, false, false), enabled(activity))
            }
            // the other forms show the same
            scenario.onActivity { it.findViewById<Button>(R.id.show_register).performClick() }
            scenario.onActivity { assertEquals(listOf(false, false, false), enabled(it)) }
            release.countDown()
            waitFor("the clear to end", 30) {
                var all = false
                scenario.onActivity { all = enabled(it).all { on -> on } }
                all
            }
            assertTrue(!SyncManager.signedIn)
        } finally {
            release.countDown()
            scenario.close()
        }
    }
}
