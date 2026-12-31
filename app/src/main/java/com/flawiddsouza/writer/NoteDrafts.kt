package com.flawiddsouza.writer

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

// The text of a note that is open in the editor: `body` as the field holds it, unsaved typing
// included, and `openedBody` as the note was when it was opened (null for a new note). The title is
// not here: Android cuts a field of one line at 5,000 characters, so it fits the saved state.
class NoteDraft(@JvmField val body: String, @JvmField val openedBody: String?)

// Keeps the text of an open note in a file while its editor is stopped, so the note comes back
// after Android ends Writer in the background. Android carries a stopped screen's saved state in
// one message of about half a megabyte at most and ends the app when the state is larger, which a
// long note's text was: once in the field and once as opened. So the saved state holds only a
// draft's key, and the text is here. Only when the disk is full does the state hold it, packed.
//
// The files hold note text as the database does, so they are in the folder that cloud backup and
// device transfer leave out, signing out of an encrypted account deletes them with the notes
// (SyncManager.clearDevice), and each is deleted once its note is saved. One whose editor Android
// dropped without a save, such as when Writer is swiped away, goes when the list next starts new.
class NoteDrafts(
    private val dir: File,
    private val failed: (IOException) -> Unit = { android.util.Log.e("NoteDrafts", "Could not keep the open note's text", it) },
) {
    // Whether the draft is written. It never throws, since that would end Writer here and now: when
    // the disk is full, the caller keeps the text in the saved state (pack).
    fun save(key: String, draft: NoteDraft): Boolean {
        val part = File(dir, "$key.part")
        try {
            dir.mkdirs()
            DataOutputStream(part.outputStream().buffered()).use { out ->
                write(out, draft)
            }
            // whole or not at all: a draft cut short would bring back half a note
            Files.move(part.toPath(), File(dir, key).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return true
        } catch (e: IOException) {
            part.delete()
            failed(e)
            return false
        }
    }

    // null when there is no such draft or it cannot be read
    fun load(key: String): NoteDraft? = try {
        DataInputStream(File(dir, key).inputStream().buffered()).use { input ->
            read(input)
        }
    } catch (e: IOException) {
        null
    }

    fun delete(key: String) {
        File(dir, key).delete()
    }

    fun deleteAll() {
        dir.listFiles()?.forEach { it.delete() }
    }

    companion object {
        private fun write(out: DataOutputStream, draft: NoteDraft) {
            write(out, draft.body)
            out.writeBoolean(draft.openedBody != null)
            draft.openedBody?.let { write(out, it) }
        }

        private fun read(input: DataInputStream) = NoteDraft(readText(input), if (input.readBoolean()) readText(input) else null)

        // The text's own 16-bit units, not UTF-8: encoding would replace half of a character pair that
        // stands alone, and the text has to come back exactly as it was.
        private fun write(out: DataOutputStream, text: String) {
            val bytes = ByteBuffer.allocate(text.length * 2)
            bytes.asCharBuffer().put(text)
            out.writeInt(text.length)
            out.write(bytes.array())
        }

        private fun readText(input: DataInputStream): String {
            val length = input.readInt()
            // a length no file of this size can hold means a damaged file, not memory to set aside
            if (length < 0 || length.toLong() * 2 > input.available()) throw IOException("not a draft")
            return ByteBuffer.wrap(ByteArray(length * 2).also { input.readFully(it) }).asCharBuffer().toString()
        }

        // A draft compressed, for the saved state when its file cannot be written
        @JvmStatic
        fun pack(draft: NoteDraft): ByteArray = ByteArrayOutputStream().also { packed ->
            DataOutputStream(DeflaterOutputStream(packed).buffered()).use { write(it, draft) }
        }.toByteArray()

        @JvmStatic
        fun unpack(packed: ByteArray): NoteDraft =
            read(DataInputStream(ByteArrayInputStream(InflaterInputStream(ByteArrayInputStream(packed)).readBytes())))

        @JvmStatic
        fun of(context: Context) = NoteDrafts(File(context.noBackupFilesDir, "note-drafts"))

        @JvmStatic
        fun newKey(): String = UUID.randomUUID().toString()
    }
}
