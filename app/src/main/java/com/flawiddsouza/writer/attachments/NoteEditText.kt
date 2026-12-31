package com.flawiddsouza.writer.attachments

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import android.text.Editable
import android.text.Layout
import android.text.Selection
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.AbsSavedState
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText
import kotlin.math.abs
import kotlin.math.roundToInt

// The note's text field. It keeps image lines whole (WholeLines): Backspace beside an image first
// selects it, and typing beside one goes on a line of its own. Scrolling it moves only the page.
class NoteEditText(context: Context, attrs: AttributeSet? = null) : AppCompatEditText(context, attrs) {
    private companion object {
        // a fifth of what Android's message for a stopped screen's state holds (onSaveInstanceState)
        const val UNDO_HISTORY_BYTES = 100_000

        val MOVES_CURSOR = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
        )
    }

    // draws over the text, in the view's own drawing: the pictures, and the outline of a selected one
    var drawOver: ((Canvas) -> Unit)? = null

    // Undo and redo bring back text that was whole already, and have to bring it back exactly
    private var undoing = false
    private var fixing = false

    init {
        // AppCompat gives its text fields a buffer of its own, for emoji this phone's font lacks. Once
        // its emoji font is loaded, that buffer reports the whole text as changed for each letter
        // typed, and Android lays all of it out and draws it again. Android's own buffer reports only
        // what changed, and AppCompat handles the emoji in it the same.
        setEditableFactory(Editable.Factory.getInstance())
        addTextChangedListener(object : TextWatcher {
            private var breaks: WholeLines.Breaks? = null
            // the lines the change touches, with the character on each side, never the whole note
            private var lines = ""
            private var linesAt = 0
            private var removedTo = 0

            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {
                if (fixing) {
                    return
                }
                var from = start
                while (from > 0 && s[from - 1] != '\n' && s[from - 1] != '\r') from--
                var to = start + count
                while (to < s.length && s[to] != '\n' && s[to] != '\r') to++
                linesAt = maxOf(0, from - 1)
                lines = s.subSequence(linesAt, minOf(s.length, to + 1)).toString()
                removedTo = start + count
            }

            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
                if (fixing) {
                    return
                }
                breaks = if (undoing) null else WholeLines.breaks(lines, start - linesAt, removedTo - linesAt, s.subSequence(start, start + count))
                changedFrom = start
                changedTo = start + count
            }

            private var changedFrom = 0
            private var changedTo = 0

            // Android joins what a text watcher changes to the edit that set it off, so one undo
            // takes back both
            override fun afterTextChanged(s: Editable) {
                val found = breaks ?: return
                if (fixing || (!found.ahead && !found.behind)) {
                    return
                }
                breaks = null
                fixing = true
                try {
                    if (found.behind) {
                        // the cursor stays with the typed text, ahead of the break
                        val start = Selection.getSelectionStart(s)
                        val end = Selection.getSelectionEnd(s)
                        s.insert(changedTo, "\n")
                        if (start in 0..changedTo && end in 0..changedTo) {
                            Selection.setSelection(s, start, end)
                        }
                    }
                    if (found.ahead) {
                        s.insert(changedFrom, "\n")
                    }
                } finally {
                    fixing = false
                }
            }
        })
    }

    // true when Backspace or Delete selected something instead
    private fun selectInstead(forward: Boolean): Boolean {
        val text = text ?: return false
        if (!isEnabled || selectionStart < 0 || selectionStart != selectionEnd) {
            return false
        }
        val (start, end) = WholeLines.insteadOfDeleting(text, selectionStart, forward) ?: return false
        setSelection(start, end)
        // the page stays at the side of the image the cursor was on
        edge = if (forward) Edge.TOP else Edge.BOTTOM
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_FORWARD_DEL) && selectInstead(keyCode == KeyEvent.KEYCODE_FORWARD_DEL)) {
            return true
        }
        val done = super.onKeyDown(keyCode, event)
        if (place != null && keyCode in MOVES_CURSOR) {
            // a key that moves the cursor shows it, also where it can move no further
            place = null
            bringPointIntoView(selectionEnd)
        }
        return done
    }

    // A selection a keyboard app just collapsed to one of its ends, as start to end. AOSP LatinIME
    // deletes a selection that way: it moves the cursor to the selection's end, then deletes as many
    // characters before it (InputLogic.handleBackspaceEvent). Without this, the delete would select
    // the image again, and it could never be deleted.
    private var collapsed: Pair<Int, Int>? = null

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        followSelection(selStart, selEnd)
        collapsed?.let { if (selStart != selEnd || (selStart != it.first && selStart != it.second)) collapsed = null }
    }

    // Whether a keyboard app's delete takes exactly the selection it just collapsed, counted in
    // characters, or in code points for deleteSurroundingTextInCodePoints.
    private fun deletesCollapsed(before: Int, after: Int, inCodePoints: Boolean): Boolean {
        val (from, to) = collapsed ?: return false
        collapsed = null
        val text = text ?: return false
        if (selectionStart != selectionEnd || to > text.length) {
            return false
        }
        val length = if (inCodePoints) Character.codePointCount(text, from, to) else to - from
        return (selectionStart == to && before == length && after == 0) || (selectionStart == from && before == 0 && after == length)
    }

    // a keyboard app deletes either with a key or with these
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val connection = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(connection, false) {
            private fun selects(before: Int, after: Int, inCodePoints: Boolean): Boolean {
                if (deletesCollapsed(before, after, inCodePoints)) {
                    return false
                }
                return (before > 0 && after == 0 && selectInstead(false)) || (before == 0 && after > 0 && selectInstead(true))
            }

            override fun setSelection(start: Int, end: Int): Boolean {
                val from = selectionStart
                val to = selectionEnd
                val done = super.setSelection(start, end)
                collapsed = if (done && from in 0 until to && start == end && (start == from || start == to)) from to to else null
                return done
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int) =
                selects(beforeLength, afterLength, false) || super.deleteSurroundingText(beforeLength, afterLength)

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int) =
                selects(beforeLength, afterLength, true) || super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)

            // anything else the keyboard app does in between means the delete is not that one
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                collapsed = null
                return super.commitText(text, newCursorPosition)
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                collapsed = null
                return super.setComposingText(text, newCursorPosition)
            }

            override fun sendKeyEvent(event: KeyEvent?): Boolean {
                collapsed = null
                return super.sendKeyEvent(event)
            }
        }
    }

    override fun onTextContextMenuItem(id: Int): Boolean {
        undoing = id == android.R.id.undo || id == android.R.id.redo
        try {
            return super.onTextContextMenuItem(id)
        } finally {
            undoing = false
        }
    }

    // ---------- scrolling
    //
    // Android's text field never lets its cursor out of sight. When a finger lifts after a scroll
    // that took the cursor out of view, it moves the cursor to a line in view
    // (moveCursorToVisibleOffset), then scrolls to bring that line clear of both edges, by half its
    // height or a quarter of the view, whichever is less (bringPointIntoView, before the next frame).
    // A picture is one line, and for one about half as tall as the view or taller that always ends at
    // the same spot, so the page jumped there. Here a scroll leaves the cursor where it is, also out
    // of sight, and the page stays where the scroll left it until the cursor moves, the text changes
    // or the note is tapped.

    // Where the user scrolled to: the line at the top of the view, by an offset in it, and how much
    // of its height is above the view, so it holds when the text is laid out again at another size.
    // Null while the page follows the cursor, as Android has it.
    private class Place(val offset: Int, val above: Float)

    private var place: Place? = null
    // bringPointIntoView is scrolling, not the user
    private var bringing = false
    // a finger is on the note itself, not on a handle, which is a window of its own
    private var fingerDown = false
    // The finger that is down selects, such as after a long press. One on blank space only puts the
    // cursor there, and scrolls on from it.
    private var selecting = false
    // how far down the text the finger was that put the cursor or selection there, null when none did
    private var tapped: Int? = null
    // Which edge of a picture too tall for the view to show: the one the cursor or a dragged end of
    // the selection is heading for, since a handle reaches only lines in view. Null when it was not
    // moved there from another line, such as after a tap or an edit.
    private enum class Edge { TOP, BOTTOM }
    private var edge: Edge? = null
    // the text changed since the page last showed the cursor, so where that was says nothing
    private var edited = false
    // Android swapped the selection's ends, so the one the finger moved is now the start
    private var swapped = false
    // the cursor or the end of the selection Android last showed, -1 before it shows the new one
    private var brought = -1
    private var lastStart = 0
    private var lastEnd = 0
    private var downX = 0f
    private var downY = 0f
    private var fingerY = 0f
    private var swiped = false

    private fun underFinger() = fingerY.roundToInt() - totalPaddingTop + scrollY

    private fun placeAt(y: Int, layout: Layout): Place {
        val line = layout.getLineForVertical(y)
        val height = maxOf(1, layout.getLineBottom(line) - layout.getLineTop(line))
        return Place(layout.getLineStart(line), (y - layout.getLineTop(line)).toFloat() / height)
    }

    private fun followSelection(start: Int, end: Int) {
        if (start != end && start == lastEnd && end == lastStart) {
            // A finger that selected upwards lifts, and Android swaps the ends
            swapped = true
            lastStart = start
            lastEnd = end
            return
        }
        place = null
        swapped = false
        if (fingerDown) {
            tapped = underFinger()
            edge = null
        } else if (!edited && !(start == 0 && end == lastEnd && end == length())) {
            // not Select all, which moves only the start when the cursor was at the end
            layout?.let {
                val (from, to) = if (end != lastEnd) lastEnd to end else lastStart to start
                val lineFrom = it.getLineForOffset(from.coerceIn(0, length()))
                val lineTo = it.getLineForOffset(to.coerceIn(0, length()))
                if (lineTo != lineFrom) {
                    tapped = null
                    edge = if (lineTo < lineFrom) Edge.TOP else Edge.BOTTOM
                }
            }
        }
        selecting = fingerDown && start != end
        brought = -1
        lastStart = start
        lastEnd = end
    }

    override fun moveCursorToVisibleOffset() = false

    // The focus coming to the note after a swipe, such as by the title's Next, shows the cursor where
    // it was. After a swipe on a note without the focus, Android would put it where the finger went
    // down.
    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        val start = selectionStart
        val end = selectionEnd
        val restored = if (layout == null) place else null
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        if (restored != null && selectionStart == start && selectionEnd == end) {
            // Android gives a screen made again its focus before it is laid out, and moves the cursor
            // to the end of the text and back for it, which is not the user leaving the place
            place = restored
        }
        if (focused && swiped && start >= 0 && end >= 0) {
            setSelection(start, end)
            edge = null
            place = null
            bringPointIntoView(end)
        }
    }

    override fun onScrollChanged(left: Int, top: Int, oldLeft: Int, oldTop: Int) {
        super.onScrollChanged(left, top, oldLeft, oldTop)
        val layout = layout
        if (!bringing && top != oldTop && layout != null) {
            place = placeAt(top, layout)
            tapped = null
        }
    }

    override fun onTextChanged(text: CharSequence?, start: Int, lengthBefore: Int, lengthAfter: Int) {
        super.onTextChanged(text, start, lengthBefore, lengthAfter)
        place = null
        tapped = null
        edge = null
        swapped = false
        edited = true
    }

    // For when the lines change height: the page goes back to where the user scrolled, or to what it
    // showed, which is the start of a selection whose start handle was dragged.
    fun showAgain() {
        bringPointIntoView(if (brought in 0..length()) brought else selectionEnd)
    }

    // Android calls this to show the cursor, also after every new layout, such as the keyboard
    // opening or closing
    override fun bringPointIntoView(offset: Int, requestRectWithoutFocus: Boolean): Boolean {
        val layout = layout
        if (isLayoutRequested || layout == null) {
            // Android calls again once it is laid out
            return super.bringPointIntoView(offset, requestRectWithoutFocus)
        }
        brought = offset
        edited = false
        bringing = true
        try {
            val view = height - totalPaddingTop - totalPaddingBottom
            place?.let {
                val line = layout.getLineForOffset(minOf(it.offset, length()))
                val top = layout.getLineTop(line)
                val tall = layout.getLineBottom(line) - top
                return scrollWithin(top + minOf((it.above * tall).roundToInt(), tall - 1), view)
            }
            val shown = if (swapped) selectionStart else offset
            val line = layout.getLineForOffset(minOf(shown, length()))
            val top = layout.getLineTop(line)
            val bottom = layout.getLineBottom(line)
            // the line above or below a picture, or part of it in a low view
            val beyond = minOf(lineHeight, view / 4)
            val spot = tapped
            // A finger on a picture, or selecting beside one, is where the user looks, whichever line
            // Android puts the end of the selection on. The page shows it, such as above the keyboard
            // a tap opens.
            if (view > 0 && spot != null && (isPicture(line) || isPicture(layout.getLineForVertical(spot)))) {
                return scrollWithin(scrollY.coerceIn(spot + beyond - view, spot - beyond), view)
            }
            // a line of text goes Android's way, and one holding a picture moves the page only when
            // too little of it shows
            if (view > 0 && isPicture(line)) {
                // a cursor nothing moved there shows its own side of the picture
                val side = edge ?: when {
                    selectionStart != selectionEnd -> null
                    shown <= layout.getLineStart(line) -> Edge.TOP
                    else -> Edge.BOTTOM
                }
                val (from, to) = when {
                    bottom - top + 2 * beyond <= view -> bottom + beyond - view to top - beyond
                    side == Edge.TOP -> top - view / 2 to top - beyond
                    side == Edge.BOTTOM -> bottom + beyond - view to bottom - view / 2
                    else -> top - view / 2 to bottom - view / 2
                }
                return scrollWithin(scrollY.coerceIn(from, to), view)
            }
            return super.bringPointIntoView(shown, requestRectWithoutFocus)
        } finally {
            bringing = false
        }
    }

    private fun isPicture(line: Int) = layout.getLineBottom(line) - layout.getLineTop(line) > 2 * lineHeight

    // scrolls to `y`, never past the end of the text
    private fun scrollWithin(y: Int, view: Int): Boolean {
        val to = y.coerceIn(0, maxOf(0, layout.height - view))
        if (to == scrollY) {
            return false
        }
        scrollTo(scrollX, to)
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        fingerY = event.y
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val moved = abs(event.x - downX) >= slop || abs(event.y - downY) >= slop
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                fingerDown = true
                selecting = false
                swiped = false
                downX = event.x
                downY = event.y
            }
            // a mouse selects text by dragging instead
            MotionEvent.ACTION_MOVE -> if (moved && !swiped && !event.isFromSource(InputDevice.SOURCE_MOUSE)) {
                notATap()
            }
            MotionEvent.ACTION_POINTER_DOWN -> notATap()
            // a tap shows the cursor above the keyboard it opens, also when the cursor was there already
            MotionEvent.ACTION_UP -> if (!swiped) {
                place = null
                tapped = underFinger()
                edge = null
            }
        }
        val done = super.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_MOVE && moved && selecting) {
            // On a picture the selection stays on its line, so nothing changes that would move the
            // page. Near the view's edge the page scrolls on under the finger.
            place = null
            tapped = underFinger()
            bringPointIntoView(selectionEnd)
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            fingerDown = false
        }
        return done
    }

    // A long press on blank space puts the cursor there, and Android gives the note the focus once the
    // finger lifts, unless it moved (notATap). So the press gives it, as it does on a word.
    override fun performLongClick(): Boolean {
        val done = super.performLongClick()
        if (done) {
            requestFocus()
        }
        return done
    }

    // Android takes a swipe that has nowhere to scroll, such as at the top of the note, for a tap, and
    // puts the cursor where the finger lifts. It also gives a note without the focus the focus.
    private fun notATap() {
        swiped = true
        cancelLongPress()
        isPressed = false
    }

    // The note's text is not part of this field's saved state. Android carries a stopped screen's
    // state in one message of about half a megabyte at most, for everything on the screen, and ends
    // the app when it is larger. Whoever shows the note keeps the text and puts it back before
    // Android restores the field (EditorActivity, NoteDrafts).
    override fun getFreezesText() = false

    // Whether the undo history is saved however long it is, for a state that stays inside Writer
    var keepsLongHistory = false

    // the place outlives turning the phone and switching the dark theme, as the cursor does
    override fun onSaveInstanceState(): Parcelable = Bundle().apply {
        // Without the text, Android's part is the cursor and the undo history, which holds every
        // piece of text typed, pasted or deleted since the note was opened. A history that would
        // take a large share of the message above stays behind, and only the cursor is kept.
        putInt("textHash", hashOfText())
        val text = super.onSaveInstanceState()
        if (keepsLongHistory || parcelSize(text) <= UNDO_HISTORY_BYTES) {
            putParcelable("text", text)
        } else {
            putInt("selectionStart", selectionStart)
            putInt("selectionEnd", selectionEnd)
        }
        place?.let {
            putInt("placeOffset", it.offset)
            putFloat("placeAbove", it.above)
        }
    }

    override fun onRestoreInstanceState(state: Parcelable?) {
        if (state !is Bundle) {
            return super.onRestoreInstanceState(state)
        }
        if (state.getInt("textHash") != hashOfText()) {
            // Not the text this state was saved with, such as when its draft was deleted or could
            // not be written. The cursor, the place and above all the undo history belong to that
            // other text, where an undo would change this one at the wrong spot.
            return super.onRestoreInstanceState(AbsSavedState.EMPTY_STATE)
        }
        val text = state.getParcelable("text", Parcelable::class.java)
        if (text != null) {
            super.onRestoreInstanceState(text)
        } else {
            super.onRestoreInstanceState(AbsSavedState.EMPTY_STATE)
            val start = state.getInt("selectionStart", -1)
            val end = state.getInt("selectionEnd", -1)
            if (start in 0..length() && end in 0..length()) {
                setSelection(start, end)
            }
        }
        if (state.containsKey("placeOffset")) {
            place = Place(state.getInt("placeOffset"), state.getFloat("placeAbove"))
        }
    }

    private fun hashOfText() = text.toString().hashCode()

    private fun parcelSize(state: Parcelable?): Int {
        val parcel = Parcel.obtain()
        try {
            parcel.writeParcelable(state, 0)
            return parcel.dataSize()
        } finally {
            parcel.recycle()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        drawOver?.invoke(canvas)
    }
}
