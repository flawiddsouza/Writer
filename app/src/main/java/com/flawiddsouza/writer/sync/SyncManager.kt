package com.flawiddsouza.writer.sync

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.flawiddsouza.writer.NoteDrafts
import com.flawiddsouza.writer.WriterDatabaseHandler
import com.flawiddsouza.writer.attachments.AttachmentRemote
import com.flawiddsouza.writer.attachments.Attachments
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

// The Quick Note account this device syncs with, and the sync status shown to the user, as
// Quick Note's Web-UI/src/store.js keeps them. Signs in when the app starts, keeps the websocket
// open while the app is in the foreground, and pushes a change made here a moment after it is
// made. Everything public is called on the main thread, and listeners are told there.
//
// Settings hold the email and, for an account without encryption, the password. An encrypted
// account keeps the stretched password and its salt instead (the key cache), and the password
// itself is never stored. They live in their own preferences file, which Android's cloud backup
// leaves out (see res/xml/data_extraction_rules.xml).
object SyncManager : SyncEngine.Callbacks {

    enum class Connection { OFFLINE, CONNECTING, CONNECTED }

    interface Listener {
        fun onSyncStatusChanged() {}
        // rows changed by sync: notes from another device, or a conflict copy
        fun onRowsChanged() {}
    }

    // the end of an account action started from a screen: `error` is null on success, or the reason it failed
    fun interface Done {
        fun done(error: String?)
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var helper: WriterDatabaseHandler
    private lateinit var store: NoteStore
    private lateinit var engine: SyncEngine
    private val main = Handler(Looper.getMainLooper())
    private val accountExecutor = Executors.newSingleThreadExecutor { Thread(it, "quick-note-account") }
    private val listeners = CopyOnWriteArraySet<Listener>()

    private var token: String? = null
    private var dataKey: String? = null
    private var foreground = false
    private var loginInFlight = false
    private var loginRetryDelay = 5_000L
    private val loginRetry = Runnable { login() }
    // upload jobs waiting on a sign in, told when it fails, with whether to try again later
    private val uploadSignInWaiters = ArrayList<(Boolean) -> Unit>()
    private val pushSoon = Runnable { engine.sync() }

    @JvmStatic var connection = Connection.OFFLINE
        private set

    @JvmStatic val email: String get() = prefs.getString("email", "")!!
    @JvmStatic val signedIn: Boolean get() = email.isNotEmpty()
    @JvmStatic val encrypted: Boolean get() = prefs.getBoolean("encrypted", false)
    // whether the server's operator switched attachments on for the account, read again at every pull
    @JvmStatic val attachmentsEnabled: Boolean get() = prefs.getBoolean("attachments_enabled", false)
    // Attaching exists only while signed in to an encrypted account with attachments switched
    // on: otherwise no attach button, Ctrl+I does nothing, and Writer is not in the Share menu.
    @JvmStatic val canAttach: Boolean get() = signedIn && encrypted && attachmentsEnabled
    // the account's attachment limit in bytes, as the server last gave it when it refused an
    // upload for space, 0 until then
    @JvmStatic val attachmentsLimit: Long get() = prefs.getLong("attachments_limit", 0)
    private val password: String get() = prefs.getString("password", "")!!
    private val keyCache: Account.KeyCache?
        get() = prefs.getString("key_salt", null)?.let { Account.KeyCache(it, prefs.getString("master_key", "")!!) }

    // when the last sync finished without an error, 0 for never
    @JvmStatic val lastSyncedAt: Long get() = prefs.getLong("last_synced_at", 0)
    // when the last sync failed, and why; only of interest while it is later than the last success
    @JvmStatic val lastFailedAt: Long get() = prefs.getLong("last_failed_at", 0)
    @JvmStatic val lastFailure: String? get() = prefs.getString("last_failure", null)
    // why this device was signed out without being asked to, until the next sign in
    @JvmStatic val signedOutReason: String? get() = prefs.getString("signed_out_reason", null)

    // A recovery phrase just made, kept in memory only until the user says it is written down,
    // so a screen rotated or reopened meanwhile still shows it. It is never stored.
    @JvmStatic var pendingPhrase: String? = null
        private set

    @JvmStatic
    fun phraseWrittenDown() {
        pendingPhrase = null
    }

    @JvmStatic
    fun init(context: Context) {
        prefs = context.getSharedPreferences("quick_note_sync", Context.MODE_PRIVATE)
        helper = WriterDatabaseHandler.getInstance(context)
        store = NoteStore.get(helper)
        Account.wordlist = context.assets.open("bip39-english.txt").bufferedReader().readLines()
        engine = SyncEngine(store, this)

        Attachments.remote.onUnauthorized = {
            main.post {
                if (token != null) {
                    signInAgain()
                }
            }
        }
        // a commit, so the note "Too large for this account's storage" that follows reads it
        Attachments.remote.onLimit = { limit ->
            if (signedIn) {
                prefs.edit().putLong("attachments_limit", limit).commit()
            }
        }
        // signed in, the first start signs in (onStart)
        if (signedIn) {
            Attachments.remote.setSession(null, AttachmentRemote.NoSession.SIGNING_IN)
        }
        // A network that comes back after a sign in failed to reach the server signs in at once,
        // so attachments stop saying "Connect to load" without waiting for the next retry.
        context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post {
                    if (signedIn && token == null && !loginInFlight && Attachments.remote.noSession == AttachmentRemote.NoSession.OFFLINE) {
                        loginRetryDelay = 5_000
                        login()
                    }
                }
            }
        })
        Attachments.updateShareTarget(canAttach)
        resumeClear()

        NoteStore.localChangeListener = {
            main.post {
                main.removeCallbacks(pushSoon)
                main.postDelayed(pushSoon, 100)
            }
        }

        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                foreground = true
                if (token == null) login() else engine.connect(websocketUrl())
                Attachments.scheduleUploadJob()
            }

            override fun onStop(owner: LifecycleOwner) {
                foreground = false
                engine.disconnect()
            }
        })
    }

    @JvmStatic fun addListener(listener: Listener) = listeners.add(listener)
    @JvmStatic fun removeListener(listener: Listener) = listeners.remove(listener)

    private fun notifyStatus() = main.post { listeners.forEach { it.onSyncStatusChanged() } }

    private fun websocketUrl() = "${QuickNoteApi.websocketUrl}?token=$token"

    // the error in the words the Sync screen shows
    private fun describe(error: Exception): String = when (error) {
        is IOException -> "Could not reach the server. Check the connection."
        is ApiException -> error.message?.takeIf { it.isNotBlank() } ?: "The server refused the request (${error.status})."
        else -> error.message ?: error.toString()
    }

    // --- signing in ---

    // Logs in with what settings hold and starts syncing; also how a device gets the data key once
    // the account was encrypted from another device, and how a token past its 30 days is
    // replaced. A server that cannot be reached is tried again, slower each time.
    private fun login() {
        val email = email
        if (email.isEmpty() || loginInFlight) {
            return
        }
        loginInFlight = true
        main.removeCallbacks(loginRetry)
        connection = Connection.CONNECTING
        notifyStatus()

        val password = password
        val keyCache = keyCache
        accountExecutor.execute {
            val result = try {
                Account.login(email, password, keyCache)
            } catch (e: Exception) {
                main.post {
                    loginInFlight = false
                    if (this.email != email) {
                        return@post
                    }
                    if (e is ApiException && e.status == 400) {
                        // the password or the account changed elsewhere
                        signOut("Writer was signed out of $email: ${describe(e).trimEnd('.')}. Sign in again with your current password to keep syncing.")
                    } else {
                        connection = Connection.OFFLINE
                        // attachments say "Connect to load" until a sign in reaches the server
                        Attachments.remote.setSession(null, AttachmentRemote.NoSession.OFFLINE)
                        recordFailure(e)
                        main.postDelayed(loginRetry, loginRetryDelay)
                        loginRetryDelay = minOf(loginRetryDelay * 2, 60_000)
                        failUploadSignIns(retry = true)
                    }
                }
                return@execute
            }
            main.post {
                loginInFlight = false
                if (this.email == email) {
                    loginRetryDelay = 5_000
                    // the session it sets runs the queue, which ends any waiting upload job
                    uploadSignInWaiters.clear()
                    useLogin(result)
                }
            }
        }
    }

    private fun useLogin(result: Account.Login) {
        prefs.edit().apply {
            putBoolean("encrypted", result.encrypted)
            putBoolean("attachments_enabled", result.attachmentsEnabled)
            putString("key_salt", result.keyCache?.salt)
            putString("master_key", result.keyCache?.masterKey)
            if (result.encrypted) {
                putString("password", "")
            }
            remove("signed_out_reason")
            remove("signed_out_reason_shown")
        }.apply()
        dataKey = result.dataKey
        token = result.token
        connect()
    }

    // The rows are moved to this account first (see NoteStore.attach), after any sync in flight.
    private fun connect() {
        val email = email
        val session = SyncEngine.Session(token!!, dataKey)
        accountExecutor.execute {
            engine.runExclusive { store.attach(email) }
            main.post {
                if (this.email != email || token != session.token) {
                    return@post
                }
                engine.setSession(session)
                updateAttachmentSession()
                if (foreground) {
                    connection = Connection.CONNECTING
                    notifyStatus()
                    engine.connect(websocketUrl())
                }
            }
        }
    }

    // The upload queue follows the sign in, and Writer is in the Share menu only while it can attach.
    // Signed in without a token, the queue has no session already, and the sign in on its way
    // sets one (signInAgain, login).
    private fun updateAttachmentSession() {
        val token = token
        if (token != null && signedIn) {
            Attachments.remote.setSession(AttachmentRemote.Session(token, encrypted, attachmentsEnabled))
        } else if (!signedIn) {
            Attachments.remote.setSession(null)
        }
        Attachments.updateShareTarget(canAttach)
        if (canAttach) {
            Attachments.scheduleUploadJob()
        }
    }

    // An upload job started with no sign in in this process, such as after Android stopped Writer
    // in the background: signs in with the saved key cache, which sets the queue's session.
    // `failed` runs on the main thread when no sign in comes of it: signed out, or the server
    // could not be reached (`retry` true).
    @JvmStatic
    fun signInForUploads(failed: (retry: Boolean) -> Unit) {
        main.post {
            when {
                !signedIn -> failed(false)
                // signed in, the session is on its way to the queue
                token != null -> {}
                else -> {
                    uploadSignInWaiters.add(failed)
                    if (!loginInFlight) {
                        loginRetryDelay = 5_000
                        login()
                    }
                }
            }
        }
    }

    private fun failUploadSignIns(retry: Boolean) {
        val waiters = uploadSignInWaiters.toList()
        uploadSignInWaiters.clear()
        waiters.forEach { it(retry) }
    }

    // Runs an account call off the main thread and hands its result back on it. Listeners hear of
    // the result too, so a screen opened again meanwhile shows it, such as a recovery phrase.
    private fun <R> account(done: Done, call: () -> R, then: (R) -> Unit = {}) {
        accountExecutor.execute {
            try {
                val value = call()
                main.post {
                    then(value)
                    done.done(null)
                    notifyStatus()
                }
            } catch (e: Exception) {
                main.post { done.done(describe(e)) }
            }
        }
    }

    @JvmStatic
    fun signIn(email: String, password: String, done: Done) = account(done, { Account.login(email, password) }) { result ->
        prefs.edit().putString("email", email).putString("password", password).apply()
        useLogin(result)
    }

    // the recovery phrase to show once is left in pendingPhrase
    @JvmStatic
    fun register(email: String, password: String, done: Done) = account(done, {
        Account.register(email, password)
    }) { (login, phrase) ->
        pendingPhrase = phrase
        prefs.edit().putString("email", email).apply()
        useLogin(login)
    }

    @JvmStatic
    fun resetPassword(email: String, phrase: String, newPassword: String, done: Done) = account(done, {
        Account.resetPassword(email, phrase, newPassword)
        Account.login(email, newPassword)
    }) { result ->
        prefs.edit().putString("email", email).putString("password", newPassword).apply()
        useLogin(result)
    }

    @JvmStatic
    fun changePassword(currentPassword: String, newPassword: String, done: Done) {
        val token = token ?: return done.done("Not connected yet. Try again in a moment.")
        val encrypted = encrypted
        val keyCache = keyCache
        val dataKey = dataKey
        val email = email
        account(done, { Account.changePassword(token, encrypted, keyCache, dataKey, currentPassword, newPassword) }) { newKeyCache ->
            if (this.email != email) {
                return@account // signed out meanwhile, which deleted the keys these would put back
            }
            prefs.edit().apply {
                putString("key_salt", newKeyCache?.salt)
                putString("master_key", newKeyCache?.masterKey)
                if (!encrypted) {
                    putString("password", newPassword)
                }
            }.apply()
        }
    }

    // the new recovery phrase to show once is left in pendingPhrase
    @JvmStatic
    fun newRecoveryPhrase(done: Done) {
        val token = token ?: return done.done("Not connected yet. Try again in a moment.")
        val dataKey = dataKey ?: return done.done("Not connected yet. Try again in a moment.")
        account(done, { Account.newRecoveryPhrase(token, dataKey) }) { pendingPhrase = it }
    }

    // turns an account without encryption on to it; the recovery phrase is left in pendingPhrase
    @JvmStatic
    fun encryptAccount(done: Done) {
        val password = password
        val email = email
        account(done, {
            val keys = Account.encryptionFor(password)
            engine.encryptAccount(keys.authKey, keys.encryption, keys.dataKey)
            keys
        }) { keys ->
            pendingPhrase = keys.phrase
            if (this.email != email) {
                return@account // signed out meanwhile, as in changePassword
            }
            dataKey = keys.dataKey
            prefs.edit()
                .putBoolean("encrypted", true)
                .putString("key_salt", keys.keyCache.salt)
                .putString("master_key", keys.keyCache.masterKey)
                .putString("password", "")
                .apply()
            updateAttachmentSession()
        }
    }

    // Stops syncing. Signing out of an encrypted account deletes the device's notes, categories,
    // attachments and account settings, since notes are stored decrypted here (design.md in the
    // quick-note repository, Logging out). Without encryption the notes stay, and signing in again
    // to the same account continues from where it stopped. `done` runs on the main thread once
    // the device is cleared, with what could not be deleted, or null.
    @JvmStatic
    fun signOut(done: Done?) = signOut(null, encrypted, done)

    // The automatic sign-out (a password changed elsewhere) keeps the data, so nothing unsynced is lost.
    private fun signOut(reason: String?, clear: Boolean = false, done: Done? = null) {
        main.removeCallbacks(loginRetry)
        engine.stop()
        token = null
        dataKey = null
        connection = Connection.OFFLINE
        Attachments.remote.setSession(null)
        // nothing uploads until the next sign in, which schedules the job again
        Attachments.cancelUploadJob()
        failUploadSignIns(retry = false)
        prefs.edit()
            .remove("email").remove("password").remove("encrypted").remove("key_salt").remove("master_key")
            .remove("attachments_enabled").remove("attachments_limit")
            .remove("last_synced_at").remove("last_failed_at").remove("last_failure")
            .putString("signed_out_reason", reason)
            .putBoolean("signed_out_reason_shown", false)
            .putBoolean(CLEAR_PENDING, clear)
            .apply()
        Attachments.updateShareTarget(false)
        notifyStatus()
        if (!clear) {
            done?.done(null)
            return
        }
        clearDevice(done)
    }

    // Deletes the device's notes and attachments after signing out of an encrypted account. A
    // clear the app stopped in, such as being swiped away while a video was still being made,
    // runs again at the next start (init), so the notes never stay readable on a signed-out device.
    private const val CLEAR_PENDING = "clear_pending"

    // at start: a clear left unfinished by signing out of an encrypted account runs again
    @JvmStatic
    fun resumeClear() {
        if (!signedIn && prefs.getBoolean(CLEAR_PENDING, false)) {
            clearDevice(null)
        }
    }

    private fun clearDevice(done: Done?) {
        accountExecutor.execute {
            // each clear runs whatever the other did, and a failure is told, never a quiet success
            val left = ArrayList<String>()
            try {
                Attachments.clearForSignOut()
            } catch (e: Exception) {
                android.util.Log.e("SyncManager", "Could not delete the attachments", e)
                left.add("attachments")
            }
            try {
                // the text of notes that were open in the editor
                NoteDrafts.of(Attachments.app).deleteAll()
                engine.runExclusive { store.clearAll() }
            } catch (e: Exception) {
                android.util.Log.e("SyncManager", "Could not delete the notes", e)
                left.add(0, "notes")
            }
            if (left.isEmpty()) {
                prefs.edit().remove(CLEAR_PENDING).apply()
            }
            main.post {
                listeners.forEach { it.onRowsChanged() }
                done?.done(if (left.isEmpty()) null else
                    "Writer signed out, but could not delete the ${left.joinToString(" and ")} on this device. " +
                    "To delete them, clear Writer's storage in Android's settings for the app.")
            }
        }
    }

    // What signing out would lose: changes made here that have not reached the account, for the
    // warning. Blocks, so call it off the main thread.
    @JvmStatic
    fun signOutWarning() = SignOutWarning(store.unsyncedCount() + Attachments.store.unsyncedCount())

    // the reason has been shown; the Sync screen keeps showing it until the next sign in
    @JvmStatic
    fun signedOutReasonShown() {
        prefs.edit().putBoolean("signed_out_reason_shown", true).apply()
    }

    @JvmStatic
    fun signedOutReasonToShow(): String? =
        signedOutReason?.takeUnless { prefs.getBoolean("signed_out_reason_shown", false) }

    @JvmStatic
    fun syncNow() {
        if (token == null) {
            loginRetryDelay = 5_000
            login()
        } else {
            engine.sync()
        }
    }

    // Replaces the database with a backup. The backup's rows no longer match the server, so
    // they are pushed again as new rows of this account, and the server's answer merges them
    // with the rows it has.
    @JvmStatic
    fun restoreDatabase(copy: Runnable, done: Done) {
        val email = email
        account(done, {
            engine.runExclusive {
                helper.close()
                copy.run()
                store.afterRestore(email.ifEmpty { null })
            }
        }) {
            listeners.forEach { it.onRowsChanged() }
        }
    }

    private fun recordFailure(error: Exception) {
        prefs.edit().putLong("last_failed_at", System.currentTimeMillis()).putString("last_failure", describe(error)).apply()
        notifyStatus()
    }

    // when the sync running now started, 0 while none runs
    @JvmStatic var syncingSince = 0L
        private set

    // --- from the sync thread ---

    override fun onSyncRunning(running: Boolean) {
        main.post {
            syncingSince = if (running) System.currentTimeMillis() else 0L
            notifyStatus()
        }
    }

    override fun onRowsChanged() {
        main.post { listeners.forEach { it.onRowsChanged() } }
    }

    override fun onSynced() {
        prefs.edit().putLong("last_synced_at", System.currentTimeMillis()).apply()
        notifyStatus()
        Attachments.remote.kick()
    }

    override fun onAccountSettings(attachmentsEnabled: Boolean) {
        main.post {
            if (signedIn && token != null && attachmentsEnabled != this.attachmentsEnabled) {
                prefs.edit().putBoolean("attachments_enabled", attachmentsEnabled).apply()
                updateAttachmentSession()
                notifyStatus()
            }
        }
    }

    override fun onSyncFailed(error: Exception) {
        recordFailure(error)
        if (error is ApiException && error.status == 401) {
            main.post { signInAgain() }
        }
    }

    override fun onLocked() {
        main.post { signInAgain() }
    }

    // The token is no good any more: refused, or the account locked. Attachments wait on the new
    // sign in rather than send the old token again.
    private fun signInAgain() {
        if (!signedIn) {
            return // signed out meanwhile, which stopped everything already
        }
        token = null
        engine.stop()
        Attachments.remote.setSession(null, AttachmentRemote.NoSession.SIGNING_IN)
        login()
    }

    override fun onConnection(connected: Boolean) {
        main.post {
            if (signedIn) {
                connection = if (connected) Connection.CONNECTED else Connection.OFFLINE
                notifyStatus()
                // The server answers again, so an open note loads what said "Connect to load"
                // (design.md in the quick-note repository, Showing). The device's network may have
                // stayed up meanwhile, so the network callbacks say nothing.
                if (connected) {
                    Attachments.notifyPreparingChanged()
                }
            }
        }
    }
}
