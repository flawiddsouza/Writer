package com.flawiddsouza.writer.attachments

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID

// Attaching a picked or shared file: checked, given a key and a line at once, then prepared in
// the background. Text never waits for the attachment. design.md in the quick-note repository,
// Attaching. Quick Note's Web-UI/src/attachments/attach.js is the reference.
object Attach {
    private const val TAG = "Attach"

    sealed class Result {
        // `id` is the attachment's, for cancelling it when the line never reaches a note
        class Line(val line: String, val id: String) : Result()
        class CantRead(val name: String) : Result() {
            val message get() = CANT_READ
        }
        // the device has no room for the copy, its entry or what is made from it: `needed` bytes,
        // 0 when unknown, such as for a copy that filled the disk, with `free` bytes free
        class NoSpace(val name: String, val video: Boolean, val needed: Long, val free: Long) : Result() {
            val message get() = "Not enough space to attach this ${if (video) "video" else "image"}"
            val detail: String get() {
                val (need, have) = AttachmentMessages.sizes(needed, free)
                return if (needed > 0) "$name needs $need of space and $have is free." else "$name: $have of space is free."
            }
        }
        // anything else, such as Writer signing out meanwhile or Android refusing the video
        // service with Writer in the background: nothing was kept
        class Failed(val name: String) : Result()
    }

    const val CANT_READ = "This file can't be read here"

    class Picked(val uri: Uri, val type: String, val name: String?, val size: Long)

    // `fallbackType` is the type the share intent named, used when the provider names none
    fun describe(context: Context, uri: Uri, fallbackType: String? = null): Picked {
        val resolver = context.contentResolver
        var name: String? = null
        var size = -1L
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) {
                    name = it.getString(0)
                    if (!it.isNull(1)) size = it.getLong(1)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the file's name", e)
        }
        val resolved = try {
            resolver.getType(uri)
        } catch (e: Exception) {
            null
        }
        // no display name means no name, so the alt text is "image" or "video", never a provider's id
        return Picked(uri, typeOf(resolved, fallbackType), name, size)
    }

    // The provider's type, unless it names none or only "application/octet-stream", which says
    // nothing. Then the type the share named, when that is an image or video type, such as
    // "image/*". The checks in start read the file either way.
    internal fun typeOf(resolved: String?, fallback: String?): String {
        val provider = resolved?.trim()?.lowercase()
        if (!provider.isNullOrEmpty() && provider != "application/octet-stream") {
            return provider
        }
        val shared = fallback?.trim()?.lowercase()
        return if (shared != null && (shared.startsWith("image/") || shared.startsWith("video/"))) shared else provider ?: ""
    }

    fun isVideo(picked: Picked) = picked.type.startsWith("video/")
    fun isAttachable(picked: Picked) = picked.type.startsWith("image/") || isVideo(picked)

    // Checks the file, writes its "preparing" entry and starts making its parts. Returns the
    // reference line for the note. Blocks for the checks (and for `copyNow`, the copy into app
    // storage, which the share target needs before its activity closes, and for a video whose size
    // the provider does not give), so call it off the main thread.
    fun start(context: Context, picked: Picked, copyNow: Boolean): Result {
        val label = picked.name ?: "file"
        Attachments.dropOldSources()
        if (!isAttachable(picked)) {
            return Result.CantRead(label)
        }
        val store = Attachments.store
        val generation = store.generation
        val video = isVideo(picked)
        var source: File? = null
        // the provider's size, unknown for some, such as a pipe
        val known = picked.size > 0
        fun noSpace(needed: Long) = Result.NoSpace(label, video, needed, freeSpace(context))
        // the width and height it shows at, for the line's shape
        val shown: Pair<Int, Int>
        try {
            if (video) {
                shown = videoShape(context, picked.uri) ?: return Result.CantRead(label)
                // the copied source, the output and its parts
                if (known && !hasSpace(context, picked.size * 3)) {
                    return noSpace(picked.size * 3)
                }
                if (copyNow || !known) {
                    source = copyToWork(context, picked.uri)
                }
                if (!known && !hasSpace(context, source!!.length() * 2)) {
                    source.delete()
                    return noSpace(source.length() * 3)
                }
            } else {
                // The header, read from the picked file itself before the space check and the
                // copy, so a large file this device can't decode, such as a TIFF, is told as such
                // at once. The copy is not checked again: it reads the same provider, and a file
                // replaced between the two reads fails when it is made and ends "unfinished".
                shown = try {
                    ImagePrep.checkReadable(context.contentResolver, picked.uri)
                } catch (e: ImagePrep.CantRead) {
                    return Result.CantRead(label)
                }
                // the copied source and its part
                if (known && !hasSpace(context, picked.size + AttachmentFormat.PART_MAX)) {
                    return noSpace(picked.size + AttachmentFormat.PART_MAX)
                }
                source = copyToWork(context, picked.uri)
                if (!known && !hasSpace(context, AttachmentFormat.PART_MAX.toLong())) {
                    source.delete()
                    return noSpace(source.length() + AttachmentFormat.PART_MAX)
                }
            }
        } catch (e: IOException) {
            // the copy failed and deleted itself. A disk that filled, such as with no size to check
            // first, is told as such, since the file was read: what it needs is unknown then, so
            // only what is free is said.
            return if (diskFull(e)) noSpace(0) else Result.CantRead(label)
        }

        val key = AttachmentFormat.newKey()
        val id = AttachmentFormat.attachmentId(key)
        // the prepare lock first, or the start-up tidy could mark the entry unfinished
        store.beginPrepare(id)
        try {
            // refused when signing out moved the store on while the file was checked or copied
            store.startPreparing(id, generation)
        } catch (e: Exception) {
            store.endPrepare(id)
            source?.delete()
            throw e
        }
        Attachments.notifyPreparingChanged()

        if (video) {
            try {
                VideoPrepService.start(context, VideoPrepService.Job(id, key, generation, source, if (source == null) picked.uri else null))
            } catch (e: Exception) {
                // nothing will make it, such as when Android refuses the service with Writer in
                // the background: the entry, the lock and the copied source go
                store.deleteEntry(id)
                store.endPrepare(id)
                source?.delete()
                Attachments.prepareEnded(false)
                throw e
            }
        } else {
            val file = source!!
            Attachments.prepareExecutor.execute {
                var done = false
                try {
                    // signing out since it was queued leaves nothing to make
                    if (store.generation == generation) {
                        val (header, bytes) = ImagePrep.prepareImage(file)
                        store.savePreparedPart(id, generation, 0, AttachmentFormat.sealImage(key, header, bytes))
                        store.finishPreparing(id, generation, 1)
                        done = true
                    }
                } catch (e: AttachmentStore.AccountChanged) {
                    // signed out meanwhile
                } catch (e: Exception) {
                    Log.e(TAG, "Preparing an image failed", e)
                } finally {
                    // the copy first, since the disk may be full
                    file.delete()
                    store.endPreparing(id, done)
                    Attachments.prepareEnded(done)
                }
            }
        }
        return Result.Line(line(picked.name, video, key, AttachmentFormat.shapeOf(shown.first, shown.second)), id)
    }

    // start, with an error it did not expect told as Failed rather than as a file that can't be
    // read. The editor and the share target call this.
    fun attach(context: Context, picked: Picked, copyNow: Boolean): Result = try {
        start(context, picked, copyNow)
    } catch (e: Exception) {
        Log.e(TAG, "Attaching a file failed", e)
        Result.Failed(picked.name ?: "file")
    }

    // the reference line for a picked file, from its name and the shape it shows at
    fun line(name: String?, video: Boolean, key: String, shape: AttachmentFormat.Shape?) =
        AttachmentFormat.referenceLine(name, key, if (video) "video" else "image", shape)

    // An attachment whose line never reached a note, such as the editor closing during a pick:
    // its entry and parts go at once, so nothing unused uploads. Work still making it fails at its
    // next write and removes its own files, and a video not started yet leaves the queue.
    fun cancel(id: String) {
        Attachments.store.deleteEntry(id)
        VideoPrepService.cancel(id)
        Attachments.notifyPreparingChanged()
    }

    // Whether app storage can take `bytes` more, and makes the room. getAllocatableBytes counts
    // other apps' cache that Android would clear, which it clears only when asked with
    // allocateBytes, so the space it counts is really free once this returns true.
    internal fun hasSpace(context: Context, bytes: Long): Boolean {
        val storage = context.getSystemService(StorageManager::class.java)
        val volume = storage.getUuidForPath(context.filesDir)
        if (freeSpace(context) < bytes) {
            return false
        }
        return try {
            storage.allocateBytes(volume, bytes)
            true
        } catch (e: IOException) {
            // the cache could not be cleared far enough, such as when another app wrote meanwhile
            Log.w(TAG, "Could not make room for $bytes bytes", e)
            false
        }
    }

    // what app storage can take, counting other apps' cache that Android would clear
    private fun freeSpace(context: Context): Long {
        val storage = context.getSystemService(StorageManager::class.java)
        return storage.getAllocatableBytes(storage.getUuidForPath(context.filesDir))
    }

    // whether a write failed with ENOSPC, which Android's writes carry as their cause
    private fun diskFull(e: Throwable) =
        generateSequence(e) { it.cause }.any { it is ErrnoException && it.errno == OsConstants.ENOSPC }

    // how a copied source is written. Tests swap it for a stream whose writes fail or wait.
    internal var workOutput: (File) -> OutputStream = { it.outputStream() }

    // A copy in app storage: a picked or shared file's read permission can end before the work
    // does. Throws IOException when the copy fails, and VideoPrep.Cancelled when `cancelled` turns
    // true, checked every 64 KiB. Either leaves no file.
    fun copyToWork(context: Context, uri: Uri, cancelled: () -> Boolean = { false }): File {
        val file = File(Attachments.workDir(), "source-" + UUID.randomUUID())
        try {
            (context.contentResolver.openInputStream(uri) ?: throw IOException("Could not open $uri")).use { input ->
                workOutput(file).use { output ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        if (cancelled()) {
                            throw VideoPrep.Cancelled()
                        }
                        val read = input.read(buffer)
                        if (read < 0) {
                            break
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: Exception) {
            file.delete()
            throw if (e is IOException || e is VideoPrep.Cancelled) e else IOException(e)
        }
        return file
    }

    // Whether this device can decode the file's video track, like HEIC for images, and whether
    // Media3, which makes the attachment, can read the file at all: Android's own MediaExtractor
    // reads some files Media3's extractors refuse, such as an MP4 holding an MP3 track, which
    // would otherwise go in as a line and end unfinished. So would one cut off before its end.
    internal fun videoReadable(context: Context, uri: Uri): Boolean = videoShape(context, uri) != null

    // The width and height the video shows at, after its rotation and pixel shape, when this
    // device can read it as videoReadable says, else null.
    internal fun videoShape(context: Context, uri: Uri): Pair<Int, Int>? {
        val extractor = MediaExtractor()
        val decodable = try {
            extractor.setDataSource(context, uri, null)
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }.any { format ->
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (!mime.startsWith("video/")) {
                    return@any false
                }
                // the frame rate key can make a decoder look unsupported
                format.removeKey(MediaFormat.KEY_FRAME_RATE)
                codecs.findDecoderForFormat(format) != null
            }
        } catch (e: Exception) {
            false
        } finally {
            extractor.release()
        }
        if (!decodable) {
            return null
        }
        return try {
            VideoPrep.tracks(context, uri).video?.takeIf { !cutOff(context, uri) }?.let { VideoPrep.displaySize(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Media3 cannot read the video", e)
            null
        }
    }

    private fun cutOff(context: Context, uri: Uri): Boolean =
        context.contentResolver.openFileDescriptor(uri, "r")?.use { file ->
            // -1 for what is no plain file, such as a pipe
            file.statSize >= 0 && FileInputStream(file.fileDescriptor).use { mp4CutOff(it.channel) }
        } ?: false

    // Whether an MP4 is cut off, such as by a download that stopped: its last box says it goes on
    // past the file's end. False for any other format.
    internal fun mp4CutOff(file: FileChannel): Boolean {
        val size = file.size()
        val header = ByteBuffer.allocate(16)
        var at = 0L
        while (at + 8 <= size) {
            header.clear()
            while (header.hasRemaining() && file.read(header, at + header.position()) > 0) {
                // until the header is read, or the file ends inside it
            }
            if (at == 0L && String(header.array(), 4, 4, Charsets.US_ASCII) != "ftyp") {
                return false
            }
            val length = when (val short = header.getInt(0).toLong() and 0xffffffffL) {
                0L -> return false // the last box, up to the file's end
                1L -> header.getLong(8)
                else -> short
            }
            if (length < 8) {
                return false
            }
            at += length
        }
        return at > size
    }
}

// What the user is told about picked or shared files that were not attached, each in words that
// say what happened. No Android, so the JVM tests run it.
object AttachProblems {
    // what attaching needs, said when Writer can't attach (SyncManager.canAttach)
    const val ACCOUNT_NEEDED = "Sign in to an encrypted Quick Note account with attachments to add images and videos."

    // The editor's dialog for files picked while Writer could attach, which it no longer can:
    // signed in to an encrypted account whose attachments a sync found switched off (`switchedOff`,
    // in Quick Note's words), or anything else, such as the automatic sign-out.
    fun cantAttachNow(switchedOff: Boolean, names: List<String>): Pair<String, String> =
        if (switchedOff) "Not attached" to "Attachments are off for this account. Not attached: ${names.joinToString(", ")}."
        else "Not attached" to "Writer can't attach files now. $ACCOUNT_NEEDED"

    // the editor's dialogs, one per kind of problem, as title and text
    fun dialogs(results: List<Attach.Result>): List<Pair<String, String>> {
        val dialogs = ArrayList<Pair<String, String>>()
        fun names(of: List<String>) = of.joinToString(", ")
        val cantRead = results.filterIsInstance<Attach.Result.CantRead>().map { it.name }
        if (cantRead.isNotEmpty()) {
            dialogs.add(Attach.CANT_READ to names(cantRead))
        }
        for ((title, files) in results.filterIsInstance<Attach.Result.NoSpace>().groupBy { it.message }) {
            dialogs.add(title to files.joinToString("\n") { it.detail })
        }
        val failed = results.filterIsInstance<Attach.Result.Failed>().map { it.name }
        if (failed.isNotEmpty()) {
            dialogs.add("Not attached" to "Something went wrong while attaching ${names(failed)}. Try again.")
        }
        return dialogs
    }

    // the share target's line for one file, or null when it was attached
    fun shareLine(result: Attach.Result): String? = when (result) {
        is Attach.Result.Line -> null
        is Attach.Result.CantRead -> "${result.message}: ${result.name}"
        is Attach.Result.NoSpace -> "${result.message}. ${result.detail}"
        is Attach.Result.Failed -> "Something went wrong, so this wasn't added. Share it again: ${result.name}"
    }
}
