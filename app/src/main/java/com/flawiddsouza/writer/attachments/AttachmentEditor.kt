package com.flawiddsouza.writer.attachments

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.net.Network
import android.text.Editable
import android.text.Layout
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ImageSpan
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.EditText
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.CodecSpecificDataUtil
import com.flawiddsouza.writer.R

// The box an attachment is drawn in: its own size, one pixel to one dp, never enlarged, and
// shrunk to fit the editor's `width` and `maxHeight`, keeping its shape. No Android, so the JVM
// tests run it.
internal fun fitBox(width: Int, maxHeight: Int, shape: AttachmentFormat.Shape, density: Float): Pair<Int, Int> {
    val ownWidth = shape.width.toDouble() * density
    val ownHeight = shape.height.toDouble() * density
    var scale = minOf(1.0, width / ownWidth)
    if (maxHeight > 0) {
        scale = minOf(scale, maxHeight / ownHeight)
    }
    return maxOf(1, Math.round(ownWidth * scale).toInt()) to maxOf(1, Math.round(ownHeight * scale).toInt())
}

// The stretch of the note whose pictures are held decoded, in the text's own vertical coordinates:
// what the view shows, and `screens` view heights above and below it, so a picture is decoded
// before it scrolls into view. No Android, so the JVM tests run it.
internal fun heldRange(viewTop: Int, viewHeight: Int, screens: Int): IntRange =
    (viewTop - viewHeight * screens)..(viewTop + viewHeight + viewHeight * screens)

// whether a box from `top` to `bottom` reaches into `range`
internal fun reaches(top: Int, bottom: Int, range: IntRange) = bottom > range.first && top < range.last

// Draws each whole-line attachment reference in the editor as its image, or as its video's
// preview frame with the length and a play button: an ImageSpan over the line's text keeps the
// picture's space, and the picture is drawn over it at the size it is shown. The text stays in
// the note, so the cursor, selection and copy treat the line as one line.
//
// Memory: a note can hold any number of pictures, so only those on or near the screen are held
// decoded (heldRange), and no decrypted file stays in memory once it is decoded: a picture that
// comes near again, or has to grow, is read from the cache on disk and decrypted again. Every
// line keeps its picture's space either way, so the text never moves as pictures come and go. design.md in the quick-note repository, Showing. Quick Note's
// Web-UI/src/attachments/widget.js is the reference, messages included.
@OptIn(UnstableApi::class)
class AttachmentEditor(
    private val noteText: NoteEditText,
    private val openVideo: (key: String) -> Unit,
) {
    private companion object {
        const val PREPARING = "Still being prepared"
        const val CANT_SHOW = AttachmentMessages.CANT_SHOW
        // View heights above and below the view whose pictures stay decoded. One is enough for a
        // picture to be ready when it scrolls in, and keeps at most three views of pixels.
        const val HELD_SCREENS = 1
        // the note under an attachment, from its entry
        fun note(entry: AttachmentStore.Entry?): String? = when (entry?.upload) {
            AttachmentStore.FULL -> "Not uploaded: storage full"
            AttachmentStore.TOO_LARGE -> AttachmentMessages.tooLarge(entry.size, com.flawiddsouza.writer.sync.SyncManager.attachmentsLimit)
            AttachmentStore.FAILED -> "Couldn't be uploaded"
            else -> null
        }

        fun formatDuration(ms: Long): String {
            val seconds = Math.round(ms / 1000.0)
            val h = seconds / 3600
            val m = (seconds / 60) % 60
            val s = (seconds % 60).toString().padStart(2, '0')
            return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$s" else "$m:$s"
        }
    }

    private val editText: EditText = noteText
    private val context: Context = editText.context
    private val density = context.resources.displayMetrics.density
    private fun sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, context.resources.displayMetrics)
    private val shown = HashMap<String, Shown>()
    // the ones asked to hold their picture, which are those on or near the screen at the last draw
    private val held = HashSet<Shown>()
    private var destroyed = false
    private var lastWidth = 0
    // the privacy mode's strength, so a picture fades with the text
    var alpha = 255
        set(value) {
            field = value
            editText.invalidate()
        }

    private val rescanSoon = Runnable { rescan() }

    // The stretch of the text that changed since the last rescan, empty when from is -1. Only its
    // lines can have become references or stopped being ones, so a letter typed in a long note
    // never has the rest of the note read.
    private var changedFrom = -1
    private var changedTo = -1
    // a span went with deleted text, so its picture may have no line left
    private var spansGone = false

    private val watcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
            if (count > 0 && s is Spanned && s.getSpans(start, start + count, AttachmentSpan::class.java).isNotEmpty()) {
                spansGone = true
            }
        }
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            // the end of an earlier change moves with the text ahead of it
            val moved = if (changedTo >= start + before) changedTo + count - before else changedTo
            changedTo = maxOf(moved, start + count)
            changedFrom = if (changedFrom < 0) start else minOf(changedFrom, start)
        }
        override fun afterTextChanged(s: Editable?) {
            editText.removeCallbacks(rescanSoon)
            editText.post(rescanSoon)
        }
    }

    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        val width = availableWidth()
        if (width > 0 && width != lastWidth) {
            lastWidth = width
            shown.values.forEach { it.resize() }
        }
    }

    // Looks again at whatever has not been read yet, and at the upload status of what has, such
    // as "Not uploaded: storage full". Runs when something finishes preparing, when an upload's
    // status changes, at every new session and every change of why there is none, such as a sign
    // in ending (Attachments tells the preparing listeners of each), and when a network comes back.
    private val reload = Runnable { shown.values.forEach { if (it.opened == null || it.message != null) it.load() else it.refreshNote() } }
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Attachments.main.post(reload)
        }
    }

    // Android asks for memory back once Writer is no longer on screen, and again once its process
    // may be ended to make room: first the pictures off screen go, then all of them. They are
    // decoded again at the next draw.
    private val memory = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
                hold(emptySet())
            } else if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                hold(near(0).map { it.shown }.toSet())
            }
        }
        override fun onConfigurationChanged(newConfig: Configuration) {}
        @Deprecated("Deprecated in ComponentCallbacks")
        override fun onLowMemory() {
            // comes to the app in front too
            hold(near(0).map { it.shown }.toSet())
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun start() {
        editText.addTextChangedListener(watcher)
        editText.addOnLayoutChangeListener(layoutListener)
        Attachments.addPreparingListener(reload)
        context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        editText.setOnTouchListener(TapListener())
        context.registerComponentCallbacks(memory)
        noteText.drawOver = { canvas ->
            drawPictures(canvas)
            outlineSelected(canvas)
        }
        changedFrom = 0
        changedTo = editText.length()
        rescan()
    }

    fun destroy() {
        destroyed = true
        noteText.drawOver = null
        context.unregisterComponentCallbacks(memory)
        editText.removeTextChangedListener(watcher)
        editText.removeOnLayoutChangeListener(layoutListener)
        Attachments.removePreparingListener(reload)
        try {
            context.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        } catch (e: IllegalArgumentException) {
            // never registered
        }
        shown.values.forEach { it.release() }
        shown.clear()
        held.clear()
    }

    private fun availableWidth() = editText.width - editText.totalPaddingLeft - editText.totalPaddingRight

    // 60% of the window's height, the same whether or not the keyboard is open
    private fun maxPictureHeight() = (context.resources.configuration.screenHeightDp * density * 0.6f).toInt()

    // Puts a span over every whole-line reference in the lines that changed, and takes it off lines
    // that are not one any more. Spans elsewhere move with their text by themselves.
    fun rescan() {
        if (destroyed || changedFrom < 0) {
            return
        }
        val text = editText.text
        val from = WholeLines.lineStart(text, minOf(changedFrom, text.length))
        val to = WholeLines.lineEnd(text, minOf(changedTo, text.length))
        changedFrom = -1
        changedTo = -1
        val wanted = HashMap<Pair<Int, Int>, AttachmentFormat.ReferenceLine>()
        for (line in AttachmentFormat.referenceLines(TextUtils.substring(text, from, to))) {
            wanted[from + line.start to from + line.end] = line
        }
        for (span in text.getSpans(from, to, AttachmentSpan::class.java)) {
            val range = text.getSpanStart(span) to text.getSpanEnd(span)
            // A span this editor did not make goes too: the text keeps its spans when the activity
            // is made again, such as on turning the phone, and the editor that made them let go of
            // their pictures when it was destroyed.
            if (wanted[range]?.key == span.shown.key && shown[span.shown.key] === span.shown) {
                wanted.remove(range)
            } else {
                text.removeSpan(span)
                spansGone = true
            }
        }
        val added = ArrayList<Shown>()
        for ((range, line) in wanted) {
            val key = line.key
            val item = shown.getOrPut(key) {
                // the shape of the first line found, drawn until part 0 is read
                Shown(key, line.shape).also { it.load() }
            }
            text.setSpan(AttachmentSpan(item), range.first, range.second, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            added.add(item)
        }
        if (spansGone) {
            // a line deleted from the note stops its work and lets go of its picture
            spansGone = false
            val left = text.getSpans(0, text.length, AttachmentSpan::class.java).map { it.shown }.toSet()
            shown.values.removeAll { item -> (item !in left).also { if (it) item.release() } }
            held.retainAll(left)
        }
        added.distinct().forEach { it.resize() }
    }

    // After a picture changes size, the lines holding it are laid out again. That moves the text
    // below them, and can leave the view scrolled past the end of the note and blank, such as after
    // turning the phone, when the new pictures are shorter. So the view goes back to where the user
    // scrolled, or to the cursor (NoteEditText.showAgain).
    private fun refresh(item: Shown) {
        if (destroyed) {
            return
        }
        val text = editText.text
        for (span in text.getSpans(0, text.length, AttachmentSpan::class.java)) {
            if (span.shown === item) {
                val start = text.getSpanStart(span)
                val end = text.getSpanEnd(span)
                text.removeSpan(span)
                text.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        // During a layout, such as the first one after turning the phone, Android would keep the
        // cursor's place for the next layout, and jump there once the keyboard opens.
        if (editText.isInLayout) {
            noteText.post { noteText.showAgain() }
        } else {
            noteText.showAgain()
        }
        editText.invalidate()
    }

    // A line's attachment and where its box is, in the text's own vertical coordinates
    private class Placed(val shown: Shown, val start: Int, val top: Int, val bottom: Int)

    // The attachments whose boxes reach into the view, or within `screens` view heights of it
    private fun near(screens: Int): List<Placed> {
        val layout = editText.layout ?: return emptyList()
        val text = editText.text
        if (shown.isEmpty() || editText.height <= 0 || layout.lineCount == 0) {
            return emptyList()
        }
        val range = heldRange(editText.scrollY - editText.totalPaddingTop, editText.height, screens)
        val from = layout.getLineStart(layout.getLineForVertical(maxOf(0, range.first)))
        val to = layout.getLineEnd(layout.getLineForVertical(maxOf(0, range.last)))
        val found = ArrayList<Placed>()
        for (span in text.getSpans(from, to, AttachmentSpan::class.java)) {
            val start = text.getSpanStart(span)
            if (start < 0) {
                continue
            }
            val bottom = layout.getLineBottom(layout.getLineForOffset(start))
            val top = bottom - span.shown.drawable.bounds.height()
            if (reaches(top, bottom, range)) {
                found.add(Placed(span.shown, start, top, bottom))
            }
        }
        return found
    }

    // Only `wanted` keep or get their pictures, the rest let go of theirs
    private fun hold(wanted: Set<Shown>) {
        held.removeAll { item -> (item !in wanted).also { if (it) item.letGo() } }
        held.addAll(wanted)
    }

    // Draws the pictures in view over their lines, and decides which ones stay decoded. In the
    // view's own drawing, not the text's: Android keeps what the text drew for every line it has
    // shown, pictures included, so a picture drawn there would stay in memory after it is let go.
    private fun drawPictures(canvas: Canvas) {
        val placed = near(HELD_SCREENS)
        hold(placed.map { it.shown }.toSet())
        val layout = editText.layout ?: return
        val view = heldRange(editText.scrollY - editText.totalPaddingTop, editText.height, 0)
        canvas.save()
        // as the text is clipped: not over the padding above and below while there is more to scroll to
        val textHeight = editText.height - editText.extendedPaddingTop - editText.extendedPaddingBottom
        val clipTop = if (editText.scrollY == 0) 0 else editText.extendedPaddingTop + editText.scrollY
        val clipBottom = editText.height + editText.scrollY - (if (editText.scrollY >= layout.height - textHeight) 0 else editText.extendedPaddingBottom)
        canvas.clipRect(editText.compoundPaddingLeft + editText.scrollX, clipTop, editText.width - editText.compoundPaddingRight + editText.scrollX, clipBottom)
        for (item in placed) {
            item.shown.want()
            if (!reaches(item.top, item.bottom, view)) {
                continue
            }
            canvas.save()
            canvas.translate(editText.totalPaddingLeft + layout.getPrimaryHorizontal(item.start), (editText.totalPaddingTop + item.top).toFloat())
            item.shown.drawable.drawPicture(canvas)
            canvas.restore()
        }
        canvas.restore()
    }

    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * density
        color = context.getColor(R.color.colorPrimary)
    }

    // A picture covers the selection drawn behind it, so a selected one gets an outline. The view
    // draws it, since the text's own drawing is cached and does not follow the selection.
    private fun outlineSelected(canvas: Canvas) {
        val from = editText.selectionStart
        val to = editText.selectionEnd
        val layout = editText.layout ?: return
        if (from < 0 || from == to) {
            return
        }
        val text = editText.text
        for (span in text.getSpans(minOf(from, to), maxOf(from, to), AttachmentSpan::class.java)) {
            val start = text.getSpanStart(span)
            val picture = span.shown.drawable.picture
            if (start < minOf(from, to) || text.getSpanEnd(span) > maxOf(from, to) || picture.isEmpty) {
                continue
            }
            val top = layout.getLineBottom(layout.getLineForOffset(start)) - span.shown.drawable.bounds.height()
            val inset = outline.strokeWidth / 2
            canvas.save()
            canvas.translate(editText.totalPaddingLeft + layout.getPrimaryHorizontal(start), (editText.totalPaddingTop + top).toFloat())
            canvas.drawRect(picture.left + inset, picture.top + inset, picture.right - inset, picture.bottom - inset, outline)
            canvas.restore()
        }
    }

    private class AttachmentSpan(val shown: Shown) : ImageSpan(shown.drawable, ALIGN_BOTTOM)

    // Whether this device can play the video, from part 0's codecs: format.md asks readers to
    // check before downloading data parts.
    private fun canPlay(header: AttachmentFormat.VideoHeader): Boolean {
        if (!AttachmentFormat.codecsKnown(header.codecs)) {
            return false
        }
        val tokens = header.codecs.split(", ")
        val mime = if (tokens[0].startsWith("hvc1")) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264
        val profileLevel = CodecSpecificDataUtil.getCodecProfileAndLevel(Format.Builder().setSampleMimeType(mime).setCodecs(tokens[0]).build())
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val video = listOf(header.width to header.height, header.height to header.width).any { (width, height) ->
            val format = MediaFormat.createVideoFormat(mime, width, height)
            profileLevel?.let {
                format.setInteger(MediaFormat.KEY_PROFILE, it.first)
                format.setInteger(MediaFormat.KEY_LEVEL, it.second)
            }
            codecs.findDecoderForFormat(format) != null
        }
        val audio = tokens.getOrNull(1)?.let { token ->
            val format = if (token == "opus") MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, 2)
            else MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 2)
            codecs.findDecoderForFormat(format) != null
        } ?: true
        return video && audio
    }

    // What part 0 says about an attachment, kept in place of its bytes
    private class Opened(val shape: AttachmentFormat.Shape, val video: AttachmentFormat.VideoHeader?)

    // One shown attachment per key, kept while the note is open. It reads part 0 once, which also
    // puts it in the cache on disk, and holds its picture only while it is on or near the screen.
    // Decrypted pictures live only in memory.
    private inner class Shown(val key: String, val shape: AttachmentFormat.Shape?) {
        val id = AttachmentFormat.attachmentId(key)
        val drawable = AttachmentDrawable()
        var opened: Opened? = null
        var bitmap: Bitmap? = null
        // on or near the screen, so its picture is decoded and kept, read by the reading threads too
        @Volatile private var wanted = false
        private var decoding = false
        var message: String? = AttachmentMessages.LOADING
        var note: String? = null
        var playable = false
        private var loading = false
        private var released = false
        // asked to load while a load ran, such as a session arriving after it read none
        private var loadAgain = false
        private var decodedWidth = 0
        private val retry = Runnable { load() }

        fun load() {
            if (released) {
                return
            }
            if (loading) {
                loadAgain = true
                return
            }
            loading = true
            Attachments.main.removeCallbacks(retry)
            val width = availableWidth()
            Attachments.readExecutor.execute {
                var loaded: AttachmentRemote.LoadedHead? = null
                var problem: String? = null
                var preparing = false
                var picture: Bitmap? = null
                var decoded = false
                var target = 0
                var canPlay = false
                try {
                    loaded = Attachments.remote.loadHead(key, id)
                    // in the same read while it is near the screen, else when it comes near (want)
                    if (wanted && width > 0) {
                        target = shownWidth(loaded.head, width)
                        picture = decode(loaded, target)
                        decoded = true
                    }
                    (loaded.head as? AttachmentFormat.VideoHead)?.let { canPlay = canPlay(it.header) }
                } catch (e: AttachmentRemote.Problem) {
                    if ((e.kind == AttachmentRemote.Kind.MISSING || e.kind == AttachmentRemote.Kind.UNFINISHED) && Attachments.store.preparingHeld(id)) {
                        // still being made: look again shortly
                        preparing = true
                    } else {
                        // SIGNING_IN shows as loading until the session listeners load it again
                        problem = AttachmentMessages.line(e.kind)
                    }
                } catch (e: Exception) {
                    android.util.Log.e("AttachmentEditor", "Could not show an attachment", e)
                    problem = CANT_SHOW
                }
                Attachments.main.post {
                    loading = false
                    val again = loadAgain
                    loadAgain = false
                    if (released) {
                        picture?.recycle()
                        return@post
                    }
                    if (preparing) {
                        show(PREPARING)
                        Attachments.main.postDelayed(retry, 3000)
                        return@post
                    }
                    if (loaded == null) {
                        show(problem ?: CANT_SHOW)
                        if (again) {
                            load()
                        }
                        return@post
                    }
                    // only what the box and the play button need: the file's bytes go with `loaded`
                    opened = Opened(shapeOf(loaded.head), (loaded.head as? AttachmentFormat.VideoHead)?.header)
                    if (decoded && wanted) {
                        bitmap?.recycle()
                        bitmap = picture
                        decodedWidth = target
                    } else {
                        picture?.recycle()
                    }
                    playable = canPlay
                    message = if (decoded && picture == null) CANT_SHOW else null
                    note = note(loaded.entry)
                    resize()
                    if (again) {
                        // the status may have changed since this load read it
                        refreshNote()
                    }
                }
            }
        }

        private fun shapeOf(head: AttachmentFormat.Head) = when (head) {
            is AttachmentFormat.ImageHead -> AttachmentFormat.Shape(head.header.width, head.header.height)
            is AttachmentFormat.VideoHead -> AttachmentFormat.Shape(head.header.width, head.header.height)
        }

        // how wide the picture is drawn in an editor `width` wide, which is the size it is decoded at
        private fun shownWidth(head: AttachmentFormat.Head, width: Int) =
            fitBox(width, maxPictureHeight(), shape ?: shapeOf(head), density).first

        private fun decode(loaded: AttachmentRemote.LoadedHead, width: Int): Bitmap? = when (val head = loaded.head) {
            is AttachmentFormat.ImageHead -> ImagePrep.decodeForWidth(head.file, head.header, width)
            is AttachmentFormat.VideoHead -> ImagePrep.decodeForWidth(head.poster, head.header.poster, width)
        }

        // On or near the screen: decodes the picture unless it is held at this size already, reading
        // and decrypting part 0 again. Called at every draw, so it has to be cheap when there is
        // nothing to do.
        fun want() {
            wanted = true
            val width = drawable.picture.width()
            if (released || opened == null || message != null || decoding || loading || width <= 0 || (bitmap != null && width <= decodedWidth)) {
                return
            }
            decoding = true
            Attachments.pictureExecutor.execute {
                if (!wanted) {
                    // scrolled past before its turn came, so the ones in view now are not kept waiting
                    Attachments.main.post {
                        decoding = false
                        if (wanted) {
                            // scrolled back meanwhile: the next draw asks again
                            editText.invalidate()
                        }
                    }
                    return@execute
                }
                var picture: Bitmap? = null
                var problem: String? = null
                try {
                    picture = decode(Attachments.remote.loadHead(key, id), width)
                } catch (e: AttachmentRemote.Problem) {
                    // gone from the cache meanwhile, and no way to fetch it now
                    problem = AttachmentMessages.line(e.kind)
                } catch (e: Exception) {
                    android.util.Log.e("AttachmentEditor", "Could not show an attachment", e)
                }
                Attachments.main.post {
                    decoding = false
                    if (released || !wanted) {
                        picture?.recycle()
                        return@post
                    }
                    if (picture == null) {
                        // a picture that only failed to grow stays as it is
                        if (bitmap == null) {
                            show(problem ?: CANT_SHOW)
                        }
                        return@post
                    }
                    bitmap?.recycle()
                    bitmap = picture
                    decodedWidth = width
                    editText.invalidate()
                }
            }
        }

        // No longer near the screen, or Android wants memory back: the picture goes, its space stays
        fun letGo() {
            wanted = false
            bitmap?.recycle()
            bitmap = null
            decodedWidth = 0
        }

        fun show(text: String) {
            message = text
            resize()
        }

        // the note under the picture, from the entry's upload status now
        fun refreshNote() {
            Attachments.readExecutor.execute {
                val next = note(Attachments.store.getEntry(id))
                Attachments.main.post {
                    if (!released && opened != null && next != note) {
                        note = next
                        resize()
                    }
                }
            }
        }

        // sets the box's size for the editor's width. A picture that has to grow for it is decoded
        // again at the next draw (want).
        fun resize() {
            val width = availableWidth().takeIf { it > 0 } ?: return
            drawable.layout(width)
            refresh(this)
        }

        fun release() {
            released = true
            Attachments.main.removeCallbacks(retry)
            letGo()
        }

        // where the play button is, in the drawable's own coordinates, for taps
        val playBounds = RectF()

        inner class AttachmentDrawable : Drawable() {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = density
                color = 0xffbdbdbd.toInt()
                pathEffect = DashPathEffect(floatArrayOf(4 * density, 3 * density), 0f)
            }
            private val messagePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff616161.toInt(); textSize = sp(14f) }
            private val notePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xffb71c1c.toInt(); textSize = sp(13f) }
            private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(166, 0, 0, 0) }
            private val pillText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = sp(14f) }
            private val gap = (4 * density).toInt()

            private var pictureHeight = 0
            private var pictureWidth = 0
            // where the picture is, empty while a message shows instead
            val picture get() = Rect(0, gap, pictureWidth, gap + pictureHeight)
            // the box a message is drawn in
            private var boxWidth = 0
            private var boxHeight = 0
            private var messageLayout: StaticLayout? = null
            // "Loading" in the picture's box while its picture is not held, where it fits on one line
            private var waitingLayout: StaticLayout? = null
            private var noteLayout: StaticLayout? = null
            private var pillLayout: StaticLayout? = null

            private fun textLayout(text: String, paint: TextPaint, width: Int) =
                StaticLayout.Builder.obtain(text, 0, text.length, paint, maxOf(1, width)).setAlignment(Layout.Alignment.ALIGN_NORMAL).build()

            fun layout(width: Int) {
                val loaded = opened
                messageLayout = null
                waitingLayout = null
                noteLayout = null
                pillLayout = null
                pictureWidth = 0
                pictureHeight = 0
                // the line's shape, kept once part 0 is read, else part 0's (design.md, Showing)
                val shown = shape ?: loaded?.shape
                val maxHeight = maxPictureHeight()
                var height: Int
                // the picture's own box as soon as part 0 is read, whether or not the picture is held
                if (message != null || loaded == null) {
                    val padding = (16 * density).toInt()
                    // the box at the attachment's shape, or a fixed height for a line without one,
                    // and never too narrow or short for its message, up to the editor's width
                    val box = shown?.let { fitBox(width, maxHeight, it, density) }
                    val text = message ?: CANT_SHOW
                    val textWidth = Math.ceil(messagePaint.measureText(text).toDouble()).toInt() + padding * 2
                    boxWidth = box?.let { minOf(width, maxOf(it.first, textWidth)) } ?: width
                    messageLayout = textLayout(text, messagePaint, boxWidth - padding * 2)
                    boxHeight = maxOf(box?.second ?: 0, messageLayout!!.height + (20 * density).toInt() * 2)
                    height = boxHeight + gap * 2
                } else {
                    val (w, h) = fitBox(width, maxHeight, shown!!, density)
                    pictureWidth = w
                    pictureHeight = h
                    val padding = (16 * density).toInt()
                    if (pictureWidth > padding * 2) {
                        waitingLayout = textLayout(AttachmentMessages.LOADING, messagePaint, pictureWidth - padding * 2).takeIf { it.lineCount == 1 && it.height <= pictureHeight }
                    }
                    loaded.video?.let { video ->
                        val label = if (playable) "▶ ${formatDuration(video.durationMs)}" else "This video can't play on this device"
                        pillLayout = textLayout(label, pillText, minOf((pillText.measureText(label) + 1).toInt(), (pictureWidth * 0.8).toInt()))
                    }
                    height = pictureHeight + gap * 2
                }
                note?.let {
                    noteLayout = textLayout(it, notePaint, width)
                    height += noteLayout!!.height + gap
                }
                setBounds(0, 0, width, height)
            }

            // The picture and its play button, drawn by the view over the line (drawPictures), with
            // the canvas at this drawable's own origin. While the picture is not held, such as for
            // a moment after a quick swipe, its box says "Loading" as it did before part 0 was read.
            fun drawPicture(canvas: Canvas) {
                if (messageLayout != null) {
                    return
                }
                val alpha = this@AttachmentEditor.alpha
                paint.alpha = alpha
                val y = gap.toFloat()
                val held = bitmap
                if (held == null) {
                    border.alpha = alpha
                    messagePaint.alpha = alpha
                    canvas.drawRoundRect(RectF(density, y, pictureWidth - density, y + pictureHeight), 4 * density, 4 * density, border)
                    waitingLayout?.let {
                        canvas.save()
                        canvas.translate(16 * density, y + (pictureHeight - it.height) / 2f)
                        it.draw(canvas)
                        canvas.restore()
                    }
                    return
                }
                canvas.drawBitmap(held, null, Rect(0, y.toInt(), pictureWidth, y.toInt() + pictureHeight), paint)
                pillLayout?.let { pill ->
                    val padX = 16 * density
                    val padY = 8 * density
                    val pillWidth = pill.width + padX * 2
                    val pillHeight = pill.height + padY * 2
                    val left = (pictureWidth - pillWidth) / 2
                    val top = y + (pictureHeight - pillHeight) / 2
                    playBounds.set(left, top, left + pillWidth, top + pillHeight)
                    pillPaint.alpha = alpha * 166 / 255
                    pillText.alpha = alpha
                    canvas.drawRoundRect(playBounds, pillHeight / 2, pillHeight / 2, pillPaint)
                    canvas.save()
                    canvas.translate(left + padX, top + padY)
                    pill.draw(canvas)
                    canvas.restore()
                }
            }

            // The text's part: the message box, and the note under the picture
            override fun draw(canvas: Canvas) {
                // the editor's privacy strength, not this drawable's own alpha
                val alpha = this@AttachmentEditor.alpha
                messagePaint.alpha = alpha
                notePaint.alpha = alpha
                var y = gap.toFloat()
                val text = messageLayout
                if (text != null) {
                    border.alpha = alpha
                    canvas.drawRoundRect(RectF(density, y, boxWidth - density, y + boxHeight), 4 * density, 4 * density, border)
                    canvas.save()
                    // in the middle of a box drawn at the attachment's shape
                    canvas.translate(16 * density, y + (boxHeight - text.height) / 2f)
                    text.draw(canvas)
                    canvas.restore()
                    y += boxHeight
                } else {
                    y += pictureHeight
                }
                noteLayout?.let {
                    canvas.save()
                    canvas.translate(0f, y + gap)
                    it.draw(canvas)
                    canvas.restore()
                }
            }

            override fun setAlpha(alpha: Int) {}
            override fun setColorFilter(colorFilter: ColorFilter?) {}
            @Deprecated("Deprecated in Drawable")
            override fun getOpacity() = PixelFormat.TRANSLUCENT
        }
    }

    // A tap on a video's play button plays it. Every other tap places the cursor, as on any text.
    private inner class TapListener : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var downAt = 0L

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downAt = event.eventTime
                }
                MotionEvent.ACTION_UP -> {
                    val slop = 12 * density
                    // shorter than a long press, which would have selected a word already
                    if (Math.abs(event.x - downX) < slop && Math.abs(event.y - downY) < slop && event.eventTime - downAt < ViewConfiguration.getLongPressTimeout()) {
                        val target = videoAt(event.x, event.y) ?: return false
                        // the text view had the down: cancel its gesture, or its long press still fires
                        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                        view.onTouchEvent(cancel)
                        cancel.recycle()
                        openVideo(target.key)
                        return true
                    }
                }
            }
            return false
        }

        private fun videoAt(x: Float, y: Float): Shown? {
            val layout = editText.layout ?: return null
            val text = editText.text
            val contentX = x - editText.totalPaddingLeft + editText.scrollX
            val contentY = y - editText.totalPaddingTop + editText.scrollY
            val offset = editText.getOffsetForPosition(x, y)
            for (span in text.getSpans(maxOf(0, offset - 1), minOf(text.length, offset + 1), AttachmentSpan::class.java)) {
                val item = span.shown
                if (item.opened?.video == null || !item.playable) {
                    continue
                }
                val line = layout.getLineForOffset(text.getSpanStart(span))
                val bottom = layout.getLineBottom(line)
                val top = bottom - item.drawable.bounds.height()
                val left = layout.getPrimaryHorizontal(text.getSpanStart(span))
                if (item.playBounds.contains(contentX - left, contentY - top)) {
                    return item
                }
            }
            return null
        }
    }
}
