package com.flawiddsouza.writer.sync

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.flawiddsouza.writer.WriterDatabaseHandler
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
// leaves out (see res/xml/backup_rules.xml).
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
    private val pushSoon = Runnable { engine.sync() }

    @JvmStatic var connection = Connection.OFFLINE
        private set

    @JvmStatic val email: String get() = prefs.getString("email", "")!!
    @JvmStatic val signedIn: Boolean get() = email.isNotEmpty()
    @JvmStatic val encrypted: Boolean get() = prefs.getBoolean("encrypted", false)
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
                        recordFailure(e)
                        main.postDelayed(loginRetry, loginRetryDelay)
                        loginRetryDelay = minOf(loginRetryDelay * 2, 60_000)
                    }
                }
                return@execute
            }
            main.post {
                loginInFlight = false
                if (this.email == email) {
                    loginRetryDelay = 5_000
                    useLogin(result)
                }
            }
        }
    }

    private fun useLogin(result: Account.Login) {
        prefs.edit().apply {
            putBoolean("encrypted", result.encrypted)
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
                if (foreground) {
                    connection = Connection.CONNECTING
                    notifyStatus()
                    engine.connect(websocketUrl())
                }
            }
        }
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
        account(done, { Account.changePassword(token, encrypted, keyCache, dataKey, currentPassword, newPassword) }) { newKeyCache ->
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
        account(done, {
            val keys = Account.encryptionFor(password)
            engine.encryptAccount(keys.authKey, keys.encryption, keys.dataKey)
            keys
        }) { keys ->
            pendingPhrase = keys.phrase
            dataKey = keys.dataKey
            prefs.edit()
                .putBoolean("encrypted", true)
                .putString("key_salt", keys.keyCache.salt)
                .putString("master_key", keys.keyCache.masterKey)
                .putString("password", "")
                .apply()
        }
    }

    // Stops syncing. The notes stay on this device, and signing in again to the same account
    // continues from where it stopped.
    @JvmStatic
    fun signOut() = signOut(null)

    private fun signOut(reason: String?) {
        main.removeCallbacks(loginRetry)
        engine.stop()
        token = null
        dataKey = null
        connection = Connection.OFFLINE
        prefs.edit()
            .remove("email").remove("password").remove("encrypted").remove("key_salt").remove("master_key")
            .remove("last_synced_at").remove("last_failed_at").remove("last_failure")
            .putString("signed_out_reason", reason)
            .putBoolean("signed_out_reason_shown", false)
            .apply()
        notifyStatus()
    }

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
    }

    override fun onSyncFailed(error: Exception) {
        recordFailure(error)
        if (error is ApiException && error.status == 401) {
            main.post {
                token = null
                engine.stop()
                login()
            }
        }
    }

    override fun onLocked() {
        main.post {
            token = null
            engine.stop()
            login()
        }
    }

    override fun onConnection(connected: Boolean) {
        main.post {
            if (signedIn) {
                connection = if (connected) Connection.CONNECTED else Connection.OFFLINE
                notifyStatus()
            }
        }
    }
}
