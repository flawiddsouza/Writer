package com.flawiddsouza.writer.attachments

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.util.Log
import com.flawiddsouza.writer.R
import java.io.File

// Re-encodes videos in a foreground service with a progress notification, so it finishes with
// Writer in the background. Writer targets SDK 34, where the mediaProcessing type does not exist
// yet, so the service is of type dataSync (design.md in the quick-note repository, Writer). One
// video at a time. Each was given its "preparing" entry and prepare lock by Attach.start.
@OptIn(UnstableApi::class)
class VideoPrepService : Service() {

    // `source` is a copy in app storage, or null with `uri` to copy from (the photo picker's
    // grant lasts while Writer runs)
    class Job(override val id: String, val key: String, override val generation: Long, val source: File?, val uri: Uri?) : VideoJobs.Job

    companion object {
        private const val TAG = "VideoPrepService"
        private const val NOTIFICATION_ID = 7302

        private val jobs = VideoJobs<Job> { Attachments.store.generation }
        // the worker and the latest start id, changed under the companion's lock
        private var worker: Thread? = null
        private var lastStartId = 0

        // Throws when Android refuses the service, such as ForegroundServiceStartNotAllowedException
        // with Writer in the background. The job is then not queued, unless a running worker
        // already took it.
        fun start(context: Context, job: Job) {
            jobs.add(job)
            try {
                context.startForegroundService(Intent(context, VideoPrepService::class.java))
            } catch (e: Exception) {
                if (jobs.remove(job)) {
                    throw e
                }
            }
        }

        // One video whose line never reached a note: dropped when still waiting, stopped when
        // being made. Its entry is gone already (Attach.cancel).
        fun cancel(id: String) {
            jobs.cancel(id)?.let { drop(it) }
        }

        // signing out: nothing waiting is made, and the current one stops
        fun cancelAll() {
            jobs.cancelAll().forEach { drop(it) }
        }

        private fun drop(job: Job) {
            job.source?.delete()
            Attachments.store.endPreparing(job.id, done = false)
            Attachments.prepareEnded(false)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, notification("Preparing video", 0, true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        synchronized(Companion) {
            lastStartId = startId
            if (worker == null) {
                worker = Thread({ work() }, "video-prepare").also { it.start() }
            }
        }
        return START_NOT_STICKY
    }

    // Shown at once: Android holds back a foreground service's notification for up to 10 seconds
    // otherwise, so a video that converts in less showed nothing until it was saved.
    private fun notification(text: String, progress: Int, indeterminate: Boolean): Notification =
        Notification.Builder(this, Attachments.CHANNEL)
            .setSmallIcon(R.drawable.ic_attach_file_white_24dp)
            .setContentTitle(text)
            .setOngoing(true)
            .setProgress(100, progress, indeterminate)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    private fun show(text: String, progress: Int, indeterminate: Boolean) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text, progress, indeterminate))
    }

    private fun work() {
        try {
            while (true) {
                val job = jobs.next() ?: break
                prepare(job)
            }
        } finally {
            synchronized(Companion) {
                worker = null
                jobs.idle()
                if (jobs.isEmpty()) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    // a start that arrives meanwhile has a later id, so it keeps the service
                    stopSelf(lastStartId)
                } else {
                    worker = Thread({ work() }, "video-prepare").also { it.start() }
                }
            }
        }
    }

    private fun prepare(job: Job) {
        val store = Attachments.store
        show("Preparing video", 0, false)
        val folder = File(Attachments.workDir(), job.id).apply { mkdirs() }
        var done = false
        var failed = AttachmentStore.UNFINISHED
        var source: File? = job.source
        try {
            // signed out since it was queued: no copy of the video is made
            if (jobs.cancelled(job)) {
                throw VideoPrep.Cancelled()
            }
            val input: File = source ?: Attach.copyToWork(this, job.uri!!) { jobs.cancelled(job) }
            source = input
            val save = { n: Int, bytes: ByteArray -> store.savePreparedPart(job.id, job.generation, n, bytes) }
            val result = VideoPrep.prepare(
                this, input, job.key, folder, save,
                drop = { store.dropPreparedParts(job.id, job.generation) },
                cancelled = { jobs.cancelled(job) },
                onProgress = { show("Preparing video", it, false) },
                onSaving = { show("Saving video", 0, true) },
            )
            store.finishPreparing(job.id, job.generation, result.parts)
            done = true
        } catch (e: VideoPrep.Cancelled) {
            // signed out meanwhile
        } catch (e: AttachmentStore.AccountChanged) {
            // signed out meanwhile
        } catch (e: Exception) {
            Log.e(TAG, "Preparing a video failed", e)
            // a video that does not convert here, else "unfinished", storage running out included
            if (e is VideoPrep.Unconvertible) {
                failed = AttachmentStore.UNCONVERTIBLE
            }
        } finally {
            // the copy and the MP4 first, since the disk may be full
            source?.delete()
            folder.deleteRecursively()
            store.endPreparing(job.id, done, failed)
            Attachments.prepareEnded(done)
        }
    }
}

// The videos waiting to be made and the one being made, and whether it was cancelled. A job is
// cancelled by `cancel` or `cancelAll` while it is the current one, and whenever the store's
// generation moved past the job's, which signing out does before it cancels: a job that joins
// after `cancelAll` emptied the queue, such as one whose attach was already past its checks, is
// cancelled that way. No Android, so the JVM tests run it.
class VideoJobs<J : VideoJobs.Job>(private val generation: () -> Long) {
    interface Job {
        val id: String
        val generation: Long
    }

    private val waiting = ArrayDeque<J>()
    private var current: J? = null
    private var currentCancelled = false

    @Synchronized fun add(job: J) = waiting.addLast(job)

    // false when it was no longer waiting, such as taken by the worker
    @Synchronized fun remove(job: J): Boolean = waiting.remove(job)

    @Synchronized fun isEmpty() = waiting.isEmpty()

    // the next job, which becomes the current one, or null when none waits
    @Synchronized fun next(): J? {
        current = waiting.removeFirstOrNull()
        currentCancelled = false
        return current
    }

    // the worker stopped
    @Synchronized fun idle() {
        current = null
        currentCancelled = false
    }

    // Stops the job with this id when it is the current one. Returns it when it was still
    // waiting, taken out of the queue.
    @Synchronized fun cancel(id: String): J? {
        if (current?.id == id) {
            currentCancelled = true
        }
        return waiting.firstOrNull { it.id == id }?.also { waiting.remove(it) }
    }

    // Stops the current job. Returns the waiting ones, taken out of the queue.
    @Synchronized fun cancelAll(): List<J> {
        currentCancelled = true
        return waiting.toList().also { waiting.clear() }
    }

    fun cancelled(job: J): Boolean =
        synchronized(this) { job === current && currentCancelled } || job.generation != generation()
}
