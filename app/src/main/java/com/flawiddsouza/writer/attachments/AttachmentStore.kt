package com.flawiddsouza.writer.attachments

import java.io.File
import java.io.IOException
import java.util.Collections

// The attachments this device holds: one entry per attachment (a row of attachments.db) and its
// encrypted parts as files files/attachments/<id>/<n>, exactly as uploaded. design.md in the
// quick-note repository, Device records and Cache, gives the rules. Quick Note's
// Web-UI/src/attachments/local.js is the reference.
//
// upload: null         on the server, or downloaded from it. Only these count toward the cache limit.
//         "preparing"  being made here, while its id is in the prepare set
//         "unfinished" its maker stopped before it was done, such as the app closing or storage
//                      running out. No parts. Goes after a week.
//         "unconvertible" a video that does not convert on this device. No parts. Kept, so its line
//                      keeps saying so.
//         "queued"     complete, waiting to upload
//         "full"       refused for lack of space, retried hourly
//         "tooLarge"   larger than the account's whole limit, retried hourly
//         "failed"     refused as invalid and its own parts fail the check too, never retried
//
// The row is written before any part file, and every change runs under one lock, so a part never
// outlives its entry. Nothing here touches Android, so the JVM tests run it with an in-memory
// table.
class AttachmentStore(private val records: Records, private val root: File, private val clock: () -> Long = System::currentTimeMillis) {

    data class Entry(
        val id: String, val parts: Int?, val size: Long, val viewedAt: Long, val triedAt: Long?, val holdUntil: Long, val upload: String?,
    )

    // the table of entries, which on Android is attachments.db
    interface Records {
        fun get(id: String): Entry?
        fun put(entry: Entry)
        fun delete(id: String)
        fun all(): List<Entry>
        fun clear()
    }

    class AccountChanged : Exception("The device changed account while an attachment was being made")

    companion object {
        const val CACHE_LIMIT = 524288000L // 500 MiB, the owner's choice, see design.md Decisions
        private const val UNFINISHED_DAYS = 7
        const val PREPARING = "preparing"
        const val UNFINISHED = "unfinished"
        const val UNCONVERTIBLE = "unconvertible"
        const val QUEUED = "queued"
        const val FULL = "full"
        const val TOO_LARGE = "tooLarge"
        const val FAILED = "failed"
        private val WAITING = setOf(QUEUED, FULL, TOO_LARGE)
        private val UNSYNCED = setOf(PREPARING, QUEUED, FULL, TOO_LARGE, FAILED)
        private val REFUSED = setOf(FULL, TOO_LARGE, FAILED)
    }

    private val lock = Any()

    // Grows with every clear (logging out), so work started before it cannot write afterwards.
    @Volatile var generation = 0L
        private set

    // the ids being made in this process: Writer's prepare lock, see design.md Device records
    private val preparing: MutableSet<String> = Collections.synchronizedSet(HashSet())

    fun beginPrepare(id: String) {
        preparing.add(id)
    }

    fun endPrepare(id: String) {
        preparing.remove(id)
    }

    fun preparingHeld(id: String) = id in preparing
    fun preparingCount() = preparing.size

    private fun dir(id: String) = File(root, id)
    private fun partFile(id: String, n: Int) = File(dir(id), n.toString())

    // ---------- making an attachment here

    fun startPreparing(id: String, generation: Long) = synchronized(lock) {
        if (generation != this.generation) {
            throw AccountChanged()
        }
        records.put(Entry(id, null, 0, clock(), null, 0, PREPARING))
    }

    private fun checkPreparing(id: String, generation: Long): Entry {
        if (generation != this.generation) {
            throw AccountChanged()
        }
        val entry = records.get(id)
        if (entry?.upload != PREPARING) {
            throw AccountChanged()
        }
        return entry
    }

    fun savePreparedPart(id: String, generation: Long, n: Int, bytes: ByteArray) = synchronized(lock) {
        val entry = checkPreparing(id, generation)
        val previous = partFile(id, n).let { if (it.exists()) it.length() else 0L }
        writePart(id, n, bytes)
        records.put(entry.copy(size = entry.size - previous + bytes.size))
    }

    // a retry of a failed encode, such as HEVC then H.264, starts from no parts
    fun dropPreparedParts(id: String, generation: Long) = synchronized(lock) {
        val entry = checkPreparing(id, generation)
        dir(id).deleteRecursively()
        records.put(entry.copy(size = 0))
    }

    fun finishPreparing(id: String, generation: Long, parts: Int) = synchronized(lock) {
        val entry = checkPreparing(id, generation)
        val count = presentParts(id, parts).size
        if (count != parts) {
            throw IOException("Prepared $count of $parts parts")
        }
        records.put(entry.copy(parts = parts, upload = QUEUED))
    }

    fun markUnfinished(id: String, upload: String = UNFINISHED) = synchronized(lock) {
        val entry = records.get(id)
        if (entry?.upload != PREPARING) {
            return@synchronized
        }
        dir(id).deleteRecursively()
        records.put(entry.copy(parts = null, size = 0, upload = upload, triedAt = clock()))
    }

    // The end of making an attachment. One that was not `done` loses its parts and becomes
    // `upload`. The prepare lock is released whatever happens, so nothing waits on an attachment
    // no one is making. A row write that fails, such as on a full disk, leaves it "preparing" for
    // the next start's tidy. Never throws, so a maker's cleanup always runs to its end.
    fun endPreparing(id: String, done: Boolean, upload: String = UNFINISHED) {
        try {
            if (!done) {
                markUnfinished(id, upload)
            }
        } catch (e: Exception) {
            // left for the tidy
        } finally {
            endPrepare(id)
        }
    }

    // ---------- reading

    fun getEntry(id: String): Entry? = synchronized(lock) { records.get(id) }

    fun allEntries(): List<Entry> = synchronized(lock) { records.all() }

    // The part's bytes, or null when it is missing or its file has the wrong length.
    fun getPart(id: String, n: Int): ByteArray? = synchronized(lock) {
        val file = partFile(id, n)
        if (!file.isFile) {
            return@synchronized null
        }
        if (fits(n, records.get(id)?.parts, file.length())) file.readBytes() else null
    }

    // whether a part file's length can be right for part n, with `parts` K when known
    private fun fits(n: Int, parts: Int?, length: Long): Boolean =
        if (parts != null) n < parts && AttachmentFormat.partLengthFits(n, parts, length) else length in 1..AttachmentFormat.PART_MAX

    // the part numbers this device holds with a fitting length, with `parts` K when known
    fun presentParts(id: String, parts: Int? = records.get(id)?.parts): List<Int> {
        val files = dir(id).listFiles() ?: return emptyList()
        return files.mapNotNull { file ->
            val n = file.name.toIntOrNull()?.takeIf { it >= 0 && file.name == it.toString() } ?: return@mapNotNull null
            n.takeIf { fits(it, parts, file.length()) }
        }.sorted()
    }

    fun isComplete(entry: Entry): Boolean = entry.parts != null && presentParts(entry.id, entry.parts).size == entry.parts

    fun setUpload(id: String, upload: String?, triedAt: Long? = null, holdUntil: Long? = null) = synchronized(lock) {
        val entry = records.get(id) ?: return@synchronized
        records.put(entry.copy(upload = upload, triedAt = triedAt ?: entry.triedAt, holdUntil = holdUntil ?: entry.holdUntil))
    }

    fun touch(id: String) = synchronized(lock) {
        records.get(id)?.let { records.put(it.copy(viewedAt = clock())) }
    }

    // Entries waiting to go out, smallest first, so a long video never holds up images.
    fun waitingEntries(): List<Entry> = synchronized(lock) {
        records.all().filter { it.upload in WAITING }.sortedBy { it.size }
    }

    // The waiting entries an upload could send now: not held, as for an hour after "storage full".
    fun dueEntries(): List<Entry> = synchronized(lock) {
        val now = clock()
        waitingEntries().filter { now >= it.holdUntil }
    }

    // The waiting entries and whether anything is being made, read together under the lock. An
    // attachment's lock is held from before its "preparing" row until after its "queued" write,
    // which takes this lock, so one finishing meanwhile shows as waiting or as being made, never
    // as neither.
    fun waitingAndPreparing(): Pair<List<Entry>, Boolean> = synchronized(lock) {
        waitingEntries() to preparing.isNotEmpty()
    }

    // ---------- downloads

    // A part that arrived from the server and decrypted. Makes the entry when it is the first.
    // `generation` is the store's when the download started: one that lands after signing out
    // is not kept.
    fun saveDownloadedPart(id: String, parts: Int, n: Int, bytes: ByteArray, generation: Long) {
        require(bytes.size <= AttachmentFormat.PART_MAX) { "Part too large" }
        synchronized(lock) {
            if (generation != this.generation) {
                return
            }
            val entry = records.get(id) ?: Entry(id, parts, 0, clock(), null, 0, null)
            if (entry.upload != null) {
                return // this device's own copy, waiting to go out, is never replaced
            }
            // the entry first, so a part never outlives it
            records.put(entry)
            val previous = partFile(id, n).let { if (it.exists()) it.length() else 0L }
            writePart(id, n, bytes)
            records.put(entry.copy(parts = parts, size = entry.size - previous + bytes.size))
        }
        evict(id)
    }

    // A downloaded copy whose part failed to decrypt goes, so it downloads again.
    fun dropDownloadedPart(id: String, n: Int) = synchronized(lock) {
        val entry = records.get(id)
        val file = partFile(id, n)
        if (entry == null || entry.upload != null || !file.exists()) {
            return@synchronized
        }
        val length = file.length()
        file.delete()
        records.put(entry.copy(size = maxOf(0, entry.size - length)))
    }

    fun deleteEntry(id: String) = synchronized(lock) {
        dir(id).deleteRecursively()
        records.delete(id)
    }

    // Keeps the downloaded copies under the cache limit: entries still missing parts go first,
    // then the least recently viewed. `keepId` is the entry being saved. Entries in any other
    // state are the device's only copy and are never counted or deleted.
    fun evict(keepId: String? = null) = synchronized(lock) {
        val entries = records.all().filter { it.upload == null }
        var total = entries.sumOf { it.size }
        if (total <= CACHE_LIMIT) {
            return@synchronized
        }
        val incomplete = entries.associate { it.id to !isComplete(it) }
        val order = entries
            .filter { it.id != keepId && !preparingHeld(it.id) }
            .sortedWith(compareByDescending<Entry> { incomplete.getValue(it.id) }.thenBy { it.viewedAt })
        for (entry in order) {
            if (total <= CACHE_LIMIT) {
                break
            }
            deleteEntry(entry.id)
            total -= entry.size
        }
    }

    // At start: preparing entries whose maker is gone become unfinished, unfinished ones go after a
    // week, an entry waiting to go out but missing parts goes.
    fun tidy() = synchronized(lock) {
        for (entry in records.all()) {
            if (preparingHeld(entry.id)) {
                continue
            }
            when {
                entry.upload == PREPARING -> markUnfinished(entry.id)
                entry.upload == UNFINISHED -> if (clock() - (entry.triedAt ?: 0) > UNFINISHED_DAYS * 86400000L) deleteEntry(entry.id)
                entry.upload != null && entry.upload != UNCONVERTIBLE -> if (!isComplete(entry)) deleteEntry(entry.id)
            }
        }
    }

    // How many attachments made here have not reached the server, for the sign-out warning.
    fun unsyncedCount(): Int = synchronized(lock) { records.all().count { it.upload in UNSYNCED } }

    // For the Sync screen: attachments still to upload, those being made included, and those the
    // server refused, for space, as too large or as invalid.
    fun uploadCounts(): Pair<Int, Int> = synchronized(lock) {
        val all = records.all()
        all.count { it.upload == PREPARING || it.upload == QUEUED } to all.count { it.upload in REFUSED }
    }

    // Signing out, before its work is cancelled and waited for: work started before cannot write
    // any more, and a video job that joins the queue late sees it is stale (VideoJobs.cancelled).
    fun retire() = synchronized(lock) {
        generation++
    }

    // Signing out of an encrypted account: every entry and part goes, and work started before
    // cannot write any more.
    fun clearAll() = synchronized(lock) {
        generation++
        records.clear()
        root.listFiles()?.forEach { it.deleteRecursively() }
    }

    // Written to a temporary file and renamed, so a part file is whole or missing. The temporary
    // file goes whatever happens, such as a full disk partway, since nothing reads or counts it.
    private fun writePart(id: String, n: Int, bytes: ByteArray) {
        val folder = dir(id)
        if (!folder.isDirectory && !folder.mkdirs()) {
            throw IOException("Could not make $folder")
        }
        val temp = File(folder, "$n.tmp")
        val target = partFile(id, n)
        try {
            temp.writeBytes(bytes)
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) {
                    throw IOException("Could not save part $n of $id")
                }
            }
        } finally {
            temp.delete()
        }
    }
}
