package com.flawiddsouza.writer.attachments

import java.io.File
import java.util.UUID

// attachments.db in memory, for the JVM tests
class InMemoryRecords : AttachmentStore.Records {
    val rows = LinkedHashMap<String, AttachmentStore.Entry>()
    // writes fail, as SQLite's do on a full disk
    var full = false
    override fun get(id: String) = rows[id]
    override fun put(entry: AttachmentStore.Entry) {
        check(!full) { "disk full" }
        rows[entry.id] = entry
    }
    override fun delete(id: String) {
        rows.remove(id)
    }
    override fun all() = rows.values.toList()
    override fun clear() = rows.clear()
}

// a folder of its own under the temp folder's quick-note/writer, removed by the test
fun scratchDir(): File = File(System.getProperty("java.io.tmpdir"), "quick-note/writer/test-" + UUID.randomUUID()).apply { mkdirs() }

class FakeClock(var now: Long = 1_000_000_000L) : () -> Long {
    override fun invoke() = now
}
