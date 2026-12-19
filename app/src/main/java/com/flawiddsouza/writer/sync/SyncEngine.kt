package com.flawiddsouza.writer.sync

import android.os.Handler
import android.os.Looper
import com.flawiddsouza.writer.attachments.AttachmentFormat
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// Syncs the rows in NoteStore with Quick Note, as its Web-UI/src/sync.js does. Syncing pulls
// every row the server wrote after the seq this device last saw, then pushes the dirty rows with
// their versions. A push the server rejects, because the row changed on another device
// meanwhile, is merged here (NoteStore.applyServerRows) and pushed again. The websocket only says
// "something changed, pull"; rows always travel over HTTP.
//
// For an encrypted account, titles, contents and names are encrypted with the data key on the
// way out and decrypted on the way in. The rows on the device are plain.
//
// Everything that touches the server or the rows runs on one thread, so one sync runs at a time.
class SyncEngine(private val store: NoteStore, private val callbacks: Callbacks) {

    interface Callbacks {
        fun onRowsChanged()
        fun onSyncRunning(running: Boolean)
        fun onSynced()
        fun onSyncFailed(error: Exception)
        // the account is encrypted and this device has no key: log in again to get it
        fun onLocked()
        fun onConnection(connected: Boolean)
        // the account settings every pull carries: whether attachments are switched on
        fun onAccountSettings(attachmentsEnabled: Boolean)
    }

    // `dataKey` is the account's data key for an encrypted account, null otherwise
    class Session(val token: String, val dataKey: String?)

    class LockedException : Exception("The account is encrypted and this device has no key")

    // a sync whose session was ended or replaced while a request was out stops there
    private class StaleSession : Exception()

    private val executor = Executors.newSingleThreadExecutor { Thread(it, "quick-note-sync") }
    private val main = Handler(Looper.getMainLooper())
    private val queued = AtomicBoolean(false)

    @Volatile var session: Session? = null
        private set
    @Volatile private var accountEncrypted = false

    fun setSession(newSession: Session?) {
        session = newSession
        if (newSession != null) {
            sync()
        }
    }

    // runs `task` on the sync thread after anything already queued there, and waits for it
    fun <T> runExclusive(task: () -> T): T = executor.submit(Callable { task() }).get()

    // runs `task` on the sync thread after anything already queued there
    fun post(task: () -> Unit) = executor.execute(task)

    // Pulls, then pushes. A request made while a sync runs queues one more after it.
    fun sync() {
        if (session == null) {
            return
        }
        if (queued.compareAndSet(false, true)) {
            executor.execute {
                queued.set(false)
                runSync()
            }
        }
    }

    private fun runSync() {
        val current = session ?: return
        callbacks.onSyncRunning(true)
        try {
            pull(current)
            if (store.mergeCategoriesByNameIfDue()) {
                callbacks.onRowsChanged()
            }
            push(current)
            callbacks.onSynced()
        } catch (e: StaleSession) {
            // ended on purpose, nothing to report
        } catch (e: LockedException) {
            callbacks.onLocked()
        } catch (e: Exception) {
            callbacks.onSyncFailed(e)
        } finally {
            callbacks.onSyncRunning(false)
        }
    }

    private fun request(current: Session, send: () -> Any): JSONObject {
        val result = send()
        if (session !== current) {
            throw StaleSession()
        }
        return result as JSONObject
    }

    private fun label(id: String, field: String) = "$id:$field"

    private fun encrypt(current: Session, text: String, label: String) =
        QuickNoteCrypto.encryptText(current.dataKey!!, text, label)

    private fun decrypt(current: Session, text: String, label: String) =
        QuickNoteCrypto.decryptText(current.dataKey!!, text, label)

    private fun toWire(current: Session, row: NoteStore.WireCategory) = JSONObject()
        .put("id", row.id)
        .put("name", if (row.deleted || !accountEncrypted) row.name else encrypt(current, row.name, label(row.id, "name")))
        .put("created", row.created).put("modified", row.modified).put("version", row.version).put("deleted", row.deleted)

    private fun toWire(current: Session, row: NoteStore.WireNote): JSONObject {
        val plain = row.deleted || !accountEncrypted
        // the ids of the attachments the note uses, read from the plain text, for the server's cleanup
        val attachments = if (row.deleted) emptyList() else AttachmentFormat.idsUsed(row.title, row.content)
        return JSONObject()
            .put("id", row.id)
            .put("categoryId", row.categoryId ?: JSONObject.NULL)
            .put("title", if (plain) row.title else encrypt(current, row.title, label(row.id, "title")))
            .put("content", if (plain) row.content else encrypt(current, row.content, label(row.id, "content")))
            .put("attachments", JSONArray(attachments))
            .put("created", row.created).put("modified", row.modified).put("version", row.version).put("deleted", row.deleted)
    }

    private fun categoriesFromWire(current: Session, rows: JSONArray, encrypted: Boolean) = (0 until rows.length()).map { index ->
        val row = rows.getJSONObject(index)
        val id = row.getString("id")
        val deleted = row.getBoolean("deleted")
        val name = row.getString("name")
        NoteStore.WireCategory(
            id, if (deleted || !encrypted) name else decrypt(current, name, label(id, "name")),
            row.getString("created"), row.getString("modified"), row.getInt("version"), deleted,
        )
    }

    private fun notesFromWire(current: Session, rows: JSONArray, encrypted: Boolean) = (0 until rows.length()).map { index ->
        val row = rows.getJSONObject(index)
        val id = row.getString("id")
        val deleted = row.getBoolean("deleted")
        val plain = deleted || !encrypted
        NoteStore.WireNote(
            id, if (row.isNull("categoryId")) null else row.getString("categoryId"),
            if (plain) row.getString("title") else decrypt(current, row.getString("title"), label(id, "title")),
            if (plain) row.getString("content") else decrypt(current, row.getString("content"), label(id, "content")),
            row.getString("created"), row.getString("modified"), row.getInt("version"), deleted,
        )
    }

    private fun checkKey(current: Session, encrypted: Boolean) {
        if (encrypted && current.dataKey == null) {
            throw LockedException()
        }
    }

    private fun pull(current: Session) {
        var since = store.seq
        var more = true
        while (more) {
            val page = request(current) { QuickNoteApi.get("/changes?since=$since", current.token) }
            val encrypted = page.getBoolean("encrypted")
            accountEncrypted = encrypted
            callbacks.onAccountSettings(page.optBoolean("attachmentsEnabled"))
            checkKey(current, encrypted)
            val categories = categoriesFromWire(current, page.getJSONArray("categories"), encrypted)
            val notes = notesFromWire(current, page.getJSONArray("notes"), encrypted)
            since = page.getLong("seq")
            more = page.getBoolean("more")
            store.applyServerRows(categories, notes, since)
            if (categories.isNotEmpty() || notes.isNotEmpty()) {
                callbacks.onRowsChanged()
            }
        }
    }

    private fun push(current: Session) {
        repeat(5) {
            val categories = store.pendingCategories()
            val notes = store.pendingNotes()
            if (categories.isEmpty() && notes.isEmpty()) {
                return
            }

            var again = false
            for (offset in 0 until maxOf(notes.size, 1) step PUSH_BATCH_SIZE) {
                val batchCategories = if (offset == 0) categories else emptyList()
                val batchNotes = notes.subList(offset, minOf(offset + PUSH_BATCH_SIZE, notes.size))
                val wire = JSONObject()
                    .put("categories", JSONArray(batchCategories.map { toWire(current, it) }))
                    .put("notes", JSONArray(batchNotes.map { toWire(current, it) }))

                val result = request(current) { QuickNoteApi.post("/changes", wire, current.token) }
                val accepted = result.getJSONObject("accepted")
                if (store.acceptPushed(
                        batchCategories, batchNotes,
                        acceptedRows(accepted.getJSONArray("categories")), acceptedRows(accepted.getJSONArray("notes")),
                        result.getLong("before"), result.getLong("seq"),
                    )) {
                    again = true
                }

                val rejected = result.getJSONObject("rejected")
                val rejectedCategories = rejected.getJSONArray("categories")
                val rejectedNotes = rejected.getJSONArray("notes")
                if (rejectedCategories.length() > 0 || rejectedNotes.length() > 0) {
                    again = true
                    checkKey(current, accountEncrypted)
                    store.applyServerRows(
                        categoriesFromWire(current, rejectedCategories, accountEncrypted),
                        notesFromWire(current, rejectedNotes, accountEncrypted),
                    )
                    callbacks.onRowsChanged()
                }
            }

            if (!again) {
                return
            }
        }
    }

    private fun acceptedRows(rows: JSONArray) = (0 until rows.length()).map {
        val row = rows.getJSONObject(it)
        NoteStore.Accepted(row.getString("id"), row.getInt("version"))
    }

    // Turns the account on to encryption: every row goes to the server encrypted with the data
    // key, together with the account's new keys, in one request (see Quick Note's API/sync.js).
    // Every row has to be in step with the server first. Blocks; call it off the main thread.
    fun encryptAccount(password: String, encryption: Account.Encryption, dataKey: String) = runExclusive {
        val current = session ?: throw IllegalStateException("Not signed in")
        pull(current)
        push(current)
        if (store.hasPendingChanges()) {
            throw IllegalStateException("Some notes are not synced yet. Check the connection and try again.")
        }

        val wire = JSONObject()
            .put("password", password)
            .put("encryption", encryption.toJson())
            .put("categories", JSONArray(store.liveCategories().map {
                JSONObject().put("id", it.id).put("version", it.version).put("name", QuickNoteCrypto.encryptText(dataKey, it.name, label(it.id, "name")))
            }))
            .put("notes", JSONArray(store.liveNotes().map {
                JSONObject().put("id", it.id).put("version", it.version)
                    .put("title", QuickNoteCrypto.encryptText(dataKey, it.title, label(it.id, "title")))
                    .put("content", QuickNoteCrypto.encryptText(dataKey, it.content, label(it.id, "content")))
            }))

        val result = request(current) { QuickNoteApi.post("/encrypt", wire, current.token) }
        store.markEncrypted(result.getLong("seq"))
        session = Session(current.token, dataKey)
        accountEncrypted = true
    }

    // --- the websocket ---

    private var websocket: WebSocket? = null
    private var websocketUrl: String? = null
    private var reconnectDelay = 1000L
    private val reconnect = Runnable { openWebsocket() }

    // Opens the websocket and keeps it open, reconnecting with a growing pause. Each connection
    // starts with a sync, and every message from the server that names a seq ahead of this
    // device's triggers one. Call on the main thread.
    fun connect(url: String) {
        disconnect()
        websocketUrl = url
        reconnectDelay = 1000
        openWebsocket()
    }

    private fun openWebsocket() {
        val url = websocketUrl ?: return
        lateinit var ws: WebSocket
        ws = QuickNoteApi.client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = main.post {
                if (websocket === ws) {
                    reconnectDelay = 1000
                    callbacks.onConnection(true)
                    sync()
                }
            }.let {}

            override fun onMessage(webSocket: WebSocket, text: String) {
                val seq = try { JSONObject(text).getLong("seq") } catch (e: Exception) { return }
                executor.execute {
                    if (seq > store.seq) {
                        sync()
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = closed(null)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = closed(response?.code)

            // A token past its 30 days is refused; reconnecting with it would never succeed, so
            // the sign in is renewed instead, which connects again.
            fun closed(status: Int?) = main.post {
                if (websocket !== ws) {
                    return@post
                }
                websocket = null
                callbacks.onConnection(false)
                if (status == 401) {
                    callbacks.onSyncFailed(ApiException(401, "Sign in expired"))
                    return@post
                }
                main.postDelayed(reconnect, reconnectDelay)
                reconnectDelay = minOf(reconnectDelay * 2, 30_000)
            }.let {}
        })
        websocket = ws
    }

    // Call on the main thread.
    fun disconnect() {
        main.removeCallbacks(reconnect)
        websocketUrl = null
        websocket?.let {
            websocket = null
            it.close(1000, null)
            callbacks.onConnection(false)
        }
    }

    // Stops syncing; the rows stay. A sync in flight stops at its next request.
    fun stop() {
        disconnect()
        session = null
    }

    companion object {
        private const val PUSH_BATCH_SIZE = 200
    }
}
