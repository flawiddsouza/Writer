package com.flawiddsouza.writer

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flawiddsouza.writer.attachments.AttachmentFormat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Random

// The note list's search (NoteSearch) on a library shaped like a real one: 5,000 notes of varied
// prose from 0.3 to 20 KB, about 23 MB, one in ten holding attachment lines, in a database of the
// test's own. It finds what matching every note's text with its keys swapped out finds, and holds
// no note's body for the list: the heap the result keeps stays small, whatever the query.
// Timings and memory are logged under the tag WriterSearchCheck.
@RunWith(AndroidJUnit4::class)
class NoteSearchTest {
    private val tag = "WriterSearchCheck"
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var file: File
    private lateinit var db: SQLiteDatabase

    private val words = (
        "the of and to a in that is was he for it with as his on be at by i this had not are but from or have an they which one you " +
        "were her all she there would their we him been has when who will more no if out so said what up its about into than them can " +
        "only other new some could time these two may then do first any my now such like our over man me even most made after also did " +
        "many before must through back years where much your way well down should because each just those people how too little state " +
        "good very make world still own see men work long get here between both life being under never day same another know while last " +
        "might us great old year off come since against go came right used take three meeting groceries project deadline invoice recipe " +
        "garden doctor appointment flight hotel budget weekend review draft notes ideas birthday present library password backup server " +
        "release version feedback install android phone laptop kitchen window paint shelf train ticket museum concert dinner lunch coffee"
        ).split(" ")

    // varied prose: sentences of 4 to 18 words, paragraphs of 2 to 6 sentences, some lists
    private fun prose(random: Random, bytes: Int): String = buildString {
        while (length < bytes) {
            if (random.nextInt(6) == 0) {
                repeat(2 + random.nextInt(5)) { append("- ").append(words[random.nextInt(words.size)]).append(' ').append(words[random.nextInt(words.size)]).append('\n') }
            } else {
                repeat(2 + random.nextInt(5)) {
                    val sentence = List(4 + random.nextInt(15)) { words[random.nextInt(words.size)] }.joinToString(" ")
                    append(sentence.replaceFirstChar { it.uppercase() }).append(if (random.nextInt(8) == 0) "? " else ". ")
                }
                append('\n')
            }
            append('\n')
        }
    }

    @Before
    fun seed() {
        file = File(context.cacheDir, "search-check.db").apply { delete() }
        db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.execSQL("CREATE TABLE categories ( _id INTEGER PRIMARY KEY, name TEXT NOT NULL, sync_id TEXT NOT NULL UNIQUE )")
        db.execSQL("CREATE TABLE entries ( _id INTEGER PRIMARY KEY, title TEXT NOT NULL, body TEXT NOT NULL, created_at TEXT NOT NULL, " +
            "updated_at TEXT NOT NULL, category_id TEXT, sync_id TEXT NOT NULL UNIQUE, version INTEGER NOT NULL DEFAULT 0, " +
            "dirty INTEGER NOT NULL DEFAULT 1, rev INTEGER NOT NULL DEFAULT 1 )")
        val random = Random(7)
        db.beginTransaction()
        try {
            for (n in 0 until NOTES) {
                // log-uniform from 0.3 to 20 KB, most notes short, a few long
                val size = (300 * Math.pow(20_000 / 300.0, random.nextDouble())).toInt()
                var body = prose(random, size)
                if (n % 10 == 0) {
                    // one to three attachment lines among the paragraphs
                    val paragraphs = body.split("\n\n").toMutableList()
                    repeat(1 + random.nextInt(3)) {
                        paragraphs.add(random.nextInt(paragraphs.size + 1), AttachmentFormat.referenceLine("photo $it", AttachmentFormat.newKey()))
                    }
                    body = paragraphs.joinToString("\n\n")
                }
                val title = if (random.nextInt(3) == 0) "" else prose(random, 20).lineSequence().first().take(40)
                val time = "2026-%02d-%02d %02d:%02d:00".format(1 + n % 12, 1 + n % 28, n % 24, n % 60)
                db.execSQL("INSERT INTO entries (title, body, created_at, updated_at, sync_id) VALUES (?, ?, ?, ?, ?)", arrayOf(title, body, time, time, "s$n"))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @After
    fun tearDown() {
        db.close()
        SQLiteDatabase.deleteDatabase(file)
    }

    // the notes a search should find: every note's own text with its keys swapped out
    private fun expected(query: String): Set<Long> = db.rawQuery("SELECT _id, title, body FROM entries", null).use { rows ->
        buildSet {
            while (rows.moveToNext()) {
                if (AttachmentFormat.searchMatches(rows.getString(1), query) || AttachmentFormat.searchMatches(rows.getString(2), query)) add(rows.getLong(0))
            }
        }
    }

    private fun ids(cursor: Cursor): Set<Long> = buildSet {
        val column = cursor.getColumnIndexOrThrow("_id")
        cursor.moveToPosition(-1)
        while (cursor.moveToNext()) add(cursor.getLong(column))
    }

    private fun collect() = repeat(3) {
        Runtime.getRuntime().gc()
        System.runFinalization()
    }

    private fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()
    private fun freed() = Debug.getRuntimeStat("art.gc.bytes-freed").toLong()

    private class Measured(val ms: Double, val allocatedMb: Double, val heldMb: Double, val count: Int)

    // What one search costs as the list's filter runs it: the time to the cursor and its count,
    // the bytes allocated meanwhile, and the heap the cursor keeps while the list shows it, which is
    // what was allocated less what a full collection freed since.
    private fun measure(query: String, search: (String) -> Cursor): Measured {
        warmUp(query, search)
        collect()
        val allocatedBefore = allocated()
        val freedBefore = freed()
        val started = SystemClock.elapsedRealtimeNanos()
        val cursor = search(query)
        val count = cursor.count
        val ms = (SystemClock.elapsedRealtimeNanos() - started) / 1e6
        val allocatedBytes = allocated() - allocatedBefore
        // kept in a field, as the list's adapter keeps it, so the collection cannot take it
        shown = cursor
        collect()
        val heldBytes = (allocated() - allocatedBefore) - (freed() - freedBefore)
        shown = null
        cursor.close()
        return Measured(ms, allocatedBytes / 1048576.0, heldBytes / 1048576.0, count)
    }

    private var shown: Cursor? = null

    // A first run in a frame of its own: a reference to its cursor left in measure's frame would
    // keep it through the collection before the count starts, and it would be freed in the one
    // after, hiding what the measured cursor holds.
    private fun warmUp(query: String, search: (String) -> Cursor) = search(query).close()

    @Test
    fun findsWhatTheTextWithoutKeysHoldsAndHoldsNoBodies() {
        val total = db.rawQuery("SELECT sum(length(title) + length(body)), count(*) FROM entries", null).use { it.moveToFirst(); it.getLong(0) to it.getInt(1) }
        Log.i(tag, "LIBRARY notes=${total.second} characters=${total.first}")
        // typing "meeting" one key at a time, a word no note holds, words that reach into
        // "[attachment]", one that matches inside every key's "att:", and a query with LIKE's wildcards
        val queries = listOf("m", "me", "mee", "meet", "meeti", "meetin", "meeting", "zqxj", "attach", "[a", "ment]", "att:", "100%", "a_b", "MEETING")
        for (query in queries) {
            assertEquals(query, expected(query), NoteSearch.search(db, -1, query, EntryCursorAdapter.COLUMNS).use { ids(it) })
        }
        // A search that copied every match into a MatrixCursor kept 24 to 25 MB here for the
        // "meeting" keystrokes. The list's own cursor keeps one window of rows in native memory.
        for (query in queries) {
            val measured = measure(query) { NoteSearch.search(db, -1, it, EntryCursorAdapter.COLUMNS) }
            Log.i(tag, "SEARCH \"$query\" matches=${measured.count} ${"%.0f".format(measured.ms)} ms, " +
                "allocated ${"%.1f".format(measured.allocatedMb)} MB, held ${"%.1f".format(measured.heldMb)} MB")
            assertTrue("\"$query\" keeps ${measured.heldMb} MB on the heap", measured.heldMb < 2.0)
        }
    }

    private companion object {
        const val NOTES = 5000
    }
}
