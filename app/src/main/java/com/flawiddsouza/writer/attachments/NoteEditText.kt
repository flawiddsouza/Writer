package com.flawiddsouza.writer.attachments

import android.content.Context
import android.graphics.Canvas
import android.text.Editable
import android.text.Selection
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText

// The note's text field. It keeps image lines whole (WholeLines): Backspace beside an image first
// selects it, and typing beside one goes on a line of its own.
class NoteEditText(context: Context, attrs: AttributeSet? = null) : AppCompatEditText(context, attrs) {
    // draws over the text, in the text's own coordinates, for the outline of a selected image
    var drawOver: ((Canvas) -> Unit)? = null

    // Undo and redo bring back text that was whole already, and have to bring it back exactly
    private var undoing = false
    private var fixing = false

    init {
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
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_FORWARD_DEL) && selectInstead(keyCode == KeyEvent.KEYCODE_FORWARD_DEL)) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // A selection a keyboard app just collapsed to one of its ends, as start to end. AOSP LatinIME
    // deletes a selection that way: it moves the cursor to the selection's end, then deletes as many
    // characters before it (InputLogic.handleBackspaceEvent). Without this, the delete would select
    // the image again, and it could never be deleted.
    private var collapsed: Pair<Int, Int>? = null

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        drawOver?.invoke(canvas)
    }
}
