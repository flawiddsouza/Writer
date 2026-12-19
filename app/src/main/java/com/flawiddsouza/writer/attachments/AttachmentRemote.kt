package com.flawiddsouza.writer.attachments

import com.flawiddsouza.writer.attachments.AttachmentFormat.FormatError
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

// Talking to the server about attachments: the upload queue and downloads. Text sync never waits
// on any of it. format.md in the quick-note repository has the routes, design.md (Uploading,
// Showing) the answers. Quick Note's
// Web-UI/src/attachments/remote.js is the reference.
//
// The queue runs on its own executor, one step at a time: a start, one part, or a complete. After
// every step it picks the smallest waiting attachment again, so a long video never holds up images
// attached after it. Nothing here touches Android, so the JVM tests run it against a fake server.
class AttachmentRemote(
    private val store: AttachmentStore,
    private val http: Http,
    private val executor: Executor,
    private val scheduler: Scheduler,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    // one request to the Quick Note API, throwing IOException when the server cannot be reached
    interface Http {
        class Response(val status: Int, val body: ByteArray, val contentType: String?)
        fun send(method: String, path: String, token: String, json: String? = null, bytes: ByteArray? = null): Response
    }

    fun interface Cancelable {
        fun cancel()
    }

    interface Scheduler {
        fun schedule(delayMs: Long, task: Runnable): Cancelable
    }

    // What is sent with while signed in. `enabled` is attachmentsEnabled. Compared by identity, so
    // an answer that arrives after signing out or a new sign in is ignored.
    class Session(val token: String, val encrypted: Boolean, val enabled: Boolean)

    // Why there is no session: signed out, a sign in on its way (at start, or after the server
    // refused the token), or the last sign in could not reach the server.
    enum class NoSession { SIGNED_OUT, SIGNING_IN, OFFLINE }

    // Why an attachment cannot be shown. SIGNING_IN passes once the sign in ends, and the session
    // listeners hear of that end.
    enum class Kind { OFFLINE, SIGNING_IN, SIGNED_OUT, MISSING, UNFINISHED, UNCONVERTIBLE, BROKEN }
    class Problem(val kind: Kind) : Exception(kind.name)

    class HttpError(val status: Int, val body: JSONObject?) : Exception("HTTP $status")
    private class Stale : Exception()

    // What the queue did when it stopped: nothing left that can go now, nothing that can go yet
    // while an attachment is still being made here (its end runs the queue again), waiting on a
    // retry, waiting on the account (signed out, or attachments switched off), or waiting on a sign
    // in: the server refused the token (401), or a new session replaced the one a request used,
    // and the new session runs the queue again.
    enum class Idle { DONE, PREPARING, RETRY, WAITING, SIGN_IN }

    companion object {
        const val HOUR = 3600000L
        const val BACKOFF_START = 60000L
    }

    @Volatile var session: Session? = null
        private set
    // why `session` is null, when it is
    @Volatile var noSession = NoSession.SIGNED_OUT
        private set
    @Volatile var onUnauthorized: () -> Unit = {}
    // told the account's attachment limit in bytes whenever a 507 answer gives it
    @Volatile var onLimit: (Long) -> Unit = {}

    private val uploadListeners = CopyOnWriteArraySet<(String) -> Unit>()
    private val idleListeners = CopyOnWriteArraySet<(Idle) -> Unit>()

    // told of every change of an entry's upload status: uploaded, refused for space, failed, or
    // queued again, so an open note shows it, such as "Not uploaded: storage full"
    fun addUploadListener(listener: (String) -> Unit) = uploadListeners.add(listener)
    private fun uploadChanged(id: String) = uploadListeners.forEach { it(id) }
    fun addIdleListener(listener: (Idle) -> Unit) = idleListeners.add(listener)
    fun removeIdleListener(listener: (Idle) -> Unit) = idleListeners.remove(listener)

    // told of every new session and every change of why there is none, such as the editor loading
    // again what showed "Log in to load"
    private val sessionListeners = CopyOnWriteArraySet<() -> Unit>()
    fun addSessionListener(listener: () -> Unit) = sessionListeners.add(listener)
    fun removeSessionListener(listener: () -> Unit) = sessionListeners.remove(listener)

    // `why` says why there is no session when `newSession` is null
    fun setSession(newSession: Session?, why: NoSession = NoSession.SIGNED_OUT) {
        // before the session, so whoever finds none reads why. Left alone with a session, so a
        // read that found none just before never reads a reason meant for later.
        if (newSession == null) {
            noSession = why
        }
        session = newSession
        if (newSession != null) {
            kick()
        }
        sessionListeners.forEach { it() }
    }

    private fun call(current: Session, method: String, path: String, json: JSONObject? = null, bytes: ByteArray? = null): Http.Response {
        val response = http.send(method, path, current.token, json?.toString(), bytes)
        // an answer that arrives after signing out or switching accounts is ignored
        if (session !== current) {
            throw Stale()
        }
        if (response.status == 401) {
            onUnauthorized()
        }
        if (response.status !in 200..299) {
            val body = if (response.contentType?.contains("json") == true) {
                try { JSONObject(String(response.body, Charsets.UTF_8)) } catch (e: Exception) { null }
            } else null
            throw HttpError(response.status, body)
        }
        return response
    }

    private fun Http.Response.json(): JSONObject? =
        if (contentType?.contains("json") == true) JSONObject(String(body, Charsets.UTF_8)) else null

    // ---------- the upload queue (only touched on the executor)

    private val pending = AtomicBoolean(false)
    private var backoffUntil = 0L
    private var backoffDelay = BACKOFF_START
    private var backoffTimer: Cancelable? = null
    private val received = HashMap<String, MutableSet<Int>>() // id -> parts the server has, from the last start
    private val skipped = HashSet<String>() // ids left until the next kick, such as one another upload holds
    private val restarted = HashSet<String>() // ids started again after a 404 since the last kick

    // Runs the queue: on attach and after every sync, which also ends a backoff early.
    fun kick() {
        if (!pending.compareAndSet(false, true)) {
            return
        }
        executor.execute {
            pending.set(false)
            backoffUntil = 0
            skipped.clear()
            restarted.clear()
            backoffTimer?.cancel()
            backoffTimer = null
            val idle = try {
                drain()
            } catch (e: Exception) {
                Idle.RETRY
            }
            idleListeners.forEach { it(idle) }
        }
    }

    private fun due(entry: AttachmentStore.Entry) = entry.id !in skipped && clock() >= entry.holdUntil

    private fun backOff() {
        backoffUntil = clock() + backoffDelay
        backoffTimer = scheduler.schedule(backoffDelay) { kick() }
        backoffDelay = minOf(backoffDelay * 2, HOUR)
    }

    // the device's own check of its parts, without the key: sizes and the layout byte
    private fun ownPartsPass(entry: AttachmentStore.Entry): Boolean {
        val parts = entry.parts ?: return false
        val part0 = store.getPart(entry.id, 0) ?: return false
        if (part0[0] != (if (parts == 1) AttachmentFormat.LAYOUT_IMAGE else AttachmentFormat.LAYOUT_VIDEO)) {
            return false
        }
        return (1 until parts).all { store.getPart(entry.id, it) != null }
    }

    private fun drain(): Idle {
        while (true) {
            val current = session
            if (current == null) {
                return idleWithoutSession()
            }
            if (!current.encrypted || !current.enabled) {
                return Idle.WAITING
            }
            if (clock() < backoffUntil) {
                return Idle.RETRY
            }
            // entries held for an hour or skipped until the next sync wait for a later kick
            val (waiting, preparing) = store.waitingAndPreparing()
            val entry = waiting.firstOrNull { due(it) } ?: return if (preparing) Idle.PREPARING else Idle.DONE
            try {
                step(current, entry)
                backoffDelay = BACKOFF_START
            } catch (e: Stale) {
                // signed out, a sign in started, or a new session took over and runs the queue again
                return if (session == null) idleWithoutSession() else Idle.SIGN_IN
            } catch (e: IOException) {
                backOff()
                return Idle.RETRY
            } catch (e: HttpError) {
                when {
                    // 507 is the server's answer for a full account, not a fault: handled below
                    e.status == 408 || (e.status >= 500 && e.status != 507) -> {
                        backOff()
                        return Idle.RETRY
                    }
                    // sign in again (onUnauthorized started it)
                    e.status == 401 -> return Idle.SIGN_IN
                    // wait until attachments are on again
                    e.status == 403 -> return Idle.WAITING
                    e.status == 507 -> {
                        val limit = e.body?.opt("limit")
                        // the account's limit, for the line's note, before the note is shown
                        if (limit is Number) {
                            onLimit(limit.toLong())
                        }
                        val tooLarge = limit is Number && entry.size > limit.toLong()
                        store.setUpload(entry.id, if (tooLarge) AttachmentStore.TOO_LARGE else AttachmentStore.FULL, clock(), clock() + HOUR)
                        uploadChanged(entry.id)
                    }
                    e.status == 409 || e.status == 404 -> {
                        // A 404 to the start itself is no answer of the server's, such as a proxy
                        // without the route, and neither is one to every upload started again.
                        // Starting again at once would repeat it without end.
                        if (e.status == 404 && (entry.id !in received || !restarted.add(entry.id))) {
                            received.remove(entry.id)
                            backOff()
                            return Idle.RETRY
                        }
                        received.remove(entry.id)
                        val parts = e.body?.optJSONArray("received")
                        if (e.status == 409 && parts != null) {
                            received[entry.id] = parts.toIntSet()
                        } else if (e.status == 409) {
                            // another upload holds this id: try again at the next sync
                            skipped.add(entry.id)
                        }
                    }
                    e.status == 400 || e.status == 413 -> {
                        received.remove(entry.id)
                        // passing its own check, the refusal is the server's fault: retried hourly
                        if (ownPartsPass(entry)) {
                            store.setUpload(entry.id, AttachmentStore.QUEUED, clock(), clock() + HOUR)
                        } else {
                            store.setUpload(entry.id, AttachmentStore.FAILED, clock())
                        }
                        uploadChanged(entry.id)
                    }
                    else -> {
                        backOff()
                        return Idle.RETRY
                    }
                }
            }
        }
    }

    // Signed out, the queue waits for a sign in. Signed in, it waits on the sign in, and the
    // upload job signs in itself when none is on its way.
    private fun idleWithoutSession() = if (noSession == NoSession.SIGNED_OUT) Idle.WAITING else Idle.SIGN_IN

    private fun JSONArray.toIntSet(): MutableSet<Int> = (0 until length()).mapTo(HashSet()) { getInt(it) }

    // One step of one attachment: start, or one part, or complete.
    private fun step(current: Session, entry: AttachmentStore.Entry) {
        val id = entry.id
        val parts = entry.parts
        // a waiting entry missing parts is never sent, and it goes unless it is being made
        if (parts == null || !store.isComplete(entry)) {
            if (!store.preparingHeld(id)) {
                store.deleteEntry(id)
            }
            received.remove(id)
            skipped.add(id)
            return
        }
        val have = received[id]
        if (have == null) {
            val data = call(current, "POST", "/attachments/$id", JSONObject().put("parts", parts).put("bytes", entry.size)).json()
            if (data?.optBoolean("stored") == true) {
                uploaded(entry)
                return
            }
            received[id] = data?.optJSONArray("received")?.toIntSet() ?: HashSet()
            if (entry.upload != AttachmentStore.QUEUED || entry.holdUntil != 0L) {
                store.setUpload(id, AttachmentStore.QUEUED, holdUntil = 0)
                uploadChanged(id)
            }
            return
        }
        for (n in 0 until parts) {
            if (n !in have) {
                val bytes = store.getPart(id, n) ?: run {
                    received.remove(id)
                    return
                }
                call(current, "PUT", "/attachments/$id/parts/$n", bytes = bytes)
                have.add(n)
                return
            }
        }
        call(current, "POST", "/attachments/$id/complete")
        uploaded(entry)
    }

    private fun uploaded(entry: AttachmentStore.Entry) {
        received.remove(entry.id)
        if (entry.size > AttachmentStore.CACHE_LIMIT / 2) {
            // a video larger than half the cache is never kept, so one video cannot empty it
            store.deleteEntry(entry.id)
        } else {
            store.setUpload(entry.id, null, clock(), 0)
            store.evict(entry.id)
        }
        uploadChanged(entry.id)
    }

    // ---------- reading

    class LoadedHead(val head: AttachmentFormat.Head, val entry: AttachmentStore.Entry?)

    // why nothing can be read while there is no session
    private fun withoutSession() = when (noSession) {
        NoSession.SIGNED_OUT -> Kind.SIGNED_OUT
        NoSession.SIGNING_IN -> Kind.SIGNING_IN
        NoSession.OFFLINE -> Kind.OFFLINE
    }

    // Only a 404 says the server lacks it. Anything else may pass, such as a proxy's 429, so it
    // never reads as a broken attachment. A 401 starts a sign in (onUnauthorized), and a session
    // replaced meanwhile tells the session listeners. Both are SIGNING_IN, read again when the
    // listeners hear of the new session or of why there is none.
    private fun read(method: String, path: String): Http.Response {
        val current = session ?: throw Problem(withoutSession())
        try {
            return call(current, method, path)
        } catch (e: HttpError) {
            throw Problem(when (e.status) {
                404 -> Kind.MISSING
                401 -> Kind.SIGNING_IN
                else -> Kind.OFFLINE
            })
        } catch (e: IOException) {
            throw Problem(Kind.OFFLINE)
        } catch (e: Stale) {
            throw Problem(if (session == null) withoutSession() else Kind.SIGNING_IN)
        }
    }

    private fun fetchPart(id: String, n: Int): ByteArray = read("GET", "/attachments/$id/parts/$n").body

    // A write to the cache while something is shown. When it fails, such as on a full disk, the
    // attachment still shows and only downloads again next time.
    private fun keep(write: () -> Unit) {
        try {
            write()
        } catch (e: Exception) {
            // not kept
        }
    }

    // Part 0 opened, from the cache or the server. Throws Problem when it cannot be shown. Blocks.
    fun loadHead(key: String, id: String): LoadedHead {
        // before any read, so a download that lands after signing out is not kept
        val generation = store.generation
        val entry = store.getEntry(id)
        val cached = store.getPart(id, 0)
        if (cached != null) {
            try {
                val head = AttachmentFormat.openPart0(key, cached)
                keep { store.touch(id) }
                return LoadedHead(head, store.getEntry(id))
            } catch (e: FormatError) {
                if (entry == null || entry.upload != null) {
                    throw Problem(Kind.BROKEN)
                }
                store.dropDownloadedPart(id, 0)
            }
        }
        if (entry?.upload != null) {
            // this device's own copy is gone or unfinished, so the server cannot have it either
            throw Problem(when (entry.upload) {
                AttachmentStore.UNFINISHED -> Kind.UNFINISHED
                AttachmentStore.UNCONVERTIBLE -> Kind.UNCONVERTIBLE
                else -> Kind.MISSING
            })
        }
        val bytes = fetchPart(id, 0)
        val head = try {
            AttachmentFormat.openPart0(key, bytes)
        } catch (e: FormatError) {
            throw Problem(Kind.BROKEN)
        }
        keep { store.saveDownloadedPart(id, head.parts, 0, bytes, generation) }
        return LoadedHead(head, store.getEntry(id))
    }

    // Data part n of a video whose head is open, decrypted. Saved to the cache unless the video
    // is larger than half of it. Blocks.
    fun loadDataPart(key: String, id: String, head: LoadedHead, n: Long): ByteArray {
        val video = head.head as AttachmentFormat.VideoHead
        val generation = store.generation
        val cached = store.getPart(id, n.toInt())
        if (cached != null) {
            try {
                return AttachmentFormat.openDataPart(key, video, n, cached)
            } catch (e: FormatError) {
                if (store.getEntry(id)?.upload != null) {
                    throw Problem(Kind.BROKEN)
                }
                store.dropDownloadedPart(id, n.toInt())
            }
        }
        if (store.getEntry(id)?.let { it.upload != null } == true) {
            throw Problem(Kind.MISSING)
        }
        val bytes = fetchPart(id, n.toInt())
        val plain = try {
            AttachmentFormat.openDataPart(key, video, n, bytes)
        } catch (e: FormatError) {
            throw Problem(Kind.BROKEN)
        }
        if (video.header.size <= AttachmentStore.CACHE_LIMIT / 2) {
            keep { store.saveDownloadedPart(id, video.parts, n.toInt(), bytes, generation) }
        }
        return plain
    }
}
