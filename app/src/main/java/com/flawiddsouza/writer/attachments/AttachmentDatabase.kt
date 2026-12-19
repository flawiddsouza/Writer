package com.flawiddsouza.writer.attachments

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

// attachments.db: the entries of AttachmentStore, in a database of its own so Writer's backup,
// which copies only its notes database, never carries one phone's upload marks to another.
// Cloud backup leaves it out (res/xml/data_extraction_rules.xml).
class AttachmentDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, NAME, null, 1), AttachmentStore.Records {

    companion object {
        const val NAME = "attachments.db"
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE attachments ( id TEXT PRIMARY KEY, parts INTEGER, size INTEGER NOT NULL DEFAULT 0, " +
                "viewed_at INTEGER NOT NULL DEFAULT 0, tried_at INTEGER, hold_until INTEGER NOT NULL DEFAULT 0, upload TEXT )"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    private fun Cursor.entry() = AttachmentStore.Entry(
        getString(0), if (isNull(1)) null else getInt(1), getLong(2), getLong(3),
        if (isNull(4)) null else getLong(4), getLong(5), if (isNull(6)) null else getString(6),
    )

    private val columns = "id, parts, size, viewed_at, tried_at, hold_until, upload"

    override fun get(id: String): AttachmentStore.Entry? =
        readableDatabase.rawQuery("SELECT $columns FROM attachments WHERE id = ?", arrayOf(id)).use { if (it.moveToFirst()) it.entry() else null }

    override fun put(entry: AttachmentStore.Entry) {
        writableDatabase.insertWithOnConflict("attachments", null, ContentValues().apply {
            put("id", entry.id)
            put("parts", entry.parts)
            put("size", entry.size)
            put("viewed_at", entry.viewedAt)
            put("tried_at", entry.triedAt)
            put("hold_until", entry.holdUntil)
            put("upload", entry.upload)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun delete(id: String) {
        writableDatabase.delete("attachments", "id = ?", arrayOf(id))
    }

    override fun all(): List<AttachmentStore.Entry> =
        readableDatabase.rawQuery("SELECT $columns FROM attachments", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.entry()) }
        }

    override fun clear() {
        writableDatabase.delete("attachments", null, null)
    }
}
