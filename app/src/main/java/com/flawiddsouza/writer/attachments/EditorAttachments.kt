package com.flawiddsouza.writer.attachments

import android.Manifest
import android.app.AlertDialog
import android.net.Uri
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.flawiddsouza.writer.sync.SyncManager
import java.util.concurrent.Executors

// Attachments in the note editor: the attach button and Ctrl+I open the system photo picker for
// images and videos, each picked file's line goes in at the cursor at once, and AttachmentEditor
// draws the lines. All of it exists only while SyncManager.canAttach. Otherwise there is no
// button and Ctrl+I does nothing. design.md in the quick-note repository, Attaching.
class EditorAttachments(
    private val activity: AppCompatActivity,
    noteText: NoteEditText,
    private val attachButton: ImageButton,
) : SyncManager.Listener {
    // what one pick produced: the lines for the note, the files that could not be attached, whether
    // a video was picked, for the notification permission, and the selection the lines replace
    class Batch(val lines: List<Attach.Result.Line>, val problems: List<Attach.Result>, val video: Boolean, val replacing: Pair<Int, Int>?)

    private companion object {
        // the checks and copies before a line goes in, one picked batch at a time
        val starter = Executors.newSingleThreadExecutor { Thread(it, "attach-start") }
    }

    private val editText: EditText = noteText
    private val shown = AttachmentEditor(noteText) { key -> activity.startActivity(VideoPlayerActivity.intent(activity, key)) }

    private val picker = activity.registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris -> attach(uris) }
    // the selection when the picker opened, forgotten with this editor, such as on rotation
    private var replacing: Pair<Int, Int>? = null
    private val notificationPermission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    // picks that were checked while the editor was stopped, put in once it resumes
    private val waiting = ArrayList<Batch>()

    init {
        attachButton.setOnClickListener { openPicker() }
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                SyncManager.addListener(this@EditorAttachments)
                render()
            }

            // after the editor's own text came back from the saved state
            override fun onResume(owner: LifecycleOwner) {
                val batches = waiting.toList()
                waiting.clear()
                batches.forEach { take(it) }
            }

            override fun onStop(owner: LifecycleOwner) {
                SyncManager.removeListener(this@EditorAttachments)
            }

            override fun onDestroy(owner: LifecycleOwner) {
                waiting.forEach { cancel(it) }
                waiting.clear()
                shown.destroy()
            }
        })
    }

    // Lines go in only while the editor is started and not finishing: after its state is saved
    // or Back saved the note, text put in would be lost.
    private val ready: Boolean
        get() = !activity.isFinishing && !activity.isDestroyed && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    // What a pick produced, back on the main thread. An editor that closed meanwhile, on Back or
    // on rotation, can't take its lines: they are cancelled and the device says so.
    private fun deliver(batch: Batch) {
        when {
            ready -> take(batch)
            activity.isFinishing || activity.isDestroyed -> cancel(batch)
            else -> waiting.add(batch)
        }
    }

    private fun cancel(batch: Batch) {
        Toast.makeText(Attachments.app, "Not attached", Toast.LENGTH_SHORT).show()
        starter.execute { batch.lines.forEach { Attach.cancel(it.id) } }
    }

    private fun take(batch: Batch) {
        insertLines(batch.lines.map { it.line }, batch.replacing)
        if (batch.video && Attachments.shouldAskNotifications(activity)) {
            Attachments.explainNotifications(activity, ask = { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }, skip = {})
        }
        for ((title, text) in AttachProblems.dialogs(batch.problems)) {
            message(title, text)
        }
    }

    // Call once the note's text is in the editor. `alpha` is the privacy mode's strength.
    fun start(alpha: Int) {
        shown.alpha = alpha
        shown.start()
        render()
    }

    override fun onSyncStatusChanged() = render()

    private fun render() {
        attachButton.visibility = if (SyncManager.canAttach) View.VISIBLE else View.GONE
    }

    // Ctrl+I attaches, only while Writer can attach
    fun handleKey(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_I && event.isCtrlPressed && SyncManager.canAttach) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                openPicker()
            }
            return true
        }
        return false
    }

    private fun openPicker() {
        if (!SyncManager.canAttach) {
            return
        }
        replacing = selection()
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
    }

    private fun attach(uris: List<Uri>) {
        if (uris.isEmpty()) {
            return
        }
        val context = activity.applicationContext
        // signed out or switched off while the picker was open
        if (!SyncManager.canAttach) {
            val switchedOff = SyncManager.signedIn && SyncManager.encrypted
            starter.execute {
                // the names are provider calls, so off the main thread
                val names = if (switchedOff) uris.map { Attach.describe(context, it).name ?: "file" } else emptyList()
                Attachments.main.post {
                    val (title, text) = AttachProblems.cantAttachNow(switchedOff, names)
                    if (ready) message(title, text) else Toast.makeText(Attachments.app, title, Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        val replacing = replacing
        starter.execute {
            // each file's name and type is a provider call, so off the main thread
            val picked = uris.map { Attach.describe(context, it) }
            val results = picked.map { Attach.attach(context, it, copyNow = false) }
            val lines = results.filterIsInstance<Attach.Result.Line>()
            val batch = Batch(lines, results - lines.toSet(), picked.any { Attach.isVideo(it) }, replacing)
            if (batch.lines.isNotEmpty()) {
                // while Writer is visible, so a video still preparing uploads after Writer is left
                Attachments.scheduleUploadJob()
            }
            Attachments.main.post { deliver(batch) }
        }
    }

    private fun message(title: String, text: String) {
        AlertDialog.Builder(activity).setTitle(title).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
    }

    // puts each line on its own line at the cursor, as Quick Note's editor does
    private fun insertLines(lines: List<String>, replacing: Pair<Int, Int>?) {
        if (lines.isEmpty()) {
            return
        }
        val text = editText.text
        val (from, to) = AttachmentFormat.insertRange(selection(), replacing)
        val insert = AttachmentFormat.linesInsert(text, from, to, lines)
        text.replace(from, to, insert.text)
        // before the lines are drawn, which shows the cursor's place
        editText.setSelection(insert.cursor)
        // drawn at once, at their shape, so the cursor is kept in view below them
        shown.rescan()
        // the keyboard stays with the title when the user went on typing there meanwhile
        if (activity.currentFocus !is EditText) {
            editText.requestFocus()
        }
    }

    private fun selection() = editText.length().let { editText.selectionStart.coerceIn(0, it) to editText.selectionEnd.coerceIn(0, it) }
}
