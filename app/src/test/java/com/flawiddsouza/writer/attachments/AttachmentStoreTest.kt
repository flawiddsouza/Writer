package com.flawiddsouza.writer.attachments

import com.flawiddsouza.writer.attachments.AttachmentStore.Companion.CACHE_LIMIT
import com.flawiddsouza.writer.attachments.AttachmentStore.Entry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File

// The device records and cache rules of design.md in the quick-note repository (Device records,
// Cache), with attachments.db in memory and real part files.
class AttachmentStoreTest {
    private lateinit var root: File
    private lateinit var records: InMemoryRecords
    private lateinit var store: AttachmentStore
    private val clock = FakeClock()
    private val MB = 1048576L

    @Before
    fun setUp() {
        root = scratchDir()
        records = InMemoryRecords()
        store = AttachmentStore(records, root, clock)
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun part0(length: Int = 100) = ByteArray(length).also { it[0] = AttachmentFormat.LAYOUT_IMAGE }

    // a complete one-part entry whose row says `size`, so the cache rules can be tried with
    // sizes no test wants to write
    private fun cached(id: String, size: Long, viewedAt: Long, upload: String? = null) {
        File(root, id).mkdirs()
        File(root, "$id/0").writeBytes(part0())
        records.put(Entry(id, 1, size, viewedAt, null, 0, upload))
    }

    // The Sync screen's counts: one refused as too large or for space is not waiting to upload
    @Test
    fun countsRefusedAttachmentsApartFromWaitingOnes() {
        cached("queued", MB, viewedAt = 1, upload = AttachmentStore.QUEUED)
        cached("tooLarge", MB, viewedAt = 1, upload = AttachmentStore.TOO_LARGE)
        cached("full", MB, viewedAt = 1, upload = AttachmentStore.FULL)
        cached("failed", MB, viewedAt = 1, upload = AttachmentStore.FAILED)
        cached("uploaded", MB, viewedAt = 1)
        assertEquals(1 to 3, store.uploadCounts())
    }

    @Test
    fun evictsTheLeastRecentlyViewedDownloadsOverTheLimit() {
        cached("a", 200 * MB, viewedAt = 1)
        cached("b", 200 * MB, viewedAt = 3)
        cached("c", 200 * MB, viewedAt = 2)
        store.evict()
        assertEquals(setOf("b", "c"), records.rows.keys)
        assertFalse(File(root, "a").exists())
    }

    @Test
    fun evictsIncompleteEntriesFirstAndNeverTheOneBeingSaved() {
        cached("old", 200 * MB, viewedAt = 1)
        // a video missing its data parts, viewed most recently
        File(root, "partial").mkdirs()
        File(root, "partial/0").writeBytes(part0())
        records.put(Entry("partial", 3, 200 * MB, 9, null, 0, null))
        cached("saving", 200 * MB, viewedAt = 0)
        store.evict(keepId = "saving")
        assertEquals(setOf("old", "saving"), records.rows.keys)
    }

    @Test
    fun neverCountsOrEvictsTheDevicesOnlyCopies() {
        for (state in listOf(AttachmentStore.QUEUED, AttachmentStore.FULL, AttachmentStore.TOO_LARGE, AttachmentStore.FAILED)) {
            cached(state, 600 * MB, viewedAt = 0, upload = state)
        }
        cached("download", 100 * MB, viewedAt = 5)
        store.evict()
        assertEquals(5, records.rows.size)
        cached("download2", 450 * MB, viewedAt = 6)
        store.evict()
        assertEquals(setOf(AttachmentStore.QUEUED, AttachmentStore.FULL, AttachmentStore.TOO_LARGE, AttachmentStore.FAILED, "download2"), records.rows.keys)
    }

    @Test
    fun savingADownloadedPartEvictsAndNeverReplacesAnOwnCopy() {
        cached("a", 400 * MB, viewedAt = 1)
        records.put(records.get("a")!!.copy(size = CACHE_LIMIT))
        val bytes = part0(200)
        store.saveDownloadedPart("b", 1, 0, bytes, store.generation)
        assertNull(records.get("a"))
        assertEquals(200L, records.get("b")!!.size)
        assertArrayEquals(bytes, store.getPart("b", 0))

        cached("mine", 100, viewedAt = 1, upload = AttachmentStore.QUEUED)
        store.saveDownloadedPart("mine", 1, 0, part0(300), store.generation)
        assertEquals(100, File(root, "mine/0").length())
    }

    @Test
    fun makesAnAttachmentRowFirstThenPartsThenQueued() {
        val generation = store.generation
        store.beginPrepare("v")
        store.startPreparing("v", generation)
        assertEquals(AttachmentStore.PREPARING, records.get("v")!!.upload)
        assertEquals(1, store.unsyncedCount())
        store.savePreparedPart("v", generation, 1, ByteArray(40))
        store.savePreparedPart("v", generation, 0, ByteArray(60).also { it[0] = AttachmentFormat.LAYOUT_VIDEO })
        assertEquals(100L, records.get("v")!!.size)
        try {
            store.finishPreparing("v", generation, 3)
            fail("a part is missing")
        } catch (e: java.io.IOException) {
        }
        store.finishPreparing("v", generation, 2)
        assertEquals(Entry("v", 2, 100, clock.now, null, 0, AttachmentStore.QUEUED), records.get("v"))
        assertEquals(listOf(store.getEntry("v")), store.waitingEntries())
        // no temporary file is left behind
        assertEquals(setOf("0", "1"), File(root, "v").list()!!.toSet())
    }

    @Test
    fun workStartedBeforeSigningOutCannotWriteAfterIt() {
        val generation = store.generation
        store.beginPrepare("x")
        store.startPreparing("x", generation)
        store.clearAll()
        try {
            store.savePreparedPart("x", generation, 0, part0())
            fail("the account changed")
        } catch (e: AttachmentStore.AccountChanged) {
        }
        assertFalse(File(root, "x").exists())
        try {
            store.startPreparing("y", generation)
            fail("the account changed")
        } catch (e: AttachmentStore.AccountChanged) {
        }
        assertTrue(records.rows.isEmpty())
    }

    // Signing out retires the generation before it waits for work to stop, so work stops at its
    // next write instead of running on until the clear
    @Test
    fun retiringStopsWorkBeforeTheClear() {
        val generation = store.generation
        store.beginPrepare("x")
        store.startPreparing("x", generation)
        store.retire()
        try {
            store.savePreparedPart("x", generation, 0, part0())
            fail("the account changed")
        } catch (e: AttachmentStore.AccountChanged) {
        }
        assertFalse(File(root, "x").exists())
        store.saveDownloadedPart("d", 1, 0, part0(), generation)
        assertNull(records.get("d"))
    }

    @Test
    fun tidiesAtStart() {
        // made by a process that is gone: unfinished, its parts deleted, the entry kept
        File(root, "gone").mkdirs()
        File(root, "gone/0").writeBytes(part0())
        records.put(Entry("gone", null, 100, 1, null, 0, AttachmentStore.PREPARING))
        // being made now: left alone
        records.put(Entry("now", null, 0, 1, null, 0, AttachmentStore.PREPARING))
        store.beginPrepare("now")
        // unfinished for more than a week: deleted
        records.put(Entry("week", null, 0, 1, clock.now - 8 * 86400000L, 0, AttachmentStore.UNFINISHED))
        records.put(Entry("day", null, 0, 1, clock.now - 86400000L, 0, AttachmentStore.UNFINISHED))
        // a video that does not convert here: kept, so its line keeps saying so
        records.put(Entry("unconvertible", null, 0, 1, clock.now - 30 * 86400000L, 0, AttachmentStore.UNCONVERTIBLE))
        // queued with its file missing or of the wrong length: dropped
        records.put(Entry("lost", 1, 100, 1, null, 0, AttachmentStore.QUEUED))
        File(root, "empty").mkdirs()
        File(root, "empty/0").writeBytes(ByteArray(0))
        records.put(Entry("empty", 1, 0, 1, null, 0, AttachmentStore.QUEUED))
        cached("fine", 100, viewedAt = 1, upload = AttachmentStore.QUEUED)

        store.tidy()
        assertEquals(AttachmentStore.UNFINISHED, records.get("gone")!!.upload)
        assertEquals(clock.now, records.get("gone")!!.triedAt)
        assertFalse(File(root, "gone").exists())
        assertEquals(AttachmentStore.PREPARING, records.get("now")!!.upload)
        assertNull(records.get("week"))
        assertNotNull(records.get("day"))
        assertEquals(AttachmentStore.UNCONVERTIBLE, records.get("unconvertible")!!.upload)
        assertNull(records.get("lost"))
        assertNull(records.get("empty"))
        assertNotNull(records.get("fine"))
    }

    @Test
    fun treatsAPartFileOfTheWrongLengthAsMissing() {
        File(root, "v").mkdirs()
        File(root, "v/0").writeBytes(ByteArray(50))
        File(root, "v/1").writeBytes(ByteArray(1000)) // a data part before the last must be full
        File(root, "v/2").writeBytes(ByteArray(17))
        records.put(Entry("v", 3, 1067, 1, null, 0, AttachmentStore.QUEUED))
        assertNull(store.getPart("v", 1))
        assertNotNull(store.getPart("v", 2))
        assertFalse(store.isComplete(records.get("v")!!))
        assertEquals(listOf(0, 2), store.presentParts("v"))
    }

    @Test
    fun marksUnfinishedOnlyWhilePreparing() {
        cached("q", 100, viewedAt = 1, upload = AttachmentStore.QUEUED)
        store.markUnfinished("q")
        assertEquals(AttachmentStore.QUEUED, records.get("q")!!.upload)
    }

    // A full disk refuses the row write that marks a failed attachment unfinished: its parts are
    // gone, its prepare lock is released and nothing is thrown, so the maker's cleanup goes on and
    // nothing waits on it. The next start's tidy marks it unfinished.
    @Test
    fun endingAnAttachmentReleasesItsLockWhenTheRowWriteFails() {
        store.beginPrepare("p")
        store.startPreparing("p", store.generation)
        store.savePreparedPart("p", store.generation, 0, part0())
        records.full = true
        store.endPreparing("p", done = false)
        assertFalse(store.preparingHeld("p"))
        assertFalse(File(root, "p").exists())
        assertEquals(AttachmentStore.PREPARING, records.get("p")!!.upload)
        records.full = false
        store.tidy()
        assertEquals(AttachmentStore.UNFINISHED, records.get("p")!!.upload)

        // and when it works, as an unconvertible video
        store.beginPrepare("v")
        store.startPreparing("v", store.generation)
        store.endPreparing("v", done = false, upload = AttachmentStore.UNCONVERTIBLE)
        assertFalse(store.preparingHeld("v"))
        assertEquals(AttachmentStore.UNCONVERTIBLE, records.get("v")!!.upload)
    }

    // A part write that fails, here because a folder sits where the part goes, leaves no temporary
    // file, which nothing would ever read, count or delete.
    @Test
    fun aPartWriteThatFailsLeavesNoTemporaryFile() {
        File(root, "d/0/x").mkdirs()
        try {
            store.saveDownloadedPart("d", 1, 0, part0(), store.generation)
            fail("the write failed")
        } catch (e: java.io.IOException) {
        }
        assertEquals(listOf("0"), File(root, "d").list()!!.toList())
    }

    @Test
    fun dropsADownloadedPartOnlyOfADownloadedCopy() {
        cached("down", 100, viewedAt = 1)
        store.dropDownloadedPart("down", 0)
        assertEquals(0L, records.get("down")!!.size)
        assertFalse(File(root, "down/0").exists())
        cached("mine", 100, viewedAt = 1, upload = AttachmentStore.FULL)
        store.dropDownloadedPart("mine", 0)
        assertTrue(File(root, "mine/0").exists())
    }

    @Test
    fun countsWhatHasNotReachedTheServer() {
        cached("a", 1, 1, AttachmentStore.QUEUED)
        cached("b", 1, 1, AttachmentStore.FAILED)
        cached("c", 1, 1, AttachmentStore.UNFINISHED)
        cached("d", 1, 1, null)
        assertEquals(2, store.unsyncedCount())
    }

    @Test
    fun ordersWaitingEntriesSmallestFirst() {
        cached("big", 50 * MB, 1, AttachmentStore.QUEUED)
        cached("small", 1 * MB, 1, AttachmentStore.FULL)
        cached("mid", 5 * MB, 1, AttachmentStore.TOO_LARGE)
        cached("failed", 1, 1, AttachmentStore.FAILED)
        assertEquals(listOf("small", "mid", "big"), store.waitingEntries().map { it.id })
    }

    // the upload job is scheduled only for what it could send now, so an entry held for an hour
    // after "storage full" never makes its notification flash on every return to Writer
    @Test
    fun dueEntriesLeaveOutWhatIsHeld() {
        cached("queued", 1 * MB, 1, AttachmentStore.QUEUED)
        cached("held", 1 * MB, 1, AttachmentStore.FULL)
        records.put(records.get("held")!!.copy(holdUntil = clock.now + 1000))
        assertEquals(listOf("queued"), store.dueEntries().map { it.id })
        clock.now += 1000
        assertEquals(setOf("queued", "held"), store.dueEntries().map { it.id }.toSet())
    }
}
