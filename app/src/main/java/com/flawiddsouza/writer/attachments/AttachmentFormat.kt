package com.flawiddsouza.writer.attachments

import com.flawiddsouza.writer.sync.QuickNoteCrypto
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// The attachment format shared with Quick Note: docs/attachments/format.md in the
// quick-note repository is the contract, and its Web-UI/src/attachments/format.js the reference.
// Reference lines, ids, and sealing and opening parts. Nothing here touches storage, the network
// or Android, so the JVM tests run all of it.
object AttachmentFormat {
    const val PART_MAX = 2097168 // 2 MiB plus a 16-byte tag
    const val DATA_PART_SIZE = 2097152
    const val PART0_MIN = 31
    const val DATA_PART_MIN = 17
    const val SIZE_MAX = 4503599623176192L // (2^31 - 2) x 2 MiB, so K fits a signed 32-bit integer
    private const val NUMBER_MAX = 9007199254740991L // JavaScript's Number.MAX_SAFE_INTEGER
    const val PIXEL_LIMIT = 4194304
    // the longest side WebP can encode, one less than the 16,384 format.md allows
    const val SIDE_LIMIT = 16383

    const val LAYOUT_IMAGE: Byte = 0x01
    const val LAYOUT_VIDEO: Byte = 0x02

    private const val KEY_PATTERN = "[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]"
    // the key, then the optional shape "<w>x<h>"
    private val LINE = Regex("!\\[[^\\[\\]\\r\\n]*\\]\\(att:($KEY_PATTERN)(?: \"([1-9][0-9]{0,4})x([1-9][0-9]{0,4})\")?\\)")
    private const val SHAPE_MAX = 99999
    private val USED = Regex("att:($KEY_PATTERN)")
    private val KEY = Regex(KEY_PATTERN)

    private val random = SecureRandom()

    // An attachment's shape as its line gives it: the width and height it shows at. Readers use
    // only the ratio.
    data class Shape(val width: Int, val height: Int) {
        override fun toString() = "${width}x$height"
    }

    // A line of a text that is a reference as a whole: its range in the text, its key, and its
    // shape when the line has one.
    data class ReferenceLine(val start: Int, val end: Int, val key: String, val shape: Shape? = null)

    // The whole-line references of a text, with lines as CodeMirror and Kotlin's lines() split
    // them: CRLF, a lone CR or a lone LF. The editor draws these, and lists show them as PLACEHOLDER.
    fun referenceLines(text: CharSequence): List<ReferenceLine> {
        // By hand, not with a pattern for the line breaks: Android copies the whole text again for
        // every match of one, which took seconds in a long note.
        val whole = text.toString()
        val found = ArrayList<ReferenceLine>()
        var start = 0
        while (true) {
            var end = start
            while (end < whole.length && whole[end] != '\n' && whole[end] != '\r') end++
            if (whole.startsWith("![", start)) {
                LINE.matchEntire(whole.substring(start, end))?.let { match ->
                    val (key, width, height) = match.destructured
                    found.add(ReferenceLine(start, end, key, if (width.isEmpty()) null else Shape(width.toInt(), height.toInt())))
                }
            }
            if (end == whole.length) {
                return found
            }
            start = if (whole.startsWith("\r\n", end)) end + 2 else end + 1
        }
    }

    // The key of a line that is a reference as a whole, or null. A full match, never a find.
    fun lineKey(line: CharSequence): String? = LINE.matchEntire(line)?.groupValues?.get(1)

    // Every key the texts use, whole line or not, in order of appearance, without repeats.
    fun keysUsed(vararg texts: String?): List<String> {
        val keys = LinkedHashSet<String>()
        for (text in texts) {
            USED.findAll(text ?: "").forEach { keys.add(it.groupValues[1]) }
        }
        return keys.toList()
    }

    // The ids a note uses, in its title or content, sorted, no repeats: the `attachments` field.
    fun idsUsed(title: String?, content: String?): List<String> =
        keysUsed(title, content).map { attachmentId(it) }.toSortedSet().toList()

    // The line for a picked file: its name cleaned once with cleanAlt, so a dotted name such as
    // "my.photo.jpg" keeps "my.photo", and its shape when known.
    fun referenceLine(name: String?, key: String, fallback: String = "image", shape: Shape? = null) =
        "![${cleanAlt(name, fallback)}](att:$key${if (shape == null) "" else " \"$shape\""})"

    // The shape for a picked file that shows at `width` by `height`, each side at most 5 digits:
    // a larger one is scaled down keeping its ratio. Null when a side is not positive.
    fun shapeOf(width: Int, height: Int): Shape? {
        if (width <= 0 || height <= 0) {
            return null
        }
        val scale = minOf(1.0, SHAPE_MAX.toDouble() / maxOf(width, height))
        return Shape(Math.round(width * scale).toInt().coerceIn(1, SHAPE_MAX), Math.round(height * scale).toInt().coerceIn(1, SHAPE_MAX))
    }

    // Where the lines of picked files go, given the selection now. `replacing` is the selection when
    // the files were asked for, whose text the lines replace, as a paste does. Reading a file takes a
    // moment, and text selected meanwhile stays: the lines then go in at its end.
    fun insertRange(selection: Pair<Int, Int>, replacing: Pair<Int, Int>?): Pair<Int, Int> {
        val from = minOf(selection.first, selection.second)
        val to = maxOf(selection.first, selection.second)
        return if (selection == replacing) from to to else to to to
    }

    // The text that replaces `from`..`to` of a note, and where the cursor goes in the note after.
    class LinesInsert(val text: String, val cursor: Int)

    // Puts each line on its own line, as Quick Note's attach.js lineInsertion does: a line break
    // before unless one precedes, and one after unless one already follows. The cursor goes to the
    // start of whatever follows the lines, never to the end of the last one, where typing would
    // join that line and turn its picture back into text.
    fun linesInsert(text: CharSequence, from: Int, to: Int, lines: List<String>): LinesInsert {
        val before = if (from > 0 && text[from - 1] != '\n') "\n" else ""
        val breakFollows = to < text.length && text[to] == '\n'
        val insert = before + lines.joinToString("\n") + (if (breakFollows) "" else "\n")
        return LinesInsert(insert, from + insert.length + (if (breakFollows) 1 else 0))
    }

    // The picked file's name without its extension, without [ ] CR LF, trimmed and cut to 100
    // code points, or the fallback when that leaves nothing.
    fun cleanAlt(name: String?, fallback: String = "image"): String {
        val withoutExtension = (name ?: "").replace(Regex("\\.[^.]*$"), "")
        val cleaned = withoutExtension.replace(Regex("[\\[\\]\\r\\n]"), "").trim()
        val cut = if (cleaned.codePointCount(0, cleaned.length) > 100) {
            cleaned.substring(0, cleaned.offsetByCodePoints(0, 100))
        } else cleaned
        return cut.trim().ifEmpty { fallback }
    }

    // Note lists, snippets and search never see a key: each whole-line reference becomes a
    // placeholder, and a key inside a sentence loses its key.
    const val PLACEHOLDER = "[attachment]"

    fun withoutKeys(text: String?): String? {
        if (text == null || !text.contains("att:")) {
            return text
        }
        val result = StringBuilder(text)
        for (line in referenceLines(text).asReversed()) {
            result.replace(line.start, line.end, PLACEHOLDER)
        }
        return USED.replace(result, "att:…")
    }

    // At most `length` characters of `text` for a list: keys swapped out before the cut, so a
    // reference line cut in half never shows part of its key.
    fun snippet(text: String?, length: Int): String = (withoutKeys(text) ?: "").take(length)

    // The start of a note's text for its row in the note list: keys swapped out, then cut once it
    // holds `length` characters other than line breaks, which a row with a title leaves out. A row
    // that shows fewer characters than that shows what it would with the whole text.
    fun listStart(text: String?, length: Int): String {
        val shown = withoutKeys(text) ?: ""
        var kept = 0
        for (index in shown.indices) {
            if (shown[index] != '\n' && shown[index] != '\r' && ++kept == length) {
                return shown.substring(0, index + 1)
            }
        }
        return shown
    }

    // The start of a text that a read cut at `limit` characters, such as SQLite's substr, ready for
    // snippet: when it was cut, its last line goes, since it may be a reference line cut in half,
    // and in a text of one line, everything from its last "att:" goes.
    fun startOf(prefix: String, limit: Int): String {
        if (prefix.length < limit) {
            return prefix
        }
        val lineEnd = maxOf(prefix.lastIndexOf('\n'), prefix.lastIndexOf('\r'))
        if (lineEnd >= 0) {
            return prefix.substring(0, lineEnd)
        }
        val key = prefix.lastIndexOf("att:")
        return if (key >= 0) prefix.substring(0, key) else prefix
    }

    // Whether a note list search for `query` matches `text`, never by key text: as SQLite's LIKE
    // compared before, ignoring case for ASCII letters only.
    fun searchMatches(text: String?, query: String): Boolean {
        if (text == null) {
            return false
        }
        fun lower(value: String) = buildString(value.length) { value.forEach { append(if (it in 'A'..'Z') it + 32 else it) } }
        return lower(withoutKeys(text)!!).contains(lower(query))
    }

    // ---------- keys and ids

    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder = Base64.getUrlDecoder()

    // A new attachment key as it appears in a reference line.
    fun newKey(): String = urlEncoder.encodeToString(ByteArray(32).also { random.nextBytes(it) })

    fun keyBytes(key: String): ByteArray {
        require(KEY.matches(key)) { "Not an attachment key" }
        return urlDecoder.decode(key)
    }

    private val ID_PREFIX = "att-id:".toByteArray(Charsets.US_ASCII)

    fun attachmentId(key: String): String = attachmentId(keyBytes(key))

    fun attachmentId(keyBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(ID_PREFIX)
        return QuickNoteCrypto.toHex(digest.digest(keyBytes).copyOf(16))
    }

    // ---------- the header

    class FormatError(message: String) : Exception(message)

    // The header's top-level fields, read with org.json. Integers come back as Int or Long, other
    // numbers as Double or BigDecimal, which the field checks refuse. org.json recurses for every level
    // of nesting. How deep it gets before the stack is full depends on the device and the build, and is
    // far less in a debug build. format.md calls a header nested deeper than that broken, so the
    // overflow is caught here, where nothing else holds on to what was half read.
    fun parseHeader(bytes: ByteArray): Map<String, Any?> {
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            throw FormatError("Header is not UTF-8")
        }
        val value = try {
            JSONTokener(text).nextValue()
        } catch (e: JSONException) {
            throw FormatError("Header is not JSON")
        } catch (e: StackOverflowError) {
            throw FormatError("Header nests too deep")
        }
        return fields(value) ?: throw FormatError("Header is not an object")
    }

    // an object's fields, from the parsed header or from a map the tests build
    private fun fields(value: Any?): Map<String, Any?>? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { value.opt(it) }
        is Map<*, *> -> value.entries.associate { it.key.toString() to it.value }
        else -> null
    }

    // ---------- headers

    // Every string written is a constant or a codecs string that passed codecsKnown, so plain
    // quotes need no escaping.
    data class PictureHeader(val type: String, val width: Int, val height: Int) {
        fun toJson() = "{\"type\":\"$type\",\"width\":$width,\"height\":$height}"
    }

    data class VideoHeader(
        val codecs: String, val width: Int, val height: Int, val durationMs: Long, val size: Long, val poster: PictureHeader,
        val type: String = "video/mp4",
    ) {
        fun toJson() = "{\"type\":\"$type\",\"codecs\":\"$codecs\",\"width\":$width,\"height\":$height," +
            "\"durationMs\":$durationMs,\"size\":$size,\"poster\":${poster.toJson()}}"
    }

    private val IMAGE_TYPES = setOf("image/webp", "image/jpeg")
    private val VIDEO_TOKEN = Regex("(avc1|hvc1)\\.[A-Za-z0-9.]+")
    private val AUDIO_TOKENS = setOf("mp4a.40.2", "opus")

    // the value as a Long when it is an integer from min to max, else null
    private fun integerIn(value: Any?, min: Long, max: Long): Long? =
        if (value is Int || value is Long) (value as Number).toLong().takeIf { it in min..max } else null

    private fun picture(value: Any?, what: String): PictureHeader {
        val header = fields(value) ?: throw FormatError("$what is not an object")
        val type = header["type"]
        if (type !is String || type !in IMAGE_TYPES) {
            throw FormatError("$what type")
        }
        val width = integerIn(header["width"], 1, 16384)
        val height = integerIn(header["height"], 1, 16384)
        if (width == null || height == null) {
            throw FormatError("$what size")
        }
        if (width * height > PIXEL_LIMIT) {
            throw FormatError("$what has more than 4,194,304 pixels")
        }
        return PictureHeader(type, width.toInt(), height.toInt())
    }

    fun checkImageHeader(header: Map<String, Any?>): PictureHeader = picture(header, "Image")

    // Whether the codecs string has the form format.md gives: one known video token first, then
    // at most one known audio token, separated by ", ". Anything else is not a broken header, only
    // a video this device can't play.
    fun codecsKnown(codecs: String): Boolean {
        val tokens = codecs.split(", ")
        return tokens.size <= 2 && VIDEO_TOKEN.matches(tokens[0]) && (tokens.size == 1 || tokens[1] in AUDIO_TOKENS)
    }

    fun checkVideoHeader(header: Map<String, Any?>): VideoHeader {
        if (header["type"] != "video/mp4") {
            throw FormatError("Video type")
        }
        val codecs = header["codecs"] as? String ?: throw FormatError("Video codecs")
        val width = integerIn(header["width"], 1, 16384)
        val height = integerIn(header["height"], 1, 16384)
        if (width == null || height == null) {
            throw FormatError("Video size")
        }
        if (minOf(width, height) > 2160 || maxOf(width, height) > 4096) {
            throw FormatError("Video larger than 4K")
        }
        val durationMs = integerIn(header["durationMs"], 1, NUMBER_MAX) ?: throw FormatError("Video duration")
        val size = integerIn(header["size"], 1, SIZE_MAX) ?: throw FormatError("Video file size")
        val poster = fields(header["poster"]) ?: throw FormatError("Video preview frame")
        return VideoHeader(codecs, width.toInt(), height.toInt(), durationMs, size, picture(poster, "Preview frame"))
    }

    // Data parts of a video of `size` bytes, and its part count K.
    fun dataPartCount(size: Long): Long = (size + DATA_PART_SIZE - 1) / DATA_PART_SIZE
    fun videoPartCount(size: Long): Long = dataPartCount(size) + 1

    // The plaintext length of data part n (1-based) of a video of `size` bytes.
    fun dataPartLength(size: Long, n: Long): Int {
        val count = dataPartCount(size)
        return if (n < count) DATA_PART_SIZE else (size - (count - 1) * DATA_PART_SIZE).toInt()
    }

    // The size an image is shrunk to so it has at most `limit` pixels and no side over SIDE_LIMIT,
    // never enlarged. The pixel limit alone leaves a very long image, such as a scroll screenshot,
    // with a side WebP cannot encode. Quick Note's image.js fitPixels does the same.
    fun fitPixels(width: Int, height: Int, limit: Int = PIXEL_LIMIT): Pair<Int, Int> {
        val scale = minOf(1.0, Math.sqrt(limit.toDouble() / (width.toDouble() * height)), SIDE_LIMIT.toDouble() / maxOf(width, height))
        var w = maxOf(1, Math.floor(width * scale).toInt())
        var h = maxOf(1, Math.floor(height * scale).toInt())
        // floating point can leave one pixel too many
        while (w.toLong() * h > limit) {
            if (w >= h) w-- else h--
        }
        return w to h
    }

    // The size a preview frame is drawn at: within the pixel limit, its longer side at most `maxSide`.
    fun fitPicture(width: Int, height: Int, maxSide: Int? = null): Pair<Int, Int> {
        var (w, h) = fitPixels(width, height)
        if (maxSide != null && maxOf(w, h) > maxSide) {
            val scale = maxSide.toDouble() / maxOf(w, h)
            w = maxOf(1, Math.round(w * scale).toInt())
            h = maxOf(1, Math.round(h * scale).toInt())
        }
        return w to h
    }

    // ---------- an image or preview frame's own type and size

    fun readPictureSize(bytes: ByteArray): PictureHeader? {
        fun u8(offset: Int) = bytes[offset].toInt() and 0xff
        fun u16le(offset: Int) = u8(offset) or (u8(offset + 1) shl 8)
        fun u16be(offset: Int) = (u8(offset) shl 8) or u8(offset + 1)
        fun ascii(offset: Int, length: Int) = String(bytes, offset, length, Charsets.ISO_8859_1)
        if (bytes.size >= 30 && ascii(0, 4) == "RIFF" && ascii(8, 4) == "WEBP") {
            return when (ascii(12, 4)) {
                "VP8 " -> if (u8(23) == 0x9d && u8(24) == 0x01 && u8(25) == 0x2a) {
                    PictureHeader("image/webp", u16le(26) and 0x3fff, u16le(28) and 0x3fff)
                } else null
                "VP8L" -> if (u8(20) == 0x2f) {
                    val bits = u8(21).toLong() or (u8(22).toLong() shl 8) or (u8(23).toLong() shl 16) or (u8(24).toLong() shl 24)
                    PictureHeader("image/webp", ((bits and 0x3fff) + 1).toInt(), (((bits ushr 14) and 0x3fff) + 1).toInt())
                } else null
                "VP8X" -> PictureHeader(
                    "image/webp",
                    (u8(24) or (u8(25) shl 8) or (u8(26) shl 16)) + 1,
                    (u8(27) or (u8(28) shl 8) or (u8(29) shl 16)) + 1,
                )
                else -> null
            }
        }
        if (bytes.size >= 4 && u8(0) == 0xff && u8(1) == 0xd8) {
            var offset = 2
            while (offset + 9 <= bytes.size) {
                if (u8(offset) != 0xff) {
                    return null
                }
                val marker = u8(offset + 1)
                if (marker == 0xff) {
                    offset++
                    continue
                }
                val length = u16be(offset + 2)
                // SOF0 to SOF15, without DHT (c4), JPG (c8) and DAC (cc)
                if (marker in 0xc0..0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc) {
                    return PictureHeader("image/jpeg", u16be(offset + 7), u16be(offset + 5))
                }
                offset += 2 + length
            }
        }
        return null
    }

    private fun checkPictureMatches(header: PictureHeader, file: ByteArray, what: String) {
        if (readPictureSize(file) != header) {
            throw FormatError("$what does not match its header")
        }
    }

    // ---------- sealing and opening

    private fun plaintextWithHeader(headerJson: String, file: ByteArray): ByteArray {
        val headerBytes = headerJson.toByteArray(Charsets.UTF_8)
        require(headerBytes.size <= 0xffff) { "Header too long" }
        val plain = ByteArray(2 + headerBytes.size + file.size)
        plain[0] = (headerBytes.size shr 8).toByte()
        plain[1] = headerBytes.size.toByte()
        headerBytes.copyInto(plain, 2)
        file.copyInto(plain, 2 + headerBytes.size)
        return plain
    }

    private class Split(val header: Map<String, Any?>, val file: ByteArray)

    private fun splitHeader(plain: ByteArray): Split {
        if (plain.size < 2) {
            throw FormatError("Plaintext too short")
        }
        val length = ((plain[0].toInt() and 0xff) shl 8) or (plain[1].toInt() and 0xff)
        if (2 + length > plain.size) {
            throw FormatError("Header length runs past the plaintext")
        }
        return Split(parseHeader(plain.copyOfRange(2, 2 + length)), plain.copyOfRange(2 + length, plain.size))
    }

    private fun gcm(mode: Int, key: ByteArray, nonce: ByteArray, layout: Byte): Cipher {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(byteArrayOf(layout))
        return cipher
    }

    // Part 0 of an image: layout 0x01.
    fun sealImage(key: String, header: PictureHeader, file: ByteArray, nonce: ByteArray = ByteArray(12).also { random.nextBytes(it) }): ByteArray {
        val cipher = gcm(Cipher.ENCRYPT_MODE, keyBytes(key), nonce, LAYOUT_IMAGE).doFinal(plaintextWithHeader(header.toJson(), file))
        val part = ByteArray(13 + cipher.size)
        part[0] = LAYOUT_IMAGE
        nonce.copyInto(part, 1)
        cipher.copyInto(part, 13)
        require(part.size <= PART_MAX) { "Image part too large" }
        return part
    }

    // the plaintext room part 0 of an image needs beyond its file: layout, nonce, header length
    // and header, tag
    const val IMAGE_HEADER_ROOM = 13 + 2 + 120 + 16

    private fun videoNonce(prefix: ByteArray, n: Long, last: Boolean): ByteArray {
        val nonce = ByteArray(12)
        prefix.copyInto(nonce)
        nonce[7] = (n ushr 24).toByte()
        nonce[8] = (n ushr 16).toByte()
        nonce[9] = (n ushr 8).toByte()
        nonce[10] = n.toByte()
        nonce[11] = if (last) 1 else 0
        return nonce
    }

    // Seals a video's parts as they are made: data parts first, in order, then the head once
    // `size` and the duration are known. One sealer per attempt, so a retry draws a new prefix.
    class VideoSealer(key: String, val prefix: ByteArray = ByteArray(7).also { random.nextBytes(it) }) {
        private val keyBytes = keyBytes(key)

        // part n of N, n from 1
        fun sealData(n: Long, last: Boolean, bytes: ByteArray, length: Int = bytes.size): ByteArray {
            require(n >= 1 && length >= 1 && length <= DATA_PART_SIZE && (last || length == DATA_PART_SIZE)) { "Bad data part" }
            return gcm(Cipher.ENCRYPT_MODE, keyBytes, videoNonce(prefix, n, last), LAYOUT_VIDEO).doFinal(bytes, 0, length)
        }

        fun sealHead(header: VideoHeader, poster: ByteArray): ByteArray {
            val cipher = gcm(Cipher.ENCRYPT_MODE, keyBytes, videoNonce(prefix, 0, false), LAYOUT_VIDEO)
                .doFinal(plaintextWithHeader(header.toJson(), poster))
            val part = ByteArray(8 + cipher.size)
            part[0] = LAYOUT_VIDEO
            prefix.copyInto(part, 1)
            cipher.copyInto(part, 8)
            require(part.size <= PART_MAX) { "Video head too large" }
            return part
        }
    }

    private fun open(key: ByteArray, nonce: ByteArray, layout: Byte, cipher: ByteArray, offset: Int): ByteArray = try {
        gcm(Cipher.DECRYPT_MODE, key, nonce, layout).doFinal(cipher, offset, cipher.size - offset)
    } catch (e: GeneralSecurityException) {
        throw FormatError("Part fails to decrypt")
    }

    // `parts` is K
    sealed class Head {
        abstract val parts: Int
    }
    class ImageHead(val header: PictureHeader, val file: ByteArray) : Head() {
        override val parts get() = 1
    }
    class VideoHead(val header: VideoHeader, val poster: ByteArray, val prefix: ByteArray) : Head() {
        val dataParts: Long get() = dataPartCount(header.size)
        override val parts get() = (dataParts + 1).toInt()
    }

    // Opens part 0 of either layout and checks it against format.md's rules. K follows from it:
    // 1 for an image, Head.parts for a video.
    fun openPart0(key: String, part: ByteArray): Head {
        if (part.size < PART0_MIN || part.size > PART_MAX) {
            throw FormatError("Part 0 size")
        }
        val keyBytes = keyBytes(key)
        return when (part[0]) {
            LAYOUT_IMAGE -> {
                val split = splitHeader(open(keyBytes, part.copyOfRange(1, 13), LAYOUT_IMAGE, part, 13))
                val header = checkImageHeader(split.header)
                checkPictureMatches(header, split.file, "Image")
                ImageHead(header, split.file)
            }
            LAYOUT_VIDEO -> {
                val prefix = part.copyOfRange(1, 8)
                val split = splitHeader(open(keyBytes, videoNonce(prefix, 0, false), LAYOUT_VIDEO, part, 8))
                val header = checkVideoHeader(split.header)
                checkPictureMatches(header.poster, split.file, "Preview frame")
                VideoHead(header, split.file, prefix)
            }
            else -> throw FormatError("Unknown layout")
        }
    }

    // Opens data part n (from 1) of a video whose head was opened with openPart0.
    fun openDataPart(key: String, head: VideoHead, n: Long, part: ByteArray): ByteArray {
        val count = head.dataParts
        if (n < 1 || n > count) {
            throw FormatError("No such part")
        }
        val plain = open(keyBytes(key), videoNonce(head.prefix, n, n == count), LAYOUT_VIDEO, part, 0)
        if (plain.size != dataPartLength(head.header.size, n)) {
            throw FormatError("Data part length does not match the size")
        }
        return plain
    }

    // Whether a part's length can be right for part n of K, without the key: the sizes the
    // server checks and a part file of the wrong length, such as an empty one, counts as missing.
    fun partLengthFits(n: Int, parts: Int, length: Long): Boolean = when {
        n == 0 -> length in PART0_MIN..PART_MAX
        n < parts - 1 -> length == PART_MAX.toLong()
        else -> length in DATA_PART_MIN..PART_MAX
    }
}
