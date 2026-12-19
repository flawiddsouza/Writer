package com.flawiddsouza.writer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.flawiddsouza.writer.attachments.Attach
import com.flawiddsouza.writer.attachments.AttachProblems
import com.flawiddsouza.writer.attachments.AttachmentFormat
import com.flawiddsouza.writer.attachments.Attachments
import com.flawiddsouza.writer.sync.NoteStore
import com.flawiddsouza.writer.sync.SyncManager

// Writer in other apps' Share menu for images and videos, through the activity alias ShareTarget,
// which is enabled only while Writer can attach (Attachments.updateShareTarget). Asks whether to
// start a new note or add to an existing one, then appends each attachment's line at the end.
// The shared files are copied into app storage before this closes, since the read permission
// ends with it. design.md in the quick-note repository, Writer.
//
// Only dialogs, so the manifest keeps it through rotation (configChanges) rather than making it
// again. Work runs on its own thread, and its answer shows only while this activity is still there.
class ShareActivity : Activity() {
    private class Note(val localId: Long, val label: String)

    private companion object {
        const val ASK_NOTIFICATIONS = 1
        // how much of a note without a title is read for its label
        const val START_READ = 1000
    }

    private var uris: List<Uri> = emptyList()
    // the shared files described, once a note is chosen
    private var picked: List<Attach.Picked> = emptyList()
    // the note chosen while the notification permission is being asked, null for a new note
    private var waitingFor: Long? = null

    private val gone: Boolean get() = isFinishing || isDestroyed

    // runs `show` on the main thread unless this activity went away meanwhile
    private fun onUi(show: () -> Unit) = runOnUiThread {
        if (!gone) {
            show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!SyncManager.canAttach) {
            val switchedOff = SyncManager.signedIn && SyncManager.encrypted
            Toast.makeText(this, if (switchedOff) "Attachments are off for this account." else AttachProblems.ACCOUNT_NEEDED, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        uris = sharedUris(intent)
        if (uris.isEmpty()) {
            finish()
            return
        }
        askWhere()
    }

    // the first step, which Back on the list of notes comes back to
    private fun askWhere() {
        AlertDialog.Builder(this)
            .setTitle(if (uris.size == 1) "Add this to Writer" else "Add these ${uris.size} files to Writer")
            .setItems(arrayOf("New note", "Add to an existing note")) { _, which ->
                if (which == 0) add(null) else pickNote()
            }
            .setOnCancelListener { finish() }
            .show()
    }

    @Suppress("DEPRECATION")
    private fun sharedUris(intent: Intent): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList()
        else -> emptyList()
    }

    // The notes matching `query`, newest first, as the note list's search matches them
    // (NoteSearch). Only titles and the start of a note without one are read. Off the main thread.
    private fun readNotes(query: String): List<Note> {
        val db = WriterDatabaseHandler.getInstance(applicationContext).readableDatabase
        val columns = "_id, title, CASE WHEN title IS NULL OR title = '' THEN substr(body, 1, $START_READ) END"
        val cursor = if (query.isEmpty()) db.rawQuery("SELECT $columns FROM entries ORDER BY updated_at DESC", null)
        else NoteSearch.search(db, null, query, columns)
        return cursor.use {
            buildList {
                while (it.moveToNext()) {
                    val title = AttachmentFormat.withoutKeys(it.getString(1)) ?: ""
                    // keys swapped out before the cut (design.md, Note lists and snippets)
                    val start = AttachmentFormat.snippet(AttachmentFormat.startOf(it.getString(2) ?: "", START_READ), 300).replace(Regex("[\r\n]+"), " ")
                    add(Note(it.getLong(0), title.ifEmpty { start }.take(80).ifEmpty { "(empty note)" }))
                }
            }
        }
    }

    // The notes to add to, with a search box. Back returns to the first step.
    private fun pickNote() {
        Thread {
            val notes = readNotes("")
            onUi {
                if (notes.isEmpty()) {
                    add(null)
                    return@onUi
                }
                showNotes(notes)
            }
        }.start()
    }

    private fun showNotes(first: List<Note>) {
        val dp = resources.displayMetrics.density
        var notes = first
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList(first.map { it.label }))
        val search = EditText(this).apply {
            hint = "Search notes"
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
        }
        val none = TextView(this).apply {
            text = "No notes match"
            setPadding((16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt())
        }
        val list = ListView(this).apply { this.adapter = adapter }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), 0)
            addView(search)
            // a fixed height, so the dialog and its search box stay put while the results change
            addView(FrameLayout(this@ShareActivity).apply {
                addView(list)
                addView(none)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (320 * dp).toInt()))
        }
        list.emptyView = none
        val dialog = AlertDialog.Builder(this)
            .setTitle("Add to which note?")
            .setView(content)
            .setOnCancelListener { askWhere() }
            .create()
        list.setOnItemClickListener { _, _, position, _ ->
            dialog.dismiss()
            add(notes[position].localId)
        }
        // only the latest query's results show
        var asked = 0
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(text: Editable?) {
                val query = text.toString()
                val mine = ++asked
                Thread {
                    val found = readNotes(query)
                    onUi {
                        if (mine == asked) {
                            notes = found
                            adapter.clear()
                            adapter.addAll(found.map { it.label })
                        }
                    }
                }.start()
            }
        })
        dialog.show()
    }

    // `localId` null starts a new note in Main. The first video shared asks for the notification
    // permission first (the re-encoding notification needs it), then adds whatever the answer.
    // The files' types and names are read off the main thread, since each is a provider call.
    private fun add(localId: Long?) {
        val context = applicationContext
        val uris = uris
        // the type the sharing app named, for a provider that names none
        val sharedType = intent.type
        Thread {
            val described = uris.map { Attach.describe(context, it, sharedType) }
            onUi {
                picked = described
                if (described.any { Attach.isVideo(it) } && Attachments.shouldAskNotifications(this)) {
                    Attachments.explainNotifications(this, ask = {
                        waitingFor = localId
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), ASK_NOTIFICATIONS)
                    }, skip = { addNow(localId) })
                    return@onUi
                }
                addNow(localId)
            }
        }.start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == ASK_NOTIFICATIONS && !gone) {
            addNow(waitingFor)
        }
    }

    @Suppress("DEPRECATION")
    private fun addNow(localId: Long?) {
        val progress = ProgressDialog(this).apply {
            setMessage("Adding…")
            setCancelable(false)
            show()
        }
        val context = applicationContext
        val picked = picked
        Thread {
            val lines = ArrayList<String>()
            val problems = ArrayList<String>()
            for (file in picked) {
                val result = Attach.attach(context, file, copyNow = true)
                if (result is Attach.Result.Line) {
                    lines.add(result.line)
                }
                AttachProblems.shareLine(result)?.let { problems.add(it) }
            }
            if (lines.isNotEmpty()) {
                // while Writer is still visible, so the upload goes on once this closes
                Attachments.scheduleUploadJob()
            }
            var noteGone = false
            if (lines.isNotEmpty()) {
                val store = NoteStore.get(WriterDatabaseHandler.getInstance(context))
                if (localId != null) {
                    // the note is read again: sync may have deleted it meanwhile
                    noteGone = !store.appendLine(localId, lines.joinToString("\n"))
                }
                if (localId == null || noteGone) {
                    store.addNote("", lines.joinToString("\n"), null)
                }
            }
            runOnUiThread {
                // a toast needs no window, so it shows even when this activity is gone
                if (noteGone) {
                    Toast.makeText(context, "That note was deleted, so a new note holds the attachments.", Toast.LENGTH_LONG).show()
                } else if (lines.isNotEmpty()) {
                    Toast.makeText(context, if (localId == null) "Added to a new note" else "Added to the note", Toast.LENGTH_SHORT).show()
                }
                if (gone) {
                    if (problems.isNotEmpty()) {
                        Toast.makeText(context, problems.joinToString("\n"), Toast.LENGTH_LONG).show()
                    }
                    return@runOnUiThread
                }
                progress.dismiss()
                if (problems.isEmpty()) {
                    finish()
                } else {
                    AlertDialog.Builder(this)
                        .setMessage(problems.joinToString("\n"))
                        .setPositiveButton(android.R.string.ok, null)
                        .setOnDismissListener { finish() }
                        .show()
                }
            }
        }.start()
    }
}
