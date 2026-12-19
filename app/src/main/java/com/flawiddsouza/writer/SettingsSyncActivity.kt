package com.flawiddsouza.writer

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NavUtils
import com.flawiddsouza.writer.attachments.AttachmentMessages
import com.flawiddsouza.writer.attachments.Attachments
import com.flawiddsouza.writer.sync.SyncManager

// Signing in to a Quick Note account, the sync status, and the account actions Quick Note's own
// Settings has: create an account, reset a forgotten password with the recovery phrase, change
// the password, a new recovery phrase, and turning on encryption.
class SettingsSyncActivity : AppCompatActivity(), SyncManager.Listener {
    private companion object {
        const val SYNCING_DELAY = 500L
    }

    private val main = Handler(Looper.getMainLooper())
    // the status says "2 minutes ago", so it is redrawn while the screen is open
    private val tick = object : Runnable {
        override fun run() {
            render()
            main.postDelayed(this, 30_000)
        }
    }

    private val showSyncing = Runnable { render() }

    // The line about attachments not on the server yet, read off the main thread. Attachments
    // tells its listeners of every upload status change, so the line goes once they upload.
    private val renderUploads = Runnable {
        Attachments.readExecutor.execute {
            val (waiting, refused) = Attachments.store.uploadCounts()
            main.post {
                if (!isDestroyed) {
                    view<TextView>(R.id.sync_attachments).apply {
                        val line = AttachmentMessages.uploads(waiting, refused)
                        text = line
                        visibility = if (line == null) View.GONE else View.VISIBLE
                    }
                }
            }
        }
    }

    private enum class Form { SIGN_IN, REGISTER, RESET }

    private var form = Form.SIGN_IN
    private var showChangePassword = false
    // one account action at a time; its button says what is happening
    private var busy = false
    private var phraseDialog: AlertDialog? = null

    private fun <T : View> view(id: Int): T = findViewById(id)
    private fun text(id: Int) = view<EditText>(id).text.toString()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings_sync)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setTitle(R.string.sync_heading)

        if (savedInstanceState != null) {
            form = Form.valueOf(savedInstanceState.getString("form", Form.SIGN_IN.name))
            showChangePassword = savedInstanceState.getBoolean("showChangePassword")
        }

        view<Button>(R.id.sign_in_button).setOnClickListener { signIn() }
        view<Button>(R.id.show_register).setOnClickListener { showForm(Form.REGISTER) }
        view<Button>(R.id.show_reset).setOnClickListener { showForm(Form.RESET) }
        view<Button>(R.id.register_button).setOnClickListener { register() }
        view<Button>(R.id.register_back).setOnClickListener { showForm(Form.SIGN_IN) }
        view<Button>(R.id.reset_button).setOnClickListener { resetPassword() }
        view<Button>(R.id.reset_back).setOnClickListener { showForm(Form.SIGN_IN) }
        view<Button>(R.id.sync_now).setOnClickListener { SyncManager.syncNow() }
        view<Button>(R.id.show_change_password).setOnClickListener {
            showChangePassword = true
            render()
            view<EditText>(R.id.current_password).requestFocus()
        }
        view<Button>(R.id.change_password_cancel).setOnClickListener {
            showChangePassword = false
            clearFields(R.id.current_password, R.id.new_password, R.id.new_password_confirm)
            showError(R.id.change_password_error, null)
            render()
        }
        view<Button>(R.id.change_password_button).setOnClickListener { changePassword() }
        view<Button>(R.id.sign_out).setOnClickListener { confirmSignOut() }
        view<Button>(R.id.encryption_button).setOnClickListener {
            if (SyncManager.encrypted) confirmNewRecoveryPhrase() else confirmEncryption()
        }

        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("form", form.name)
        outState.putBoolean("showChangePassword", showChangePassword)
    }

    override fun onStart() {
        super.onStart()
        SyncManager.addListener(this)
        Attachments.addPreparingListener(renderUploads)
        main.post(tick)
    }

    override fun onStop() {
        super.onStop()
        SyncManager.removeListener(this)
        Attachments.removePreparingListener(renderUploads)
        main.removeCallbacks(tick)
        main.removeCallbacks(showSyncing)
    }

    override fun onDestroy() {
        super.onDestroy()
        // shown again by the next screen while the phrase waits
        phraseDialog?.dismiss()
    }

    override fun onSyncStatusChanged() = render()

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            NavUtils.navigateUpFromSameTask(this)
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun showForm(next: Form) {
        form = next
        listOf(R.id.sign_in_error, R.id.register_error, R.id.reset_error).forEach { showError(it, null) }
        render()
    }

    // everything shown follows from the sign in and sync state as it is now
    private fun render() {
        SyncManager.pendingPhrase?.let { if (phraseDialog == null) showPhrase(it) }

        val signedIn = SyncManager.signedIn
        view<View>(R.id.signed_out).visibility = if (signedIn) View.GONE else View.VISIBLE
        view<View>(R.id.signed_in).visibility = if (signedIn) View.VISIBLE else View.GONE

        if (!signedIn) {
            val reason = SyncManager.signedOutReason
            view<TextView>(R.id.signed_out_reason).apply {
                text = reason
                visibility = if (reason == null) View.GONE else View.VISIBLE
            }
            view<View>(R.id.form_sign_in).visibility = if (form == Form.SIGN_IN) View.VISIBLE else View.GONE
            view<View>(R.id.form_register).visibility = if (form == Form.REGISTER) View.VISIBLE else View.GONE
            view<View>(R.id.form_reset).visibility = if (form == Form.RESET) View.VISIBLE else View.GONE
            // while an action runs, such as a sign out still clearing the device, these would do nothing
            listOf(R.id.sign_in_button, R.id.register_button, R.id.reset_button).forEach { view<Button>(it).isEnabled = !busy }
            return
        }

        view<TextView>(R.id.signed_in_as).text = getString(R.string.sync_signed_in_as_prefix) + " " + SyncManager.email
        view<TextView>(R.id.sync_connection).text = when (SyncManager.connection) {
            SyncManager.Connection.CONNECTED -> "Connected. Changes sync as you make them."
            SyncManager.Connection.CONNECTING -> "Connecting…"
            SyncManager.Connection.OFFLINE -> "Offline. Changes sync once Writer can reach the server."
        }

        val syncedAt = SyncManager.lastSyncedAt
        view<TextView>(R.id.sync_last_synced).text = if (syncedAt == 0L) "Not synced yet" else "Last synced ${ago(syncedAt)}"
        val failedAt = SyncManager.lastFailedAt
        view<TextView>(R.id.sync_last_failure).apply {
            val failing = failedAt > syncedAt
            text = if (failing) "Last attempt ${ago(failedAt)} failed: ${SyncManager.lastFailure}" else null
            visibility = if (failing) View.VISIBLE else View.GONE
        }
        renderUploads.run()

        // A sync that ends within half a second shows nothing, so routine syncs do not flash the button.
        val syncingFor = if (SyncManager.syncingSince == 0L) -1L else System.currentTimeMillis() - SyncManager.syncingSince
        main.removeCallbacks(showSyncing)
        if (syncingFor in 0 until SYNCING_DELAY) {
            main.postDelayed(showSyncing, SYNCING_DELAY - syncingFor)
        }
        view<Button>(R.id.sync_now).apply {
            val showing = syncingFor >= SYNCING_DELAY
            setText(if (showing) R.string.sync_syncing else R.string.sync_now)
            isEnabled = !busy && !showing
        }

        view<View>(R.id.account_buttons).visibility = if (showChangePassword) View.GONE else View.VISIBLE
        view<View>(R.id.form_change_password).visibility = if (showChangePassword) View.VISIBLE else View.GONE

        val connected = SyncManager.connection == SyncManager.Connection.CONNECTED
        val encrypted = SyncManager.encrypted
        view<TextView>(R.id.encryption_text).setText(if (encrypted) R.string.sync_encrypted_text else R.string.sync_not_encrypted_text)
        view<Button>(R.id.encryption_button).apply {
            if (!busy) {
                setText(if (encrypted) R.string.sync_new_recovery_phrase else R.string.sync_turn_on_encryption)
            }
            // both need the account's key or the server, which a connection brings
            isEnabled = !busy && connected
        }
        view<View>(R.id.encryption_hint).visibility = if (connected) View.GONE else View.VISIBLE
        listOf(R.id.show_change_password, R.id.sign_out).forEach { view<Button>(it).isEnabled = !busy }
    }

    private fun ago(time: Long): String {
        val seconds = (System.currentTimeMillis() - time) / 1000
        return when {
            seconds < 60 -> "just now"
            seconds < 3600 -> (seconds / 60).let { "$it minute${if (it == 1L) "" else "s"} ago" }
            seconds < 86400 -> (seconds / 3600).let { "$it hour${if (it == 1L) "" else "s"} ago" }
            else -> android.text.format.DateUtils.getRelativeTimeSpanString(time).toString()
        }
    }

    private fun showError(id: Int, message: String?) {
        view<TextView>(id).apply {
            text = message
            visibility = if (message == null) View.GONE else View.VISIBLE
        }
    }

    private fun clearFields(vararg ids: Int) = ids.forEach { view<EditText>(it).setText("") }

    // Runs one account action: the button says what is happening while it runs, the fields keep
    // what was typed, and a failure shows under the button.
    private fun run(
        button: Int, busyLabel: Int, error: Int, fields: List<Int>,
        start: (SyncManager.Done) -> Unit, succeeded: () -> Unit,
    ) {
        if (busy) {
            return
        }
        busy = true
        showError(error, null)
        val buttonView = view<Button>(button)
        val label = buttonView.text
        buttonView.setText(busyLabel)
        buttonView.isEnabled = false
        fields.forEach { view<EditText>(it).isEnabled = false }
        start(SyncManager.Done { failure ->
            // a result for a screen closed or rotated meanwhile; the new screen shows the state
            if (isDestroyed) {
                return@Done
            }
            busy = false
            buttonView.text = label
            buttonView.isEnabled = true
            fields.forEach { view<EditText>(it).isEnabled = true }
            if (failure != null) {
                showError(error, failure)
                render()
            } else {
                succeeded()
                render()
            }
        })
    }

    private fun required(error: Int, vararg ids: Int): Boolean {
        if (ids.any { text(it).isEmpty() }) {
            showError(error, "Fill in every field.")
            return false
        }
        return true
    }

    private fun signIn() {
        if (!required(R.id.sign_in_error, R.id.sign_in_email, R.id.sign_in_password)) return
        val fields = listOf(R.id.sign_in_email, R.id.sign_in_password)
        run(R.id.sign_in_button, R.string.sync_signing_in, R.id.sign_in_error, fields,
            { SyncManager.signIn(text(R.id.sign_in_email).trim(), text(R.id.sign_in_password), it) },
            { clearFields(*fields.toIntArray()) })
    }

    private fun register() {
        if (!required(R.id.register_error, R.id.register_email, R.id.register_password, R.id.register_confirm)) return
        if (text(R.id.register_password) != text(R.id.register_confirm)) {
            showError(R.id.register_error, getString(R.string.sync_passwords_differ))
            return
        }
        val fields = listOf(R.id.register_email, R.id.register_password, R.id.register_confirm)
        run(R.id.register_button, R.string.sync_registering, R.id.register_error, fields,
            { SyncManager.register(text(R.id.register_email).trim(), text(R.id.register_password), it) },
            {
                clearFields(*fields.toIntArray())
                form = Form.SIGN_IN
            })
    }

    private fun resetPassword() {
        if (!required(R.id.reset_error, R.id.reset_email, R.id.reset_phrase, R.id.reset_password, R.id.reset_confirm)) return
        if (text(R.id.reset_password) != text(R.id.reset_confirm)) {
            showError(R.id.reset_error, getString(R.string.sync_passwords_differ))
            return
        }
        val fields = listOf(R.id.reset_email, R.id.reset_phrase, R.id.reset_password, R.id.reset_confirm)
        run(R.id.reset_button, R.string.sync_resetting, R.id.reset_error, fields,
            { SyncManager.resetPassword(text(R.id.reset_email).trim(), text(R.id.reset_phrase), text(R.id.reset_password), it) },
            {
                clearFields(*fields.toIntArray())
                form = Form.SIGN_IN
            })
    }

    private fun changePassword() {
        if (!required(R.id.change_password_error, R.id.current_password, R.id.new_password, R.id.new_password_confirm)) return
        if (text(R.id.new_password) != text(R.id.new_password_confirm)) {
            showError(R.id.change_password_error, getString(R.string.sync_passwords_differ))
            return
        }
        val fields = listOf(R.id.current_password, R.id.new_password, R.id.new_password_confirm)
        run(R.id.change_password_button, R.string.sync_changing_password, R.id.change_password_error, fields,
            { SyncManager.changePassword(text(R.id.current_password), text(R.id.new_password), it) },
            {
                clearFields(*fields.toIntArray())
                showChangePassword = false
                AlertDialog.Builder(this)
                    .setTitle("Password changed")
                    .setMessage("Your new password is ready to use. Other devices signed in to this account need it the next time they sign in.")
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            })
    }

    // Signing out of an encrypted account deletes this device's notes and attachments, since they
    // are stored decrypted here, after naming what has not synced (design.md in the quick-note
    // repository, Logging out). Without encryption they stay.
    private fun confirmSignOut() {
        if (!SyncManager.encrypted) {
            AlertDialog.Builder(this)
                .setTitle("Sign out of ${SyncManager.email}?")
                .setMessage("Your notes stay on this device but stop syncing. The account keeps its notes.")
                .setPositiveButton("Sign out") { _, _ -> signOut() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        Thread {
            val warning = SyncManager.signOutWarning()
            main.post {
                if (isDestroyed) return@post
                AlertDialog.Builder(this)
                    .setTitle("Sign out of ${SyncManager.email}?")
                    .setMessage(warning.message)
                    .setPositiveButton(if (warning.anythingAtRisk) "Sign out anyway" else "Sign out") { _, _ -> signOut() }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }.start()
    }

    private fun signOut() {
        val button = view<Button>(R.id.sign_out)
        busy = true
        button.isEnabled = false
        SyncManager.signOut { error ->
            busy = false
            if (isDestroyed) {
                if (error != null) Toast.makeText(applicationContext, error, Toast.LENGTH_LONG).show()
                return@signOut
            }
            render()
            if (error != null) {
                AlertDialog.Builder(this)
                    .setTitle("Not everything was deleted")
                    .setMessage(error)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    private fun confirmEncryption() {
        AlertDialog.Builder(this)
            .setTitle("Turn on encryption?")
            .setMessage("Your notes will be encrypted on this device before they are sent. Only your password or the recovery phrase shown next can unlock them. Encryption cannot be turned off.")
            .setPositiveButton("Turn on encryption") { _, _ ->
                run(R.id.encryption_button, R.string.sync_encrypting, R.id.encryption_error, emptyList(),
                    { SyncManager.encryptAccount(it) }, {})
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmNewRecoveryPhrase() {
        AlertDialog.Builder(this)
            .setTitle("Replace recovery phrase?")
            .setMessage("Your current recovery phrase will stop working. Write down the new phrase when it appears.")
            .setPositiveButton("Replace phrase") { _, _ ->
                run(R.id.encryption_button, R.string.sync_making_phrase, R.id.encryption_error, emptyList(),
                    { SyncManager.newRecoveryPhrase(it) }, {})
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // The recovery phrase, shown once. It cannot be dismissed until the user says it is written down.
    private fun showPhrase(phrase: String) {
        val density = resources.displayMetrics.density
        val padding = (20 * density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
        }
        layout.addView(TextView(this).apply {
            text = "Write these twelve words down and keep them somewhere safe. They are the only way back into your notes if you forget your password. They are shown once and not stored anywhere."
            textSize = 14f
        })
        layout.addView(TextView(this).apply {
            text = phrase
            typeface = Typeface.MONOSPACE
            textSize = 16f
            setTextIsSelectable(true)
            setPadding(0, padding, 0, padding / 2)
        })
        val copy = Button(this).apply { text = "Copy" }
        copy.setOnClickListener {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Recovery phrase", phrase))
            copy.text = "Copied"
            main.postDelayed({ copy.text = "Copy" }, 2000)
        }
        layout.addView(copy, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val saved = CheckBox(this).apply { text = "I have written it down" }
        layout.addView(saved)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Your recovery phrase")
            .setView(layout)
            .setCancelable(false)
            .setPositiveButton("Done") { _, _ ->
                SyncManager.phraseWrittenDown()
                phraseDialog = null
            }
            .show()
        phraseDialog = dialog
        val done = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        done.isEnabled = false
        saved.setOnCheckedChangeListener { _, checked -> done.isEnabled = checked }
    }
}
