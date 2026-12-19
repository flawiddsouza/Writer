package com.flawiddsouza.writer.sync

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.SecureRandom
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Date

// Every write to notes and categories, made here or arriving from Quick Note, with the same row
// rules as Quick Note's Web-UI/src/sync.js. A change made here marks the row dirty and keeps the
// row as the server had it (its base, in sync_bases) until the change is pushed. A row the server
// knows that is deleted here leaves a tombstone in sync_deleted until the deletion is pushed; one
// it never saw just goes. `rev` counts local writes, so a push can tell whether the row changed
// again while the request was out.
class NoteStore private constructor(private val helper: SQLiteOpenHelper) {

    class CategoryRow(
        val localId: Long, val id: String, val name: String, val created: String, val modified: String,
        val version: Int, val dirty: Boolean, val rev: Int,
    )

    class NoteRow(
        val localId: Long, val id: String, val categoryId: String?, val title: String, val content: String,
        val created: String, val modified: String, val version: Int, val dirty: Boolean, val rev: Int,
    )

    // A category or note as it travels to and from the server, plain (decrypted). `rev` is the
    // local rev a pushed row was read at.
    class WireCategory(
        val id: String, val name: String, val created: String, val modified: String,
        val version: Int, val deleted: Boolean, val rev: Int = 0,
    )

    class WireNote(
        val id: String, val categoryId: String?, val title: String, val content: String,
        val created: String, val modified: String, val version: Int, val deleted: Boolean, val rev: Int = 0,
    )

    class Accepted(val id: String, val version: Int)

    private val db: SQLiteDatabase get() = helper.writableDatabase

    private inline fun <T> transaction(block: SQLiteDatabase.() -> T): T {
        val db = db
        db.beginTransaction()
        try {
            val result = db.block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private fun changed() {
        localChangeListener?.invoke()
    }

    // --- reading rows ---

    private fun Cursor.category() = CategoryRow(
        getLong(getColumnIndexOrThrow("_id")), getString(getColumnIndexOrThrow("sync_id")),
        getString(getColumnIndexOrThrow("name")), getString(getColumnIndexOrThrow("created_at")),
        getString(getColumnIndexOrThrow("updated_at")), getInt(getColumnIndexOrThrow("version")),
        getInt(getColumnIndexOrThrow("dirty")) == 1, getInt(getColumnIndexOrThrow("rev")),
    )

    private fun Cursor.note() = NoteRow(
        getLong(getColumnIndexOrThrow("_id")), getString(getColumnIndexOrThrow("sync_id")),
        getString(getColumnIndexOrThrow("category_id")), getString(getColumnIndexOrThrow("title")),
        getString(getColumnIndexOrThrow("body")), getString(getColumnIndexOrThrow("created_at")),
        getString(getColumnIndexOrThrow("updated_at")), getInt(getColumnIndexOrThrow("version")),
        getInt(getColumnIndexOrThrow("dirty")) == 1, getInt(getColumnIndexOrThrow("rev")),
    )

    private fun <T> SQLiteDatabase.rows(sql: String, args: Array<String>, read: Cursor.() -> T): List<T> =
        rawQuery(sql, args).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.read()) } }

    private fun SQLiteDatabase.categoryBy(column: String, value: String) =
        rows("SELECT * FROM categories WHERE $column = ?", arrayOf(value)) { category() }.firstOrNull()

    private fun SQLiteDatabase.noteBy(column: String, value: String) =
        rows("SELECT * FROM entries WHERE $column = ?", arrayOf(value)) { note() }.firstOrNull()

    private fun SQLiteDatabase.tombstoneRev(kind: String, id: String): Int? =
        rawQuery("SELECT rev FROM sync_deleted WHERE kind = ? AND sync_id = ?", arrayOf(kind, id)).use { if (it.moveToFirst()) it.getInt(0) else null }

    private class Base(val title: String?, val content: String?, val categoryId: String?, val name: String?)

    private fun SQLiteDatabase.base(kind: String, id: String): Base? =
        rawQuery("SELECT title, content, category_id, name FROM sync_bases WHERE kind = ? AND sync_id = ?", arrayOf(kind, id)).use {
            if (it.moveToFirst()) Base(it.getString(0), it.getString(1), it.getString(2), it.getString(3)) else null
        }

    private fun SQLiteDatabase.putBase(kind: String, id: String, title: String? = null, content: String? = null, categoryId: String? = null, name: String? = null) {
        insertWithOnConflict("sync_bases", null, ContentValues().apply {
            put("kind", kind); put("sync_id", id); put("title", title); put("content", content); put("category_id", categoryId); put("name", name)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun SQLiteDatabase.deleteBase(kind: String, id: String) {
        delete("sync_bases", "kind = ? AND sync_id = ?", arrayOf(kind, id))
    }

    private fun SQLiteDatabase.putTombstone(kind: String, id: String, version: Int, rev: Int) {
        insertWithOnConflict("sync_deleted", null, ContentValues().apply {
            put("kind", kind); put("sync_id", id); put("version", version); put("rev", rev)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun SQLiteDatabase.deleteTombstone(kind: String, id: String) {
        delete("sync_deleted", "kind = ? AND sync_id = ?", arrayOf(kind, id))
    }

    // --- changes made on this device ---

    fun addNote(title: String, content: String, categoryId: String?) {
        transaction { insertNote(title, content, categoryId) }
        changed()
    }

    private fun SQLiteDatabase.insertNote(title: String, content: String, categoryId: String?) {
        val time = now()
        insertOrThrow("entries", null, ContentValues().apply {
            put("sync_id", newId()); put("title", title); put("body", content); put("category_id", categoryId)
            put("created_at", time); put("updated_at", time); put("version", 0); put("dirty", 1); put("rev", 1)
        })
    }

    private fun SQLiteDatabase.updateNote(current: NoteRow, title: String, content: String) {
        if (!current.dirty && current.version > 0) {
            putBase(KIND_NOTE, current.id, title = current.title, content = current.content, categoryId = current.categoryId)
        }
        update("entries", ContentValues().apply {
            put("title", title); put("body", content); put("updated_at", now()); put("dirty", 1); put("rev", current.rev + 1)
        }, "_id = ?", arrayOf(current.localId.toString()))
    }

    private fun SQLiteDatabase.removeNote(row: NoteRow) {
        deleteBase(KIND_NOTE, row.id)
        delete("entries", "_id = ?", arrayOf(row.localId.toString()))
        if (row.version > 0) {
            putTombstone(KIND_NOTE, row.id, row.version, row.rev + 1)
        }
    }

    // What the note editor holds when it closes. `opened*` is the note as the editor loaded it.
    // If the note changed meanwhile, from another device, the two edits are merged three ways
    // with the opened note as the base; when they changed the same lines, the note keeps the
    // other device's text and the editor's text is saved as a copy, so nothing typed is lost.
    fun saveEditedNote(localId: Long, openedTitle: String, openedContent: String, openedCategoryId: String?, title: String, content: String) {
        val unchanged = title == openedTitle && content == openedContent
        transaction {
            val current = noteBy("_id", localId.toString())
            when {
                unchanged -> {}
                // deleted on another device: an edit wins over a deletion
                current == null -> if (title.isNotEmpty() || content.isNotEmpty()) insertNote(title, content, openedCategoryId)
                current.title == openedTitle && current.content == openedContent ->
                    if (title.isEmpty() && content.isEmpty()) removeNote(current) else updateNote(current, title, content)
                // emptied here but changed elsewhere: the change wins over the deletion
                title.isEmpty() && content.isEmpty() -> {}
                else -> {
                    val mergedTitle = Merge.mergeText(openedTitle, title, current.title)
                    // Lines added at the end meanwhile, such as by the share target, go after what
                    // was typed. A line-by-line merge calls them a conflict when the typing changed
                    // the note's last line, which is where the editor puts the cursor.
                    val mergedContent = Merge.mergeText(openedContent, content, current.content).let { merged ->
                        val appended = if (merged.conflict) linesAppended(openedContent, current.content) else null
                        if (appended == null) merged else Merge.TextResult(withLines(content, appended), false)
                    }
                    if (mergedTitle.conflict || mergedContent.conflict) {
                        insertNote(conflictTitle(title), content, current.categoryId)
                    } else if (mergedTitle.text != current.title || mergedContent.text != current.content) {
                        updateNote(current, mergedTitle.text, mergedContent.text)
                    }
                }
            }
        }
        if (!unchanged) {
            changed()
        }
    }

    fun deleteNote(localId: Long) {
        transaction { noteBy("_id", localId.toString())?.let { removeNote(it) } }
        changed()
    }

    fun addCategory(name: String) {
        val time = now()
        transaction {
            insertOrThrow("categories", null, ContentValues().apply {
                put("sync_id", newId()); put("name", name); put("created_at", time); put("updated_at", time)
                put("version", 0); put("dirty", 1); put("rev", 1)
            })
        }
        changed()
    }

    fun renameCategory(localId: Long, name: String) {
        transaction {
            val current = categoryBy("_id", localId.toString()) ?: return@transaction
            if (current.name == name) {
                return@transaction
            }
            if (!current.dirty && current.version > 0) {
                putBase(KIND_CATEGORY, current.id, name = current.name)
            }
            update("categories", ContentValues().apply {
                put("name", name); put("updated_at", now()); put("dirty", 1); put("rev", current.rev + 1)
            }, "_id = ?", arrayOf(localId.toString()))
        }
        changed()
    }

    // removes the category and every note in it
    fun deleteCategory(localId: Long) {
        transaction {
            val category = categoryBy("_id", localId.toString()) ?: return@transaction
            rows("SELECT * FROM entries WHERE category_id = ?", arrayOf(category.id)) { note() }.forEach { removeNote(it) }
            deleteBase(KIND_CATEGORY, category.id)
            delete("categories", "_id = ?", arrayOf(localId.toString()))
            if (category.version > 0) {
                putTombstone(KIND_CATEGORY, category.id, category.version, category.rev + 1)
            }
        }
        changed()
    }

    // --- what sync reads and writes ---

    fun getState(key: String): String? =
        db.rawQuery("SELECT value FROM sync_state WHERE key = ?", arrayOf(key)).use { if (it.moveToFirst()) it.getString(0) else null }

    private fun SQLiteDatabase.setState(key: String, value: String?) {
        insertWithOnConflict("sync_state", null, ContentValues().apply { put("key", key); put("value", value) }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    var seq: Long
        get() = getState("seq")?.toLong() ?: 0
        set(value) = db.setState("seq", value.toString())

    // The account the rows belong to. Rows kept from another account, or from before any sign
    // in, become new rows to push to this account.
    fun attach(email: String) {
        if (getState("account") == email) {
            return
        }
        transaction {
            forgetServer()
            setState("account", email)
            setState("merge_categories_by_name", "1")
        }
    }

    // After a backup is restored the rows no longer match what the server has: every row is
    // pushed again as new, and the server's answer for rows it already has merges them. The
    // backup may come from another account; the rows belong to `email`'s now. Its categories the
    // account does not know by id join the account's ones of the same name, as at first sign in.
    fun afterRestore(email: String?) {
        transaction {
            forgetServer()
            setState("account", email)
            setState("merge_categories_by_name", "1")
        }
        changed()
    }

    // What has not reached the server, for the sign-out warning: notes and categories added,
    // changed or deleted here. Signing out loses these changes.
    fun unsyncedCount(): Int = count(
        "SELECT (SELECT count(*) FROM entries WHERE dirty = 1) + (SELECT count(*) FROM categories WHERE dirty = 1) + (SELECT count(*) FROM sync_deleted)"
    )

    private fun count(sql: String, vararg args: String): Int =
        db.rawQuery(sql, args).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    // Signing out of an encrypted account: every note, category and sync record goes.
    fun clearAll() {
        transaction {
            delete("entries", null, null)
            delete("categories", null, null)
            delete("sync_deleted", null, null)
            delete("sync_bases", null, null)
            delete("sync_state", null, null)
        }
    }

    // Adds a line at the end of a note, as the share target does. Returns false when the note is
    // gone, such as deleted by sync meanwhile.
    fun appendLine(localId: Long, line: String): Boolean {
        val found = transaction {
            val current = noteBy("_id", localId.toString()) ?: return@transaction false
            updateNote(current, current.title, withLines(current.content, line))
            true
        }
        if (found) {
            changed()
        }
        return found
    }

    private fun SQLiteDatabase.forgetServer() {
        delete("sync_deleted", null, null)
        delete("sync_bases", null, null)
        execSQL("UPDATE categories SET version = 0, dirty = 1, rev = rev + 1")
        execSQL("UPDATE entries SET version = 0, dirty = 1, rev = rev + 1")
        setState("seq", "0")
    }

    fun hasPendingChanges(): Boolean = db.rawQuery(
        "SELECT (SELECT count(*) FROM categories WHERE dirty = 1) + (SELECT count(*) FROM entries WHERE dirty = 1) + (SELECT count(*) FROM sync_deleted)", null,
    ).use { it.moveToFirst() && it.getLong(0) > 0 }

    fun pendingCategories(): List<WireCategory> = db.rows("SELECT * FROM categories WHERE dirty = 1", emptyArray()) {
        category().let { WireCategory(it.id, it.name, it.created, it.modified, it.version, false, it.rev) }
    } + db.rows("SELECT sync_id, version, rev FROM sync_deleted WHERE kind = ?", arrayOf(KIND_CATEGORY)) {
        WireCategory(getString(0), "", "", "", getInt(1), true, getInt(2))
    }

    fun pendingNotes(): List<WireNote> = db.rows("SELECT * FROM entries WHERE dirty = 1", emptyArray()) {
        note().let { WireNote(it.id, it.categoryId, it.title, it.content, it.created, it.modified, it.version, false, it.rev) }
    } + db.rows("SELECT sync_id, version, rev FROM sync_deleted WHERE kind = ?", arrayOf(KIND_NOTE)) {
        WireNote(getString(0), null, "", "", "", "", getInt(1), true, getInt(2))
    }

    fun liveCategories(): List<CategoryRow> = db.rows("SELECT * FROM categories", emptyArray()) { category() }
    fun liveNotes(): List<NoteRow> = db.rows("SELECT * FROM entries", emptyArray()) { note() }

    // The rows accepted by a push are clean now, unless they changed again while the request was
    // out; then they stay dirty, what was sent becomes their base, and this returns true so they
    // go out again. When nothing else reached the server since the last pull, the pull position
    // moves past this push, so the rows are not pulled back.
    fun acceptPushed(
        sentCategories: List<WireCategory>, sentNotes: List<WireNote>,
        acceptedCategories: List<Accepted>, acceptedNotes: List<Accepted>, before: Long, seqAfter: Long,
    ): Boolean {
        val categoriesById = sentCategories.associateBy { it.id }
        val notesById = sentNotes.associateBy { it.id }
        var stillDirty = false

        transaction {
            for (accepted in acceptedCategories) {
                val sent = categoriesById.getValue(accepted.id)
                val current = categoryBy("sync_id", accepted.id)
                val tombstoneRev = tombstoneRev(KIND_CATEGORY, accepted.id)
                when {
                    sent.deleted -> tombstoneRev?.let {
                        if (it == sent.rev) {
                            deleteTombstone(KIND_CATEGORY, accepted.id)
                        } else {
                            stillDirty = true
                            putTombstone(KIND_CATEGORY, accepted.id, accepted.version, it)
                        }
                    }
                    // Deleted here while the push was out. Even a row the server had never seen
                    // has it now, so the deletion has to follow.
                    current == null -> {
                        stillDirty = true
                        putTombstone(KIND_CATEGORY, accepted.id, accepted.version, tombstoneRev ?: 1)
                    }
                    current.rev != sent.rev -> {
                        stillDirty = true
                        update("categories", ContentValues().apply { put("version", accepted.version) }, "_id = ?", arrayOf(current.localId.toString()))
                        putBase(KIND_CATEGORY, accepted.id, name = sent.name)
                    }
                    else -> {
                        update("categories", ContentValues().apply { put("version", accepted.version); put("dirty", 0) }, "_id = ?", arrayOf(current.localId.toString()))
                        deleteBase(KIND_CATEGORY, accepted.id)
                    }
                }
            }

            for (accepted in acceptedNotes) {
                val sent = notesById.getValue(accepted.id)
                val current = noteBy("sync_id", accepted.id)
                val tombstoneRev = tombstoneRev(KIND_NOTE, accepted.id)
                when {
                    sent.deleted -> tombstoneRev?.let {
                        if (it == sent.rev) {
                            deleteTombstone(KIND_NOTE, accepted.id)
                        } else {
                            stillDirty = true
                            putTombstone(KIND_NOTE, accepted.id, accepted.version, it)
                        }
                    }
                    current == null -> {
                        stillDirty = true
                        putTombstone(KIND_NOTE, accepted.id, accepted.version, tombstoneRev ?: 1)
                    }
                    current.rev != sent.rev -> {
                        stillDirty = true
                        update("entries", ContentValues().apply { put("version", accepted.version) }, "_id = ?", arrayOf(current.localId.toString()))
                        putBase(KIND_NOTE, accepted.id, title = sent.title, content = sent.content, categoryId = sent.categoryId)
                    }
                    else -> {
                        update("entries", ContentValues().apply { put("version", accepted.version); put("dirty", 0) }, "_id = ?", arrayOf(current.localId.toString()))
                        deleteBase(KIND_NOTE, accepted.id)
                    }
                }
            }

            if ((getState("seq")?.toLong() ?: 0) == before) {
                setState("seq", seqAfter.toString())
            }
        }
        return stillDirty
    }

    // Writes rows that came from the server, and moves the pull position to `seqAfter` in the
    // same transaction when it is given. A row not changed here is taken as it is. A row changed
    // here too is merged: an edit wins over a deletion, a change on one side only wins, and a
    // change of the same lines on both sides keeps the server text and saves this device's text
    // as a copy.
    fun applyServerRows(categories: List<WireCategory>, notes: List<WireNote>, seqAfter: Long? = null) {
        val conflictCopies = mutableListOf<NoteRow>()

        transaction {
            for (server in categories) {
                val local = categoryBy("sync_id", server.id)
                val deletedHere = tombstoneRev(KIND_CATEGORY, server.id) != null
                val dirty = local?.dirty == true || deletedHere
                val base = if (dirty) base(KIND_CATEGORY, server.id) else null
                deleteBase(KIND_CATEGORY, server.id)

                fun takeServer() {
                    deleteTombstone(KIND_CATEGORY, server.id)
                    if (server.deleted) {
                        delete("categories", "sync_id = ?", arrayOf(server.id))
                        return
                    }
                    val values = ContentValues().apply {
                        put("name", server.name); put("created_at", server.created); put("updated_at", server.modified)
                        put("version", server.version); put("dirty", 0); put("rev", (local?.rev ?: 0) + 1)
                    }
                    if (local == null) {
                        insertOrThrow("categories", null, values.apply { put("sync_id", server.id) })
                    } else {
                        update("categories", values, "_id = ?", arrayOf(local.localId.toString()))
                    }
                }

                fun keepLocal(name: String) {
                    update("categories", ContentValues().apply {
                        put("name", name); put("version", server.version); put("rev", local!!.rev + 1)
                    }, "_id = ?", arrayOf(local!!.localId.toString()))
                    if (!server.deleted) {
                        putBase(KIND_CATEGORY, server.id, name = server.name)
                    }
                }

                when {
                    !dirty || deletedHere || local == null -> takeServer()
                    server.deleted -> keepLocal(local.name)
                    else -> {
                        val merged = Merge.mergeValue(base?.name ?: server.name, local.name, server.name)
                        if (merged == server.name) takeServer() else keepLocal(merged)
                    }
                }
            }

            for (server in notes) {
                val local = noteBy("sync_id", server.id)
                val deletedHere = tombstoneRev(KIND_NOTE, server.id) != null
                val dirty = local?.dirty == true || deletedHere
                val base = if (dirty) base(KIND_NOTE, server.id) else null
                deleteBase(KIND_NOTE, server.id)

                fun takeServer() {
                    deleteTombstone(KIND_NOTE, server.id)
                    if (server.deleted) {
                        delete("entries", "sync_id = ?", arrayOf(server.id))
                        return
                    }
                    val values = ContentValues().apply {
                        put("title", server.title); put("body", server.content); put("category_id", server.categoryId)
                        put("created_at", server.created); put("updated_at", server.modified)
                        put("version", server.version); put("dirty", 0); put("rev", (local?.rev ?: 0) + 1)
                    }
                    if (local == null) {
                        insertOrThrow("entries", null, values.apply { put("sync_id", server.id) })
                    } else {
                        update("entries", values, "_id = ?", arrayOf(local.localId.toString()))
                    }
                }

                fun keepLocal(title: String, content: String, categoryId: String?) {
                    update("entries", ContentValues().apply {
                        put("title", title); put("body", content); put("category_id", categoryId)
                        put("version", server.version); put("rev", local!!.rev + 1)
                    }, "_id = ?", arrayOf(local!!.localId.toString()))
                    if (!server.deleted) {
                        putBase(KIND_NOTE, server.id, title = server.title, content = server.content, categoryId = server.categoryId)
                    }
                }

                when {
                    !dirty || deletedHere || local == null -> takeServer()
                    server.deleted -> keepLocal(local.title, local.content, local.categoryId)
                    // A row made on both sides with the same id has no base. The same text is simply
                    // the same row; otherwise the later save wins, there is nothing to merge against.
                    base == null -> {
                        val same = local.title == server.title && local.content == server.content && local.categoryId == server.categoryId
                        if (same || local.modified <= server.modified) takeServer() else keepLocal(local.title, local.content, local.categoryId)
                    }
                    else -> {
                        val title = Merge.mergeText(base.title ?: "", local.title, server.title)
                        val content = Merge.mergeText(base.content ?: "", local.content, server.content)
                        val categoryId = Merge.mergeValue(base.categoryId, local.categoryId, server.categoryId)
                        if (title.conflict || content.conflict) {
                            takeServer()
                            conflictCopies.add(local)
                        } else if (title.text == server.title && content.text == server.content && categoryId == server.categoryId) {
                            takeServer()
                        } else {
                            keepLocal(title.text, content.text, categoryId)
                        }
                    }
                }
            }

            for (copy in conflictCopies) {
                insertNote(conflictTitle(copy.title), copy.content, copy.categoryId)
            }

            if (seqAfter != null) {
                setState("seq", seqAfter.toString())
            }
        }

        if (conflictCopies.isNotEmpty()) {
            changed()
        }
    }

    // Once, after the first full pull into an account (see attach): a category of this device that
    // the account does not have, but that has the name of one the account has, is folded into the
    // account's one, so the two sets of notes share it. Categories the server knows by id have a
    // version by now; the rest are still at 0. Returns whether any category was folded.
    fun mergeCategoriesByNameIfDue(): Boolean {
        if (getState("merge_categories_by_name") == null) {
            return false
        }
        var merged = false
        transaction {
            for (local in rows("SELECT * FROM categories WHERE version = 0", emptyArray()) { category() }) {
                val target = rows("SELECT * FROM categories WHERE version > 0 AND name = ? ORDER BY _id LIMIT 1", arrayOf(local.name)) { category() }.firstOrNull()
                    ?: continue
                // after attach every note of this device is new to the account, so none has a base to keep
                execSQL("UPDATE entries SET category_id = ?, dirty = 1, rev = rev + 1 WHERE category_id = ?", arrayOf(target.id, local.id))
                delete("categories", "_id = ?", arrayOf(local.localId.toString()))
                deleteBase(KIND_CATEGORY, local.id)
                merged = true
            }
            setState("merge_categories_by_name", null)
        }
        if (merged) {
            changed()
        }
        return merged
    }

    // The server took every live row encrypted with the next version, in one step (see Quick
    // Note's API/sync.js encrypt), so nothing needs pulling back.
    fun markEncrypted(seqAfter: Long) {
        transaction {
            execSQL("UPDATE categories SET version = version + 1")
            execSQL("UPDATE entries SET version = version + 1")
            setState("seq", seqAfter.toString())
        }
    }

    companion object {
        const val KIND_NOTE = "note"
        const val KIND_CATEGORY = "category"

        @Volatile private var instance: NoteStore? = null

        // set by SyncManager: told after every change made on this device
        @JvmStatic var localChangeListener: (() -> Unit)? = null

        @JvmStatic
        fun get(helper: SQLiteOpenHelper): NoteStore =
            instance ?: synchronized(this) { instance ?: NoteStore(helper).also { instance = it } }

        private const val ALPHABET = "useandom-26T198340PX75pxJACKVERYMINDBUSHWOLF_GQZbfghjklqvwyzrict"
        private val random = SecureRandom()

        // a nanoid, the id format Quick Note gives rows
        @JvmStatic
        fun newId(): String {
            val bytes = ByteArray(21).also { random.nextBytes(it) }
            return String(CharArray(21) { ALPHABET[bytes[it].toInt() and 63] })
        }

        private val isoFormat = DateTimeFormatter.ISO_INSTANT

        // UTC with milliseconds, as JavaScript's toISOString writes it
        @JvmStatic
        fun isoTime(date: Date): String = isoFormat.format(date.toInstant().truncatedTo(ChronoUnit.MILLIS)).let {
            // ISO_INSTANT leaves out zero milliseconds; toISOString always has them
            if (it.length == 20) it.dropLast(1) + ".000Z" else it
        }

        @JvmStatic
        fun now(): String = isoTime(Date())

        @JvmStatic
        fun parseIsoTime(text: String): Date = Date.from(Instant.parse(text))

        fun conflictTitle(title: String) = if (title.isEmpty()) "Conflict" else "Conflict: $title"

        private fun endsLine(text: String) = text.isEmpty() || text.endsWith("\n") || text.endsWith("\r")

        // `content` with `lines` after it, on a line of their own, as appendLine adds them
        internal fun withLines(content: String, lines: String) = content + (if (endsLine(content)) "" else "\n") + lines

        // The lines `current` has after the end of `opened`, as withLines adds them, or null when
        // it differs from `opened` in any other way.
        internal fun linesAppended(opened: String, current: String): String? {
            if (!current.startsWith(opened)) {
                return null
            }
            val rest = current.substring(opened.length)
            val lines = when {
                endsLine(opened) -> rest
                rest.startsWith("\n") -> rest.substring(1)
                else -> return null
            }
            return lines.ifEmpty { null }
        }
    }
}
