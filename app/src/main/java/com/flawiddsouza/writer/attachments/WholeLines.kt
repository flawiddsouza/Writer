package com.flawiddsouza.writer.attachments

// Keeps every image line whole while the user types and deletes around it. A line is drawn as its
// image only when it holds nothing else, so text joined to it would hide the image and show its
// key. Quick Note's Web-UI/src/attachments/whole-lines.js holds the same rules. Nothing here
// touches Android, so the JVM tests run all of it.
object WholeLines {
    private fun isBreak(char: Char) = char == '\n' || char == '\r'

    private fun lineStart(text: CharSequence, at: Int): Int {
        var start = at
        while (start > 0 && !isBreak(text[start - 1])) start--
        return start
    }

    private fun lineEnd(text: CharSequence, at: Int): Int {
        var end = at
        while (end < text.length && !isBreak(text[end])) end++
        return end
    }

    private fun isImage(text: CharSequence, start: Int, end: Int) = AttachmentFormat.lineKey(text.subSequence(start, end)) != null

    // What Backspace, or Delete with `forward`, selects instead of deleting with the cursor at
    // `at`: the image it would reach, or only the cursor on the far side of the line break when
    // the image is behind it. Null when it may delete.
    fun insteadOfDeleting(text: CharSequence, at: Int, forward: Boolean): Pair<Int, Int>? {
        val start = lineStart(text, at)
        val end = lineEnd(text, at)
        val here = isImage(text, start, end)
        if (if (forward) at < end else at > start) {
            return if (here) start to end else null
        }
        if (if (forward) end == text.length else start == 0) {
            return null
        }
        // the far side of the line break, which is two characters in a CRLF
        val crlf = if (forward) text[end] == '\r' && end + 1 < text.length && text[end + 1] == '\n'
        else text[start - 1] == '\n' && start > 1 && text[start - 2] == '\r'
        val far = if (forward) end + (if (crlf) 2 else 1) else start - (if (crlf) 2 else 1)
        val farStart = lineStart(text, far)
        val farEnd = lineEnd(text, far)
        if (start == end || farStart == farEnd) {
            return null // an empty line goes, and the image stays whole
        }
        return when {
            isImage(text, farStart, farEnd) -> farStart to farEnd
            here -> far to far
            else -> null
        }
    }

    // Whether a line break has to go in ahead of `inserted` or behind it when it replaces
    // `start`..`end` of `text`, so the image lines at its edges stay whole, and so do image lines
    // in it, such as a copied image pasted into a sentence.
    class Breaks(val ahead: Boolean, val behind: Boolean)

    fun breaks(text: CharSequence, start: Int, end: Int, inserted: CharSequence): Breaks {
        val firstEnd = lineEnd(inserted, 0)
        val lastStart = lineStart(inserted, inserted.length)
        val from = lineStart(text, start)
        val to = lineEnd(text, end)
        val next = if (inserted.isNotEmpty()) inserted[0] else text.getOrNull(end)
        val ahead = start > from && next != null && !isBreak(next) &&
            ((lineEnd(text, start) == start && isImage(text, from, start)) || isImage(inserted, 0, firstEnd))
        val previous = if (inserted.isNotEmpty()) inserted.last() else if (ahead) '\n' else text.getOrNull(start - 1)
        val behind = end < to && previous != null && !isBreak(previous) &&
            ((lineStart(text, end) == end && isImage(text, end, to)) || isImage(inserted, lastStart, inserted.length))
        return Breaks(ahead, behind)
    }
}
