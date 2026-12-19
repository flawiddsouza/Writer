package com.flawiddsouza.writer.attachments

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

// The upload queue's answers (design.md in the quick-note repository, Uploading) and reading,
// against a fake Quick Note server that follows format.md's routes.
class AttachmentRemoteTest {

    // The routes of format.md, Quick Note API, in memory. Refuses what the API refuses, sizes
    // included (quick-note's API/attachments.js), so a wrong request fails the test.
    class FakeServer : AttachmentRemote.Http {
        companion object {
            const val PART_MAX = 2097168L
            const val PART0_MIN = 31
            const val DATA_PART_MIN = 17
            const val PARTS_MAX = 2147483647L
            private val ID = Regex("[0-9a-f]{32}")
            private val PART_NUMBER = Regex("0|[1-9][0-9]*")

            // the K and B bounds of format.md: every data part but the last is full
            fun validUploadSize(parts: Long, bytes: Long): Boolean {
                if (parts < 1 || parts > PARTS_MAX || bytes < PART0_MIN || bytes > parts * PART_MAX) {
                    return false
                }
                return parts == 1L || bytes >= PART0_MIN + (parts - 2) * PART_MAX + DATA_PART_MIN
            }

            // a JSON number with an integer value, as the API's Number.isSafeInteger takes it
            private fun wholeNumber(value: Any?): Long? {
                if (value !is Number) {
                    return null
                }
                val number = java.math.BigDecimal(value.toString())
                if (number.stripTrailingZeros().scale() > 0 || number.abs() > java.math.BigDecimal(9007199254740991L)) {
                    return null
                }
                return number.toLong()
            }
        }

        class Stored(val parts: Int, val bytes: Long, var stored: Boolean = false, val received: MutableMap<Int, ByteArray> = HashMap())

        val attachments = HashMap<String, Stored>()
        var enabled = true
        var limit = Long.MAX_VALUE
        val log = ArrayList<String>()
        // answers a request instead of the routes when it returns one, while `null` goes on to them
        var override: ((method: String, path: String) -> AttachmentRemote.Http.Response?)? = null
        var offline = false

        private fun json(status: Int, body: Any) =
            AttachmentRemote.Http.Response(status, body.toString().toByteArray(), "application/json; charset=utf-8")
        private fun empty(status: Int) = AttachmentRemote.Http.Response(status, ByteArray(0), null)

        private fun used() = attachments.values.sumOf { it.bytes }

        override fun send(method: String, path: String, token: String, json: String?, bytes: ByteArray?): AttachmentRemote.Http.Response {
            log.add("$method $path")
            if (offline) throw IOException("offline")
            override?.invoke(method, path)?.let { return it }
            val segments = path.trim('/').split('/')
            val id = segments[1]
            val goodId = ID.matches(id)
            val entry = attachments[id]
            return when {
                method == "POST" && segments.size == 2 -> {
                    val body = JSONObject(json!!)
                    val parts = wholeNumber(body.opt("parts"))
                    val total = wholeNumber(body.opt("bytes"))
                    if (!goodId || parts == null || total == null || !validUploadSize(parts, total)) return empty(400)
                    if (!enabled) return empty(403)
                    when {
                        entry?.stored == true -> json(200, JSONObject().put("stored", true))
                        entry != null && entry.parts.toLong() == parts && entry.bytes == total -> json(200, JSONObject().put("received", JSONArray(entry.received.keys.sorted())))
                        entry != null -> empty(409)
                        used() + total > limit -> json(507, JSONObject().put("limit", limit).put("used", used()))
                        else -> {
                            attachments[id] = Stored(parts.toInt(), total)
                            json(201, JSONObject().put("received", JSONArray()))
                        }
                    }
                }
                method == "PUT" -> {
                    // the API's order: 413, a bad id or n, a part too short, then the stored rows
                    if (bytes!!.size > PART_MAX) return empty(413)
                    if (!goodId || !PART_NUMBER.matches(segments[3])) return empty(400)
                    val n = segments[3].toIntOrNull() ?: return empty(404)
                    if (bytes.size < (if (n == 0) PART0_MIN else DATA_PART_MIN)) return empty(400)
                    when {
                        entry?.stored == true -> empty(200)
                        entry == null || n >= entry.parts -> empty(404)
                        n == 0 && bytes[0] != (if (entry.parts == 1) AttachmentFormat.LAYOUT_IMAGE else AttachmentFormat.LAYOUT_VIDEO) -> empty(400)
                        entry.received.containsKey(n) -> empty(200)
                        entry.received.values.sumOf { it.size.toLong() } + bytes.size > entry.bytes -> empty(400)
                        else -> {
                            entry.received[n] = bytes
                            empty(201)
                        }
                    }
                }
                method == "POST" && segments[2] == "complete" -> when {
                    !goodId -> empty(400)
                    entry?.stored == true -> empty(200)
                    entry == null -> empty(404)
                    entry.received.size == entry.parts && entry.received.values.sumOf { it.size.toLong() } == entry.bytes -> {
                        entry.stored = true
                        empty(201)
                    }
                    entry.received.size == entry.parts -> empty(400)
                    else -> json(409, JSONObject().put("received", JSONArray(entry.received.keys.sorted())))
                }
                method == "GET" -> {
                    if (!goodId || !PART_NUMBER.matches(segments[3])) return empty(400)
                    val n = segments[3].toIntOrNull() ?: return empty(404)
                    if (entry?.stored == true && n < entry.parts) AttachmentRemote.Http.Response(200, entry.received[n]!!, "application/octet-stream")
                    else empty(404)
                }
                else -> empty(404)
            }
        }
    }

    class FakeScheduler : AttachmentRemote.Scheduler {
        val delays = ArrayList<Long>()
        override fun schedule(delayMs: Long, task: Runnable): AttachmentRemote.Cancelable {
            delays.add(delayMs)
            return AttachmentRemote.Cancelable {}
        }
    }

    private lateinit var root: File
    private lateinit var records: InMemoryRecords
    private lateinit var store: AttachmentStore
    private lateinit var server: FakeServer
    private lateinit var scheduler: FakeScheduler
    private lateinit var remote: AttachmentRemote
    private val clock = FakeClock()
    private val idles = ArrayList<AttachmentRemote.Idle>()
    private val session = AttachmentRemote.Session("token", encrypted = true, enabled = true)

    @Before
    fun setUp() {
        root = scratchDir()
        records = InMemoryRecords()
        store = AttachmentStore(records, root, clock)
        server = FakeServer()
        scheduler = FakeScheduler()
        // the queue runs on the calling thread, so each kick drains it before returning
        remote = AttachmentRemote(store, server, { it.run() }, scheduler, clock)
        remote.addIdleListener { idles.add(it) }
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    // an image made here, as Attach does: row first, then its part, then queued
    private fun attachImage(): Pair<String, String> {
        val key = AttachmentFormat.newKey()
        val id = AttachmentFormat.attachmentId(key)
        val webp = java.util.Base64.getDecoder().decode("UklGRkAAAABXRUJQVlA4IDQAAADwAQCdASoBAAEAAQAcJaACdLoB+AAETAAA/vW4f/6aR40jxpHxcP/ugT90CfugT/3NoAAA")
        store.startPreparing(id, store.generation)
        store.savePreparedPart(id, store.generation, 0, AttachmentFormat.sealImage(key, AttachmentFormat.PictureHeader("image/webp", 1, 1), webp))
        store.finishPreparing(id, store.generation, 1)
        return key to id
    }

    // a video of two data parts, the first full
    private fun attachVideo(): Pair<String, String> {
        val key = AttachmentFormat.newKey()
        val id = AttachmentFormat.attachmentId(key)
        val size = AttachmentFormat.DATA_PART_SIZE + 100L
        val mp4 = ByteArray(size.toInt()) { (it % 7).toByte() }
        val sealer = AttachmentFormat.VideoSealer(key)
        val webp = java.util.Base64.getDecoder().decode("UklGRkAAAABXRUJQVlA4IDQAAADwAQCdASoBAAEAAQAcJaACdLoB+AAETAAA/vW4f/6aR40jxpHxcP/ugT90CfugT/3NoAAA")
        store.startPreparing(id, store.generation)
        store.savePreparedPart(id, store.generation, 1, sealer.sealData(1, false, mp4, AttachmentFormat.DATA_PART_SIZE))
        store.savePreparedPart(id, store.generation, 2, sealer.sealData(2, true, mp4.copyOfRange(AttachmentFormat.DATA_PART_SIZE, size.toInt())))
        val header = AttachmentFormat.VideoHeader("avc1.640028, mp4a.40.2", 2, 2, 5000, size, AttachmentFormat.PictureHeader("image/webp", 1, 1))
        store.savePreparedPart(id, store.generation, 0, sealer.sealHead(header, webp))
        store.finishPreparing(id, store.generation, 3)
        return key to id
    }

    // the stand-in itself, against the API's refusals in format.md, Uploading
    @Test
    fun theFakeServerRefusesWhatTheApiRefuses() {
        val id = "a".repeat(32)
        fun start(body: String, at: String = id) = server.send("POST", "/attachments/$at", "token", body, null).status
        fun put(n: String, size: Int, first: Byte = AttachmentFormat.LAYOUT_VIDEO) =
            server.send("PUT", "/attachments/$id/parts/$n", "token", null, ByteArray(size).also { if (size > 0) it[0] = first }).status
        val max = FakeServer.PART_MAX
        assertEquals(400, start("{\"parts\":1,\"bytes\":100}", at = "A".repeat(32)))
        assertEquals(400, start("{\"parts\":0,\"bytes\":100}"))
        assertEquals(400, start("{\"parts\":1,\"bytes\":30}"))
        assertEquals(400, start("{\"parts\":\"1\",\"bytes\":100}"))
        assertEquals(400, start("{\"parts\":1,\"bytes\":100.5}"))
        assertEquals(400, start("{\"parts\":1,\"bytes\":${max + 1}}"))
        assertEquals(400, start("{\"parts\":2147483648,\"bytes\":100}"))
        // every data part but the last is full
        assertEquals(400, start("{\"parts\":3,\"bytes\":${31 + max + 16}}"))
        assertEquals(201, start("{\"parts\":3,\"bytes\":${31 + max + 17}}"))
        assertEquals(413, put("1", (max + 1).toInt()))
        assertEquals(400, put("01", 17))
        assertEquals(400, put("0", 30))
        assertEquals(400, put("2", 16))
        assertEquals(400, put("0", 31, first = AttachmentFormat.LAYOUT_IMAGE))
        assertEquals(201, put("0", 31))
        assertEquals(201, put("1", max.toInt()))
        // the parts would pass B
        assertEquals(400, put("2", 18))
        assertEquals(201, put("2", 17))
        assertEquals(404, put("3", 17))
        assertEquals(400, server.send("GET", "/attachments/$id/parts/-1", "token", null, null).status)
    }

    @Test
    fun uploadsAnImageStartPartComplete() {
        val (_, id) = attachImage()
        remote.setSession(session)
        assertEquals(listOf("POST /attachments/$id", "PUT /attachments/$id/parts/0", "POST /attachments/$id/complete"), server.log)
        assertTrue(server.attachments[id]!!.stored)
        assertArrayEquals(store.getPart(id, 0), server.attachments[id]!!.received[0])
        val entry = records.get(id)!!
        assertNull(entry.upload)
        assertEquals(clock.now, entry.triedAt)
        assertEquals(AttachmentRemote.Idle.DONE, idles.last())
    }

    @Test
    fun picksTheSmallestWaitingAttachmentAgainAfterEveryPart() {
        val (_, video) = attachVideo()
        var image: String? = null
        server.override = { method, path ->
            // an image attached while the video's first part is going up
            if (method == "PUT" && path == "/attachments/$video/parts/0" && image == null) {
                image = attachImage().second
            }
            null
        }
        remote.setSession(session)
        val imageId = image!!
        assertEquals(
            listOf(
                "POST /attachments/$video", "PUT /attachments/$video/parts/0",
                "POST /attachments/$imageId", "PUT /attachments/$imageId/parts/0", "POST /attachments/$imageId/complete",
                "PUT /attachments/$video/parts/1", "PUT /attachments/$video/parts/2", "POST /attachments/$video/complete",
            ),
            server.log,
        )
        assertTrue(server.attachments[video]!!.stored)
        assertNull(records.get(video)!!.upload)
    }

    @Test
    fun resumesWithThePartsTheServerHas() {
        val (_, video) = attachVideo()
        server.attachments[video] = FakeServer.Stored(3, records.get(video)!!.size).apply {
            received[0] = store.getPart(video, 0)!!
            received[1] = store.getPart(video, 1)!!
        }
        remote.setSession(session)
        assertEquals(listOf("POST /attachments/$video", "PUT /attachments/$video/parts/2", "POST /attachments/$video/complete"), server.log)
    }

    @Test
    fun alreadyStoredNeedsNoParts() {
        val (_, id) = attachImage()
        server.attachments[id] = FakeServer.Stored(1, records.get(id)!!.size, stored = true)
        remote.setSession(session)
        assertEquals(listOf("POST /attachments/$id"), server.log)
        assertNull(records.get(id)!!.upload)
    }

    @Test
    fun fullAccountMarksFullOrTooLargeAndHoldsAnHour() {
        val (_, small) = attachImage()
        server.limit = 10
        remote.setSession(session)
        assertEquals(AttachmentStore.TOO_LARGE, records.get(small)!!.upload)
        assertEquals(clock.now + AttachmentRemote.HOUR, records.get(small)!!.holdUntil)

        server.limit = records.get(small)!!.size + 50
        server.attachments["x".repeat(32)] = FakeServer.Stored(1, 100, stored = true)
        val (_, other) = attachImage()
        remote.kick()
        assertEquals(AttachmentStore.FULL, records.get(other)!!.upload)

        // held: not tried again within the hour
        server.log.clear()
        remote.kick()
        assertTrue(server.log.isEmpty())
        // after it, tried again, and space has been freed
        server.attachments.remove("x".repeat(32))
        server.limit = Long.MAX_VALUE
        clock.now += AttachmentRemote.HOUR
        remote.kick()
        assertNull(records.get(small)!!.upload)
        assertNull(records.get(other)!!.upload)
    }

    // The line's note says the account's limit, which only the 507 answer gives: it is told
    // before the status that shows the note.
    @Test
    fun tellsTheAccountsLimitBeforeTheStatusThatShowsIt() {
        val heard = ArrayList<String>()
        remote.onLimit = { heard.add("limit $it") }
        remote.addUploadListener { heard.add(records.get(it)!!.upload.toString()) }
        attachImage()
        server.limit = 10
        remote.setSession(session)
        assertEquals(listOf("limit 10", AttachmentStore.TOO_LARGE), heard)
    }

    // a note open meanwhile shows "Not uploaded: storage full" and takes it away again
    @Test
    fun tellsUploadListenersOfEveryStatusChange() {
        val heard = ArrayList<Pair<String, String?>>()
        remote.addUploadListener { heard.add(it to records.get(it)!!.upload) }
        val (_, id) = attachImage()
        server.limit = 10
        remote.setSession(session)
        assertEquals(listOf<Pair<String, String?>>(id to AttachmentStore.TOO_LARGE), heard)
        heard.clear()
        server.limit = Long.MAX_VALUE
        clock.now += AttachmentRemote.HOUR
        remote.kick()
        assertEquals(listOf(id to AttachmentStore.QUEUED, id to null), heard)

        heard.clear()
        val (_, broken) = attachImage()
        val file = File(root, "$broken/0")
        file.writeBytes(file.readBytes().also { it[0] = AttachmentFormat.LAYOUT_VIDEO })
        remote.kick()
        assertEquals(listOf<Pair<String, String?>>(broken to AttachmentStore.FAILED), heard)
    }

    @Test
    fun attachmentsSwitchedOffWaitsQueued() {
        val (_, id) = attachImage()
        server.enabled = false
        remote.setSession(session)
        assertEquals(AttachmentStore.QUEUED, records.get(id)!!.upload)
        assertEquals(AttachmentRemote.Idle.WAITING, idles.last())
        assertTrue(scheduler.delays.isEmpty())
    }

    @Test
    fun anAccountWithoutEncryptionOrAttachmentsSendsNothing() {
        attachImage()
        remote.setSession(AttachmentRemote.Session("token", encrypted = false, enabled = true))
        remote.setSession(AttachmentRemote.Session("token", encrypted = true, enabled = false))
        assertTrue(server.log.isEmpty())
    }

    @Test
    fun unauthorizedSignsInAgain() {
        attachImage()
        var signIns = 0
        remote.onUnauthorized = { signIns++ }
        server.override = { _, _ -> AttachmentRemote.Http.Response(401, ByteArray(0), null) }
        remote.setSession(session)
        assertEquals(1, signIns)
        assertEquals(AttachmentRemote.Idle.SIGN_IN, idles.last())
    }

    @Test
    fun notFoundOrConflictStartsAgain() {
        val (_, video) = attachVideo()
        var dropped = false
        server.override = { method, path ->
            // the server dropped the unfinished upload after part 0
            if (method == "PUT" && path.endsWith("/parts/1") && !dropped) {
                dropped = true
                server.attachments.remove(video)
                AttachmentRemote.Http.Response(404, ByteArray(0), null)
            } else null
        }
        remote.setSession(session)
        assertEquals(
            listOf(
                "POST /attachments/$video", "PUT /attachments/$video/parts/0", "PUT /attachments/$video/parts/1",
                "POST /attachments/$video", "PUT /attachments/$video/parts/0", "PUT /attachments/$video/parts/1",
                "PUT /attachments/$video/parts/2", "POST /attachments/$video/complete",
            ),
            server.log,
        )
        assertTrue(server.attachments[video]!!.stored)
    }

    // such as a proxy without the route. Retried after a wait, never at once without end.
    @Test
    fun notFoundToAStartBacksOff() {
        val (_, id) = attachImage()
        server.override = { _, _ ->
            check(server.log.size < 10) { "a tight loop" }
            AttachmentRemote.Http.Response(404, ByteArray(0), null)
        }
        remote.setSession(session)
        assertEquals(listOf("POST /attachments/$id"), server.log)
        assertEquals(AttachmentRemote.Idle.RETRY, idles.last())
        assertEquals(listOf(AttachmentRemote.BACKOFF_START), scheduler.delays)
        assertEquals(AttachmentStore.QUEUED, records.get(id)!!.upload)
    }

    @Test
    fun notFoundToEveryPartStartsAgainOnceThenBacksOff() {
        val (_, id) = attachImage()
        server.override = { method, _ ->
            check(server.log.size < 10) { "a tight loop" }
            if (method == "PUT") AttachmentRemote.Http.Response(404, ByteArray(0), null) else null
        }
        remote.setSession(session)
        assertEquals(listOf("POST /attachments/$id", "PUT /attachments/$id/parts/0", "POST /attachments/$id", "PUT /attachments/$id/parts/0"), server.log)
        assertEquals(1, scheduler.delays.size)
    }

    @Test
    fun conflictWithoutPartsWaitsForTheNextSync() {
        val (_, id) = attachImage()
        server.attachments[id] = FakeServer.Stored(5, 999)
        remote.setSession(session)
        assertEquals(listOf("POST /attachments/$id"), server.log)
        assertEquals(AttachmentStore.QUEUED, records.get(id)!!.upload)
        server.attachments.remove(id)
        remote.kick()
        assertTrue(server.attachments[id]!!.stored)
    }

    @Test
    fun completeFindingPartsMissingSendsThem() {
        val (_, video) = attachVideo()
        var lost = false
        server.override = { method, path ->
            if (method == "POST" && path.endsWith("/complete") && !lost) {
                lost = true
                server.attachments[video]!!.received.remove(1)
            }
            null
        }
        remote.setSession(session)
        assertEquals(
            listOf(
                "POST /attachments/$video", "PUT /attachments/$video/parts/0", "PUT /attachments/$video/parts/1", "PUT /attachments/$video/parts/2",
                "POST /attachments/$video/complete", "PUT /attachments/$video/parts/1", "POST /attachments/$video/complete",
            ),
            server.log,
        )
        assertTrue(server.attachments[video]!!.stored)
    }

    @Test
    fun aRefusalItsOwnCheckPassesIsRetriedHourly() {
        val (_, id) = attachImage()
        server.override = { method, _ -> if (method == "PUT") AttachmentRemote.Http.Response(413, ByteArray(0), null) else null }
        remote.setSession(session)
        val entry = records.get(id)!!
        assertEquals(AttachmentStore.QUEUED, entry.upload)
        assertEquals(clock.now + AttachmentRemote.HOUR, entry.holdUntil)
    }

    @Test
    fun aRefusalItsOwnCheckFailsIsMarkedFailed() {
        val (_, id) = attachImage()
        // part 0 changed on disk so its layout byte is wrong: the server refuses it, rightly
        val file = File(root, "$id/0")
        val bytes = file.readBytes().also { it[0] = AttachmentFormat.LAYOUT_VIDEO }
        file.writeBytes(bytes)
        remote.setSession(session)
        assertEquals(AttachmentStore.FAILED, records.get(id)!!.upload)
        server.log.clear()
        clock.now += 10 * AttachmentRemote.HOUR
        remote.kick()
        assertTrue("failed is never retried", server.log.isEmpty())
    }

    @Test
    fun networkErrorsBackOffFromAMinuteDoublingToAnHour() {
        attachImage()
        server.offline = true
        remote.setSession(session)
        assertEquals(AttachmentRemote.Idle.RETRY, idles.last())
        // a kick (a sync) ends the backoff early and tries again, and each failure doubles the wait
        repeat(8) { remote.kick() }
        assertEquals(listOf(60000L, 120000L, 240000L, 480000L, 960000L, 1920000L, 3600000L, 3600000L, 3600000L), scheduler.delays)
        server.offline = false
        remote.kick()
        assertEquals(AttachmentRemote.Idle.DONE, idles.last())
    }

    @Test
    fun serverErrorsAndTimeoutsBackOffToo() {
        attachImage()
        for ((index, status) in listOf(408, 500, 502, 503).withIndex()) {
            server.override = { _, _ -> AttachmentRemote.Http.Response(status, ByteArray(0), null) }
            if (index == 0) remote.setSession(session) else remote.kick()
            assertEquals(AttachmentRemote.Idle.RETRY, idles.last())
        }
        assertEquals(4, scheduler.delays.size)
    }

    @Test
    fun ignoresAnAnswerThatArrivesAfterSigningOut() {
        val (_, id) = attachImage()
        server.override = { _, _ ->
            remote.setSession(null)
            AttachmentRemote.Http.Response(507, "{\"limit\":1,\"used\":0}".toByteArray(), "application/json")
        }
        remote.setSession(session)
        assertEquals(AttachmentStore.QUEUED, records.get(id)!!.upload)
        assertEquals(0L, records.get(id)!!.holdUntil)
    }

    @Test
    fun aQueuedEntryMissingPartsIsDroppedUnlessBeingMade() {
        // being made: its prepare lock is held, so it stays, and nothing is sent
        val (_, making) = attachImage()
        File(root, "$making/0").delete()
        store.beginPrepare(making)
        remote.setSession(session)
        assertEquals(AttachmentStore.QUEUED, records.get(making)!!.upload)
        assertTrue(server.log.isEmpty())

        store.endPrepare(making)
        remote.kick()
        assertNull(records.get(making))
        assertTrue(server.log.isEmpty())
    }

    // design.md, Videos: a video larger than half the cache streams but is never kept
    @Test
    fun aVideoLargerThanHalfTheCacheStreamsWithoutKeepingItsDataParts() {
        val key = AttachmentFormat.newKey()
        val id = AttachmentFormat.attachmentId(key)
        val size = AttachmentStore.CACHE_LIMIT / 2 + 1
        val parts = AttachmentFormat.videoPartCount(size).toInt()
        val sealer = AttachmentFormat.VideoSealer(key)
        val webp = java.util.Base64.getDecoder().decode("UklGRkAAAABXRUJQVlA4IDQAAADwAQCdASoBAAEAAQAcJaACdLoB+AAETAAA/vW4f/6aR40jxpHxcP/ugT90CfugT/3NoAAA")
        val header = AttachmentFormat.VideoHeader("avc1.640028", 2, 2, 5000, size, AttachmentFormat.PictureHeader("image/webp", 1, 1))
        // only the head and the first data part, all a read of part 1 needs
        server.attachments[id] = FakeServer.Stored(parts, 0, stored = true).apply {
            received[0] = sealer.sealHead(header, webp)
            received[1] = sealer.sealData(1, false, ByteArray(AttachmentFormat.DATA_PART_SIZE))
        }
        remote.setSession(session)
        val head = remote.loadHead(key, id)
        assertEquals(AttachmentFormat.DATA_PART_SIZE, remote.loadDataPart(key, id, head, 1).size)
        assertFalse(File(root, "$id/1").exists())
        assertEquals(listOf(0), store.presentParts(id))
    }

    @Test
    fun aVideoLargerThanHalfTheCacheIsNotKeptOnceUploaded() {
        val (_, id) = attachVideo()
        records.put(records.get(id)!!.copy(size = AttachmentStore.CACHE_LIMIT / 2 + 1))
        server.override = { method, path ->
            if (method == "POST" && path == "/attachments/$id") AttachmentRemote.Http.Response(200, "{\"stored\":true}".toByteArray(), "application/json") else null
        }
        remote.setSession(session)
        assertNull(records.get(id))
    }

    @Test
    fun uploadRunEndsWhenSigningInFails() {
        attachImage()
        val finished = ArrayList<Boolean>()
        var failSignIn: ((Boolean) -> Unit)? = null
        UploadRun(remote) { finished.add(it) }.start { failSignIn = it }
        assertTrue("waits for the sign in", finished.isEmpty())
        // the password changed elsewhere: signed out, so no idle event would ever come
        failSignIn!!(false)
        assertEquals(listOf(false), finished)
        // a later sign in runs the queue, and the ended run is not finished twice
        remote.setSession(session)
        assertEquals(listOf(false), finished)
    }

    @Test
    fun uploadRunAsksToRetryWhenTheServerCannotBeReached() {
        val finished = ArrayList<Boolean>()
        UploadRun(remote) { finished.add(it) }.start { failed -> failed(true) }
        assertEquals(listOf(true), finished)
    }

    @Test
    fun uploadRunEndsAtTheQueuesIdle() {
        remote.setSession(session)
        attachImage()
        server.offline = true
        val finished = ArrayList<Boolean>()
        UploadRun(remote) { finished.add(it) }.start { fail("signed in already") }
        // offline: the queue waits on a retry, so the job asks to be run again
        assertEquals(listOf(true), finished)
        server.offline = false
        remote.kick()
        assertEquals(listOf(true), finished)
    }

    // design.md, Uploading: a video that finishes preparing with Writer in the background is
    // uploaded by the job scheduled at attach, which waits while it is being made
    @Test
    fun uploadRunKeepsGoingWhileAnAttachmentIsBeingMade() {
        remote.setSession(session)
        val key = AttachmentFormat.newKey()
        val id = AttachmentFormat.attachmentId(key)
        val generation = store.generation
        store.beginPrepare(id)
        store.startPreparing(id, generation)
        val finished = ArrayList<Boolean>()
        UploadRun(remote) { finished.add(it) }.start { fail("signed in already") }
        assertEquals(AttachmentRemote.Idle.PREPARING, idles.last())
        assertTrue("still running while it is being made", finished.isEmpty())
        // made, then its end runs the queue, as Attachments.prepareEnded does
        val webp = java.util.Base64.getDecoder().decode("UklGRkAAAABXRUJQVlA4IDQAAADwAQCdASoBAAEAAQAcJaACdLoB+AAETAAA/vW4f/6aR40jxpHxcP/ugT90CfugT/3NoAAA")
        store.savePreparedPart(id, generation, 0, AttachmentFormat.sealImage(key, AttachmentFormat.PictureHeader("image/webp", 1, 1), webp))
        store.finishPreparing(id, generation, 1)
        store.endPrepare(id)
        remote.kick()
        assertTrue(server.attachments[id]!!.stored)
        assertEquals(listOf(false), finished)
    }

    @Test
    fun uploadRunEndsWhenWhatWasBeingMadeFails() {
        remote.setSession(session)
        val id = AttachmentFormat.attachmentId(AttachmentFormat.newKey())
        store.beginPrepare(id)
        store.startPreparing(id, store.generation)
        val finished = ArrayList<Boolean>()
        UploadRun(remote) { finished.add(it) }.start { fail("signed in already") }
        assertTrue(finished.isEmpty())
        store.markUnfinished(id)
        store.endPrepare(id)
        remote.kick()
        assertEquals(listOf(false), finished)
    }

    // the session swapped while a request was in flight, such as attachments switched on again or
    // a new token: the job goes on with the new session's run of the queue
    @Test
    fun uploadRunGoesOnWithASessionThatReplacedTheOneARequestUsed() {
        val tasks = ArrayDeque<Runnable>()
        val queue = AttachmentRemote(store, server, { tasks.add(it) }, scheduler, clock)
        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
        queue.setSession(session)
        runAll()
        val (_, id) = attachImage()
        var swapped = false
        server.override = { method, _ ->
            if (method == "PUT" && !swapped) {
                swapped = true
                queue.setSession(AttachmentRemote.Session("new token", encrypted = true, enabled = true))
            }
            null
        }
        val finished = ArrayList<Boolean>()
        var signIns = 0
        UploadRun(queue) { finished.add(it) }.start { signIns++ }
        // the run whose answer came back for the old session
        tasks.removeFirst().run()
        assertTrue("not ended by the swap", finished.isEmpty())
        assertEquals(1, signIns)
        // the new session's run
        runAll()
        assertTrue(server.attachments[id]!!.stored)
        assertEquals(listOf(false), finished)
    }

    @Test
    fun uploadRunWaitsOnTheSignInAfterARefusedToken() {
        remote.setSession(session)
        var refuse = true
        server.override = { _, _ ->
            if (refuse) {
                refuse = false
                AttachmentRemote.Http.Response(401, ByteArray(0), null)
            } else null
        }
        val (_, id) = attachImage()
        val finished = ArrayList<Boolean>()
        var failSignIn: ((Boolean) -> Unit)? = null
        UploadRun(remote) { finished.add(it) }.start { failSignIn = it }
        assertTrue("waits for the sign in", finished.isEmpty())
        assertTrue(failSignIn != null)
        // the sign in sets a new session, which runs the queue
        remote.setSession(AttachmentRemote.Session("new token", encrypted = true, enabled = true))
        assertTrue(server.attachments[id]!!.stored)
        assertEquals(listOf(false), finished)

        // and when that sign in can't reach the server, the job asks to run again later
        refuse = true
        attachImage()
        val again = ArrayList<Boolean>()
        UploadRun(remote) { again.add(it) }.start { failed -> failed(true) }
        assertEquals(listOf(true), again)
    }

    // design.md, Logging out: nothing is written after the clear, downloads included
    @Test
    fun aDownloadThatLandsAfterSigningOutIsNotKept() {
        val (key, id) = attachVideo()
        remote.setSession(session)
        store.clearAll()
        server.override = { method, path ->
            if (method == "GET" && path.endsWith("/parts/0")) store.clearAll()
            null
        }
        remote.loadHead(key, id)
        assertNull(records.get(id))
        assertFalse(File(root, id).exists())

        server.override = null
        val head = remote.loadHead(key, id)
        server.override = { method, path ->
            if (method == "GET" && path.endsWith("/parts/1")) store.clearAll()
            null
        }
        remote.loadDataPart(key, id, head, 1)
        assertNull(records.get(id))
        assertFalse(File(root, "$id/1").exists())
    }

    @Test
    fun readsAnAttachmentFromTheServerAndCachesIt() {
        val (key, id) = attachVideo()
        remote.setSession(session)
        // a new device: nothing cached
        store.clearAll()
        val head = remote.loadHead(key, id)
        assertTrue(head.head is AttachmentFormat.VideoHead)
        assertNull(head.entry!!.upload)
        assertEquals(3, head.entry!!.parts)
        assertEquals(AttachmentFormat.DATA_PART_SIZE, remote.loadDataPart(key, id, head, 1).size)
        assertEquals(100, remote.loadDataPart(key, id, head, 2).size)
        assertTrue(store.isComplete(records.get(id)!!))
        // K comes from part 0, so nothing asks the server with HEAD
        assertTrue(server.log.none { it.startsWith("HEAD") })
        // offline, the cache still plays it
        server.offline = true
        assertEquals(100, remote.loadDataPart(key, id, remote.loadHead(key, id), 2).size)
    }

    // a full disk refuses the cache's writes, and what was downloaded or cached shows all the same
    @Test
    fun showsAnAttachmentItCannotKeep() {
        val (key, id) = attachVideo()
        remote.setSession(session)
        store.clearAll()
        records.full = true
        val head = remote.loadHead(key, id)
        assertEquals(100, remote.loadDataPart(key, id, head, 2).size)
        assertNull(records.get(id))

        records.full = false
        remote.loadHead(key, id)
        records.full = true
        server.offline = true
        assertTrue("from the cache", remote.loadHead(key, id).head is AttachmentFormat.VideoHead)
    }

    // what showed "Log in to load" before the session arrived loads again when it does
    @Test
    fun tellsSessionListenersOfEveryNewSessionAndSignOut() {
        val (key, id) = attachVideo()
        remote.setSession(session)
        store.clearAll()
        remote.setSession(null)
        val heard = ArrayList<AttachmentRemote.Session?>()
        remote.addSessionListener { heard.add(remote.session) }
        try {
            remote.loadHead(key, id)
            fail("expected a problem")
        } catch (e: AttachmentRemote.Problem) {
            assertEquals(AttachmentRemote.Kind.SIGNED_OUT, e.kind)
        }
        remote.setSession(session)
        assertEquals(listOf<AttachmentRemote.Session?>(session), heard)
        assertTrue(remote.loadHead(key, id).head is AttachmentFormat.VideoHead)
        remote.setSession(null)
        assertEquals(listOf(session, null), heard)
    }

    @Test
    fun saysWhyAnAttachmentCannotBeShown() {
        val key = AttachmentFormat.newKey()
        val id = AttachmentFormat.attachmentId(key)
        fun kind(): AttachmentRemote.Kind = try {
            remote.loadHead(key, id)
            fail("expected a problem")
            throw IllegalStateException()
        } catch (e: AttachmentRemote.Problem) {
            e.kind
        }
        assertEquals(AttachmentRemote.Kind.SIGNED_OUT, kind())
        remote.setSession(session)
        assertEquals(AttachmentRemote.Kind.MISSING, kind())
        server.offline = true
        assertEquals(AttachmentRemote.Kind.OFFLINE, kind())
        server.offline = false
        // only a 404 says the server lacks it, and nothing but its bytes says it is broken
        server.attachments[id] = FakeServer.Stored(1, 1, stored = true)
        for (status in listOf(400, 403, 408, 429, 500, 502)) {
            server.override = { method, _ -> if (method == "GET") AttachmentRemote.Http.Response(status, ByteArray(0), null) else null }
            assertEquals("GET answered $status", AttachmentRemote.Kind.OFFLINE, kind())
        }
        server.override = null
        // stored under this id, but not decryptable with this key
        val (_, other) = attachImage()
        server.attachments[id] = FakeServer.Stored(1, 1, stored = true).apply { received[0] = store.getPart(other, 0)!! }
        assertEquals(AttachmentRemote.Kind.BROKEN, kind())
        // made here, and the app closed before it was finished
        records.put(AttachmentStore.Entry(id, null, 0, 0, 0, 0, AttachmentStore.UNFINISHED))
        assertEquals(AttachmentRemote.Kind.UNFINISHED, kind())
        // a video that did not convert here
        records.put(AttachmentStore.Entry(id, null, 0, 0, 0, 0, AttachmentStore.UNCONVERTIBLE))
        assertEquals(AttachmentRemote.Kind.UNCONVERTIBLE, kind())
    }

    private fun kindOf(key: String, id: String): AttachmentRemote.Kind = try {
        remote.loadHead(key, id)
        fail("expected a problem")
        throw IllegalStateException()
    } catch (e: AttachmentRemote.Problem) {
        e.kind
    }

    // Signed in with no session yet, such as starting offline: only a sign out says "Log in to
    // load". The sign in on its way (SyncManager) says why there is none.
    @Test
    fun saysWhyThereIsNoSessionWhileSignedIn() {
        val (key, id) = attachVideo()
        remote.setSession(session)
        store.clearAll()
        val heard = ArrayList<AttachmentRemote.NoSession>()
        remote.addSessionListener { heard.add(remote.noSession) }
        // the app started signed in, and its sign in is on its way
        remote.setSession(null, AttachmentRemote.NoSession.SIGNING_IN)
        assertEquals(AttachmentRemote.Kind.SIGNING_IN, kindOf(key, id))
        // that sign in could not reach the server
        remote.setSession(null, AttachmentRemote.NoSession.OFFLINE)
        assertEquals(AttachmentRemote.Kind.OFFLINE, kindOf(key, id))
        remote.setSession(null)
        assertEquals(AttachmentRemote.Kind.SIGNED_OUT, kindOf(key, id))
        // each change is told, so what shows loads again
        assertEquals(listOf(AttachmentRemote.NoSession.SIGNING_IN, AttachmentRemote.NoSession.OFFLINE, AttachmentRemote.NoSession.SIGNED_OUT), heard)
        remote.setSession(session)
        assertTrue(remote.loadHead(key, id).head is AttachmentFormat.VideoHead)
    }

    // A 401 starts a sign in, so the read waits on it rather than saying "Connect to load" while online.
    @Test
    fun aRefusedTokenWhileReadingWaitsOnTheSignIn() {
        val (key, id) = attachVideo()
        remote.setSession(session)
        store.clearAll()
        var signIns = 0
        remote.onUnauthorized = { signIns++ }
        server.override = { _, _ -> AttachmentRemote.Http.Response(401, ByteArray(0), null) }
        assertEquals(AttachmentRemote.Kind.SIGNING_IN, kindOf(key, id))
        assertEquals(1, signIns)
        // a session dropped for that sign in while a read is in flight
        server.override = { _, _ ->
            remote.setSession(null, AttachmentRemote.NoSession.SIGNING_IN)
            null
        }
        remote.setSession(session)
        assertEquals(AttachmentRemote.Kind.SIGNING_IN, kindOf(key, id))
    }

    // With the session dropped for a sign in, the queue waits on the sign in, so the upload job
    // signs in rather than ending as if signed out.
    @Test
    fun theQueueWaitsOnASignInWithoutASession() {
        attachImage()
        remote.setSession(null, AttachmentRemote.NoSession.SIGNING_IN)
        remote.kick()
        assertEquals(AttachmentRemote.Idle.SIGN_IN, idles.last())
        remote.setSession(null, AttachmentRemote.NoSession.OFFLINE)
        remote.kick()
        assertEquals(AttachmentRemote.Idle.SIGN_IN, idles.last())
        remote.setSession(null)
        remote.kick()
        assertEquals(AttachmentRemote.Idle.WAITING, idles.last())

        // dropped while a request is in flight
        server.override = { _, _ ->
            remote.setSession(null, AttachmentRemote.NoSession.SIGNING_IN)
            null
        }
        remote.setSession(session)
        assertEquals(AttachmentRemote.Idle.SIGN_IN, idles.last())
    }
}
