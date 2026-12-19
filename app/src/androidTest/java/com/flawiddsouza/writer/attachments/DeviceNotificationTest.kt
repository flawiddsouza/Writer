package com.flawiddsouza.writer.attachments

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flawiddsouza.writer.MainActivity
import com.flawiddsouza.writer.sync.SyncManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

// What the notifications say while a video is made and while the upload job waits for it. They
// show only while Writer may post notifications, so these tests grant that, which cannot be taken
// back without ending the test's own process. Run them after DeviceAttachmentTest, whose
// theFirstVideoSaysWhyBeforeAskingForNotifications needs it not granted yet.
@RunWith(AndroidJUnit4::class)
class DeviceNotificationTest {
    private val tag = "WriterDeviceCheck"
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val notifications = context.getSystemService(NotificationManager::class.java)

    @Before
    fun allowNotifications() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun waitFor(what: String, seconds: Int, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + seconds * 1000L
        while (!condition()) {
            assertTrue("timed out waiting for $what", SystemClock.elapsedRealtime() < until)
            Thread.sleep(50)
        }
    }

    private fun title(id: Int): String? =
        notifications.activeNotifications.firstOrNull { it.id == id }?.notification?.extras?.getString(Notification.EXTRA_TITLE)

    // While a video converts, its own notification, "Preparing video", shows from the start:
    // Android holds a foreground service's notification back for up to 10 seconds unless it asks
    // to show it at once. The video is made here, 20 s of noise at a bitrate over Writer's target,
    // so it is re-encoded and takes a while. Uses the live store, so it fails while Writer is
    // signed in here (requireFreshDevice).
    @Test
    fun aVideosOwnNotificationShowsFromTheStart() {
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        val work = File(context.cacheDir, "notification-check").apply { deleteRecursively(); mkdirs() }
        val source = DeviceAttachmentTest.encodeVideo(File(work, "slow.mp4"), 640, 360, frames = 20 * 30, bitrate = 4_000_000, noise = true)
        // Android starts the video service only for an app in front
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var id: String? = null
        try {
            val started = SystemClock.elapsedRealtime()
            val result = Attach.attach(context, Attach.Picked(android.net.Uri.fromFile(source), "video/mp4", "slow.mp4", source.length()), copyNow = false)
            id = (result as Attach.Result.Line).id
            waitFor("the video's notification", 4) { title(7302) != null }
            Log.i(tag, "NOTIFICATION shown ${SystemClock.elapsedRealtime() - started} ms after the attach began: ${title(7302)}")
            assertTrue("shown while the video is still being made", Attachments.store.preparingHeld(id))
            assertEquals("Preparing video", title(7302))
        } finally {
            id?.let {
                waitFor("the video to be made", 300) { !Attachments.store.preparingHeld(it) }
                Attach.cancel(it)
            }
            scenario.close()
            work.deleteRecursively()
        }
    }

    // The upload job runs while a video is still being made, so it uploads once the video is done.
    // Until something can upload, its notification says it waits rather than that it uploads.
    // Fails where the live queue has work (requireFreshDevice).
    @Test
    fun theUploadJobSaysItWaitsWhileNothingUploads() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        requireFreshDevice(!SyncManager.signedIn, "Writer is signed in here")
        requireFreshDevice(scheduler.getPendingJob(7301) == null && Attachments.store.waitingEntries().isEmpty(), "Writer has attachments waiting to upload here")
        val id = "d".repeat(32)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            Attachments.store.beginPrepare(id)
            instrumentation.runOnMainSync { Attachments.remote.setSession(AttachmentRemote.Session("none", encrypted = true, enabled = true)) }
            assertEquals(JobScheduler.RESULT_SUCCESS, scheduler.schedule(Attachments.uploadJob(1)))
            waitFor("the job's notification", 60) { title(7303) != null }
            Thread.sleep(1000)
            assertEquals(UploadJobService.WAITING, title(7303))
        } finally {
            scenario.close()
            scheduler.cancel(7301)
            Attachments.store.endPrepare(id)
            instrumentation.runOnMainSync { Attachments.remote.setSession(null) }
        }
    }
}
