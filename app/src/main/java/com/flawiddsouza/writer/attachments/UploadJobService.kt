package com.flawiddsouza.writer.attachments

import android.app.Notification
import android.app.job.JobParameters
import android.app.job.JobService
import com.flawiddsouza.writer.R
import com.flawiddsouza.writer.sync.SyncManager
import java.util.concurrent.atomic.AtomicBoolean

// A user-initiated data transfer job (Android 14), so Android keeps a long upload going with
// Writer in the background. It runs the same queue as the app (AttachmentRemote), signing in with
// the saved key cache when its process has no sign in yet. While uploads still wait for a retry
// it asks to be rescheduled, since a new job can only be scheduled while Writer is visible.
// design.md in the quick-note repository, Uploading.
class UploadJobService : JobService() {
    // The run of the job while it runs. There is one job at a time, since all use one job id, and
    // Android hands onStopJob another JobParameters object than onStartJob got, so it is no key.
    // Touched on the main thread only.
    private var run: UploadRun? = null
    private var params: JobParameters? = null
    // whether the notification says something uploads, null before it is shown
    private var uploading: Boolean? = null

    companion object {
        const val UPLOADING = "Uploading attachments"
        const val WAITING = "Waiting for attachments to be prepared"
    }

    // The job is scheduled at attach, while a video may still be converting, and nothing uploads
    // until it is done: the notification says so then, and follows the queue as it changes.
    private val update = Runnable {
        Attachments.readExecutor.execute {
            val due = Attachments.store.dueEntries().isNotEmpty()
            Attachments.main.post { show(due) }
        }
    }

    private fun show(due: Boolean) {
        val current = params ?: return
        if (uploading == due) {
            return
        }
        uploading = due
        val notification = Notification.Builder(this, Attachments.CHANNEL)
            .setSmallIcon(R.drawable.ic_attach_file_white_24dp)
            .setContentTitle(if (due) UPLOADING else WAITING)
            .apply { if (due) setProgress(0, 0, true) }
            .build()
        setNotification(current, 7303, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
    }

    override fun onStartJob(params: JobParameters): Boolean {
        android.util.Log.i("UploadJobService", "Upload job started, user-initiated: ${params.isUserInitiatedJob}")
        this.params = params
        uploading = null
        // a notification at once, as a user-initiated job needs: a small read of the device records
        show(Attachments.store.dueEntries().isNotEmpty())
        Attachments.addPreparingListener(update)

        lateinit var started: UploadRun
        started = UploadRun(Attachments.remote) { retry ->
            Attachments.main.post {
                if (run === started) {
                    run = null
                    ended()
                    jobFinished(params, retry)
                }
            }
        }
        run = started
        started.start { failed -> SyncManager.signInForUploads(failed) }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        run?.stop()
        run = null
        ended()
        return true
    }

    private fun ended() {
        Attachments.removePreparingListener(update)
        params = null
    }
}

// One run of the upload job. It ends at the queue's first idle event, except while an attachment
// is still being made here (its end runs the queue again) and while the queue waits on a sign in
// (a refused token, or a new session that replaced the one a request used), which runs the queue
// again with the new session. It also ends when signing in fails (the password changed
// elsewhere, or the server can't be reached), since no idle event comes then. It ends once, and
// `finish` gets whether to try again later. No Android, so the JVM tests run it.
class UploadRun(private val remote: AttachmentRemote, private val finish: (retry: Boolean) -> Unit) {
    private val ended = AtomicBoolean(false)
    private lateinit var signIn: (failed: (retry: Boolean) -> Unit) -> Unit
    private val idle: (AttachmentRemote.Idle) -> Unit = {
        when (it) {
            AttachmentRemote.Idle.PREPARING -> {}
            AttachmentRemote.Idle.SIGN_IN -> signIn { retry -> end(retry) }
            AttachmentRemote.Idle.RETRY -> end(true)
            AttachmentRemote.Idle.DONE, AttachmentRemote.Idle.WAITING -> end(false)
        }
    }

    // `signIn` signs in when there is no sign in yet (it does nothing when one is on its way),
    // and calls back only when that fails
    fun start(signIn: (failed: (retry: Boolean) -> Unit) -> Unit) {
        this.signIn = signIn
        remote.addIdleListener(idle)
        if (remote.session == null) {
            // the sign in sets the queue's session, which runs it
            signIn { retry -> end(retry) }
        } else {
            remote.kick()
        }
    }

    private fun end(retry: Boolean) {
        if (ended.compareAndSet(false, true)) {
            remote.removeIdleListener(idle)
            finish(retry)
        }
    }

    // Android stopped the job
    fun stop() {
        if (ended.compareAndSet(false, true)) {
            remote.removeIdleListener(idle)
        }
    }
}
