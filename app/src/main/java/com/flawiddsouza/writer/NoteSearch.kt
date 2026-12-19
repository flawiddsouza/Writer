package com.flawiddsouza.writer

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.flawiddsouza.writer.attachments.AttachmentFormat

// The note list's search. A search never matches the key inside a reference line: each whole-line
// reference counts as [attachment] (AttachmentFormat.withoutKeys, design.md in the quick-note
// repository, Note lists and snippets). It matches as AttachmentFormat.searchMatches does: the
// query as it is, ignoring case for ASCII letters only, which is what SQLite's LIKE does.
//
// A note without "att:" in it reads the same with its keys swapped out, so SQLite decides it with
// LIKE. Only a note holding "att:" is read here, one row at a time, and only when the query could
// match it: when LIKE matches it, or when the query could reach into the text a swap puts in. The
// result is a plain cursor over the matching rows, so no note's body is held in memory for it, and
// the list reads only the rows it shows.
object NoteSearch {
    // `category` is the list's category, its local id, or -1 for Main, or null for every note.
    // `columns` are the columns of the cursor returned.
    @JvmStatic
    @JvmOverloads
    fun search(db: SQLiteDatabase, category: Long?, query: String, columns: String = "*"): Cursor {
        val inCategory = when (category) {
            null -> "1"
            -1L -> "category_id IS NULL"
            else -> "category_id = (SELECT sync_id FROM categories WHERE _id = ?)"
        }
        val categoryArgs = if (category == null || category == -1L) emptyArray() else arrayOf(category.toString())
        val like = "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        val likeMatches = "(title LIKE ? ESCAPE '\\' OR body LIKE ? ESCAPE '\\')"
        val keyed = "(title LIKE '%att:%' OR body LIKE '%att:%')"

        val matches = StringBuilder()
        val reach = reachesSwappedText(query)
        db.rawQuery(
            "SELECT _id, title, body FROM entries WHERE $inCategory AND $keyed" + (if (reach) "" else " AND $likeMatches"),
            categoryArgs + (if (reach) emptyArray() else arrayOf(like, like)),
        ).use { rows ->
            while (rows.moveToNext()) {
                if (AttachmentFormat.searchMatches(rows.getString(1), query) || AttachmentFormat.searchMatches(rows.getString(2), query)) {
                    if (matches.isNotEmpty()) matches.append(',')
                    matches.append(rows.getLong(0))
                }
            }
        }
        return db.rawQuery(
            "SELECT $columns FROM entries WHERE $inCategory AND ((NOT $keyed AND $likeMatches) OR _id IN ($matches)) ORDER BY updated_at DESC",
            categoryArgs + arrayOf(like, like),
        )
    }

    // Whether the query could match across text withoutKeys puts in, which the stored text does not
    // hold: inside "[attachment]", or overlapping its start or end, or the "…" that stands for a key
    // inside a sentence. Overlapping the start means holding "[", the end "]".
    internal fun reachesSwappedText(query: String): Boolean {
        val lower = buildString(query.length) { query.forEach { append(if (it in 'A'..'Z') it + 32 else it) } }
        return '[' in lower || ']' in lower || '…' in lower || AttachmentFormat.PLACEHOLDER.contains(lower)
    }
}
