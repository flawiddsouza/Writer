package com.flawiddsouza.writer.attachments

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.flawiddsouza.writer.sync.QuickNoteApi
import com.flawiddsouza.writer.sync.SyncManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Everything attachments need from Android, in one place: the device records, the upload queue
// with its own executor, the share target's switch, the upload job and the notification channel.
// See design.md in the quick-note repository, Writer.
object Attachments {
    private const val TAG = "Attachments"
    const val CHANNEL = "attachments"
    private const val UPLOAD_JOB_ID = 7301
    // the activity alias in AndroidManifest.xml that puts Writer in other apps' Share menu
    private const val SHARE_TARGET = "com.flawiddsouza.writer.ShareTarget"
    private const val WORK_KEEP_MS = 10 * 60_000L

    lateinit var app: Context
        private set
    lateinit var store: AttachmentStore
        private set
    lateinit var remote: AttachmentRemote
        private set

    val main = Handler(Looper.getMainLooper())

    // The upload queue's executor. The start-up tidy runs on it first, so nothing uploads before it.
    private val queueExecutor = Executors.newSingleThreadExecutor { Thread(it, "quick-note-attachments") }
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "quick-note-attachments-timer") }
    // making images, apart from the queue
    val prepareExecutor = Executors.newFixedThreadPool(2) { Thread(it, "attachment-prepare") }
    // reading parts to show them, apart from the queue so a long upload never holds up a note
    val readExecutor = Executors.newFixedThreadPool(3) { Thread(it, "attachment-read") }
    // Decoding the pictures that came near the screen, apart from the reads: those of a note's other
    // pictures may each wait for a download, and the ones in view never wait for them.
    val pictureExecutor = Executors.newFixedThreadPool(2) { Thread(it, "attachment-picture") }

    private val preparingListeners = CopyOnWriteArraySet<Runnable>()

    fun workDir(): File = File(app.noBackupFilesDir, "attachment-work").apply { mkdirs() }

    // when this process started, so a source copy last written before it is one nothing will finish
    internal var started = 0L

    // Source copies an earlier process left, such as one cut off when Writer was swiped away
    // mid-copy, which the start-up tidy kept for being younger than WORK_KEEP_MS. Called at each
    // attach. A copy this process made is kept however old, since a video's copy can wait in the
    // queue longer than that.
    fun dropOldSources() {
        val keepAfter = minOf(started, System.currentTimeMillis() - WORK_KEEP_MS)
        workDir().listFiles { file -> file.name.startsWith("source-") && file.lastModified() < keepAfter }?.forEach { it.delete() }
    }

    fun init(context: Context) {
        started = System.currentTimeMillis()
        app = context.applicationContext
        store = AttachmentStore(AttachmentDatabase(app), File(app.filesDir, "attachments"))
        remote = AttachmentRemote(store, OkHttpAttachmentHttp(), queueExecutor, object : AttachmentRemote.Scheduler {
            override fun schedule(delayMs: Long, task: Runnable): AttachmentRemote.Cancelable {
                val future = timer.schedule(task, delayMs, TimeUnit.MILLISECONDS)
                return AttachmentRemote.Cancelable { future.cancel(false) }
            }
        })
        remote.addUploadListener { notifyPreparingChanged() }
        // the editor loads again what it could not read without a session
        remote.addSessionListener { notifyPreparingChanged() }
        queueExecutor.execute {
            try {
                store.tidy()
                // what a maker left behind: a source copy (source-<uuid>) has no id to hold, so
                // one younger than WORK_KEEP_MS may be an attach that started with this process
                val keepAfter = System.currentTimeMillis() - WORK_KEEP_MS
                workDir().listFiles()?.forEach {
                    if (!store.preparingHeld(it.name) && it.lastModified() < keepAfter) it.deleteRecursively()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Could not tidy attachments", e)
            }
        }
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Attachments", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Preparing and uploading images and videos"
            }
        )
    }

    // ---------- what the editor listens to

    fun addPreparingListener(listener: Runnable) = preparingListeners.add(listener)
    fun removePreparingListener(listener: Runnable) = preparingListeners.remove(listener)

    fun notifyPreparingChanged() = main.post { preparingListeners.forEach { it.run() } }

    // ---------- the share target and the upload job

    // Writer is in the Share menu only while it can attach. DONT_KILL_APP, or the change would
    // kill Writer.
    fun updateShareTarget(canAttach: Boolean) {
        val component = ComponentName(app, SHARE_TARGET)
        val wanted = if (canAttach) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        val packageManager = app.packageManager
        if (packageManager.getComponentEnabledSetting(component) != wanted) {
            packageManager.setComponentEnabledSetting(component, wanted, PackageManager.DONT_KILL_APP)
        }
    }

    private val visible: Boolean
        get() = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    // A user-initiated data transfer job keeps a long upload going with Writer in the background.
    // Android lets an app schedule one only while it is visible, so it is scheduled at attach too,
    // while an attachment is still being made: a video that finishes with Writer in the
    // background is uploaded by it. The job stays until nothing is being made, and reschedules
    // itself afterwards (UploadJobService). Decided from the saved account, not the live session:
    // after a start whose sign in failed, the job signs in by itself (UploadRun.start).
    fun scheduleUploadJob() {
        main.post {
            if (!visible || !SyncManager.canAttach) {
                return@post
            }
            readExecutor.execute {
                // an entry held for an hour would only make the job's notification flash and end
                val waiting = store.dueEntries()
                if (waiting.isEmpty() && store.preparingCount() == 0) {
                    return@execute
                }
                val scheduler = app.getSystemService(JobScheduler::class.java)
                // A pending or running job is left alone: scheduling the same id again stops a
                // running one, which would send its current part again on every attach and every
                // return to Writer. A job that decides to end at this very moment can leave this
                // attach without one until Writer is next visible, which is rarer and cheaper.
                if (scheduler.getPendingJob(UPLOAD_JOB_ID) != null) {
                    return@execute
                }
                try {
                    // what is being made has no final size yet
                    scheduler.schedule(uploadJob(waiting.sumOf { it.size }.takeIf { it > 0 } ?: JobInfo.NETWORK_BYTES_UNKNOWN.toLong()))
                } catch (e: Exception) {
                    // not visible any more, or the system refused it: the queue still runs while Writer is open
                    Log.w(TAG, "Could not schedule the upload job", e)
                }
            }
        }
    }

    // `uploadBytes` is the estimate of what goes up
    fun uploadJob(uploadBytes: Long): JobInfo = JobInfo.Builder(UPLOAD_JOB_ID, ComponentName(app, UploadJobService::class.java))
        .setUserInitiated(true)
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        .setEstimatedNetworkBytes(0, uploadBytes)
        .build()

    // Making an attachment ended, `done` when it is complete. The queue runs either way: it sends
    // what is complete, and an upload job waiting while something was being made hears the end.
    fun prepareEnded(done: Boolean) {
        remote.kick()
        if (done) {
            scheduleUploadJob()
        }
        notifyPreparingChanged()
    }

    // ---------- signing out

    // Stops everything being made here and waits for it, so nothing is written after the clear.
    // Image jobs need no cancel: each sees the moved generation and ends (Attach.start). Blocks,
    // so call it off the main thread.
    fun cancelAll() {
        VideoPrepService.cancelAll()
        val until = System.currentTimeMillis() + 15_000
        while (store.preparingCount() > 0 && System.currentTimeMillis() < until) {
            Thread.sleep(50)
        }
    }

    // Signing out of an encrypted account: every attachment on the device goes. The generation
    // moves first, so whatever is being made stops at its next write or cancel check rather than
    // after the wait below.
    fun clearForSignOut() {
        store.retire()
        cancelAll()
        store.clearAll()
        workDir().listFiles()?.forEach { it.deleteRecursively() }
        notifyPreparingChanged()
    }

    // every sign out, automatic or not: nothing uploads until the next sign in schedules it again
    fun cancelUploadJob() {
        app.getSystemService(JobScheduler::class.java).cancel(UPLOAD_JOB_ID)
    }

    // ---------- the notification permission

    // The re-encoding notification needs POST_NOTIFICATIONS, asked for once, at the first video
    // attach, from the editor or the share target. True when it should be asked now.
    fun shouldAskNotifications(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !context.getSharedPreferences("attachments", Context.MODE_PRIVATE).getBoolean("asked_notifications", false)

    // Writer's own reason, before Android's prompt: Continue runs `ask`, which opens the prompt, and
    // Not now or Back runs `skip`. Either answer counts as asked. A dialog closed without an answer,
    // such as by turning the phone, asks again at the next video.
    fun explainNotifications(activity: Activity, ask: () -> Unit, skip: () -> Unit) {
        fun answered() = activity.getSharedPreferences("attachments", Context.MODE_PRIVATE).edit().putBoolean("asked_notifications", true).apply()
        AlertDialog.Builder(activity)
            .setTitle("Show video progress?")
            .setMessage("Videos are converted before they upload. Writer can show their progress in a notification, even after you leave Writer.")
            .setPositiveButton("Continue") { _, _ -> answered(); ask() }
            .setNegativeButton("Not now") { _, _ -> answered(); skip() }
            .setOnCancelListener { answered(); skip() }
            .show()
    }

    // ---------- the server

    private class OkHttpAttachmentHttp : AttachmentRemote.Http {
        // a 2 MiB part on a slow phone network takes a while
        private val client: OkHttpClient = QuickNoteApi.client.newBuilder()
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
        private val json = "application/json".toMediaType()
        private val octets = "application/octet-stream".toMediaType()

        override fun send(method: String, path: String, token: String, json: String?, bytes: ByteArray?): AttachmentRemote.Http.Response {
            val body: RequestBody? = when {
                json != null -> json.toRequestBody(this.json)
                bytes != null -> bytes.toRequestBody(octets)
                method == "POST" || method == "PUT" -> ByteArray(0).toRequestBody(null)
                else -> null
            }
            val request = Request.Builder()
                .url(QuickNoteApi.apiUrl + path)
                .method(method, body)
                .header("Authorization", "Bearer $token")
                .build()
            client.newCall(request).execute().use { response ->
                return AttachmentRemote.Http.Response(response.code, response.body?.bytes() ?: ByteArray(0), response.header("Content-Type"))
            }
        }
    }
}
