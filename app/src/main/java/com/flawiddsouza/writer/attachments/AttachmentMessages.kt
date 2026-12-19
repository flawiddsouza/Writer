package com.flawiddsouza.writer.attachments

import com.flawiddsouza.writer.attachments.AttachmentRemote.Kind

// What an attachment's line in the editor and the video player say when it cannot be shown or
// played, in design.md's words (Showing). Quick Note's Web-UI/src/attachments/widget.js has the
// same messages.
object AttachmentMessages {
    // the line while it loads, and while a sign in is on its way
    const val LOADING = "Loading"
    const val CANT_SHOW = "Can't be shown"
    const val CANT_PLAY = "Video can't be played"

    // what a line says in place of its picture
    fun line(kind: Kind): String = when (kind) {
        Kind.OFFLINE -> "Connect to load"
        Kind.SIGNING_IN -> LOADING
        Kind.SIGNED_OUT -> "Log in to load"
        Kind.MISSING -> "Not on the server yet"
        Kind.UNFINISHED -> "This attachment wasn't finished. Attach it again."
        Kind.UNCONVERTIBLE -> "Not attached: this video can't be converted on this device"
        Kind.BROKEN -> CANT_SHOW
    }

    // Byte counts in one unit, so they compare at a glance: the largest unit in which the smallest
    // of them is at least 1, with powers of 1024, as the server's account limits are set. One
    // decimal below 10.
    fun sizes(vararg bytes: Long): List<String> {
        val units = listOf("bytes", "KB", "MB", "GB", "TB")
        val smallest = bytes.filter { it > 0 }.minOrNull() ?: 0
        var unit = 0
        while (unit < units.size - 1 && smallest >= 1024.0 * Math.pow(1024.0, unit.toDouble())) {
            unit++
        }
        val divisor = Math.pow(1024.0, unit.toDouble())
        return bytes.map { value ->
            val amount = value / divisor
            val text = if (unit > 0 && amount < 10) String.format(java.util.Locale.ROOT, "%.1f", amount).removeSuffix(".0")
            else Math.round(amount).toString()
            "$text ${units[unit]}"
        }
    }

    // The note under an attachment the account's limit refused: its size and the limit, when the
    // server said it (0 when not).
    fun tooLarge(size: Long, limit: Long): String {
        val (attachment, allowed) = sizes(size, limit)
        return "Too large for this account's storage: $attachment" + if (limit > 0) ", the limit is $allowed" else ""
    }

    // The Sync screen's line about attachments not on the server yet, null when there are none.
    // Once the server refused any, they are "not uploaded", as each says why under its picture.
    // Quick Note's Web-UI/src/unsynced.js, uploadStatus.
    fun uploads(waiting: Int, refused: Int): String? {
        val all = waiting + refused
        if (all == 0) {
            return null
        }
        return (if (all == 1) "1 attachment" else "$all attachments") + if (refused > 0) " not uploaded" else " waiting to upload"
    }

    // What the player says when the video stops or never starts. Any error without a reason,
    // such as an MP4 the player cannot decode, is "Video can't be played".
    fun player(kind: Kind?): String = when (kind) {
        Kind.OFFLINE -> "Connect to play video"
        Kind.SIGNING_IN -> LOADING
        Kind.SIGNED_OUT, Kind.MISSING, Kind.UNFINISHED -> line(kind)
        // a video that did not convert has no play button, so it never gets here
        Kind.UNCONVERTIBLE, Kind.BROKEN, null -> CANT_PLAY
    }
}
