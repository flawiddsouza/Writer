package com.flawiddsouza.writer.attachments

import org.junit.Assert.assertEquals
import org.junit.Test

// What the editor and the share target say about files that were not attached: each problem in
// its own words, never "This file can't be read here" for a file that was read.
class AttachProblemsTest {
    private val mb = 1L shl 20

    @Test
    fun theEditorSaysWhatHappenedToEachFile() {
        val results = listOf(
            Attach.Result.Line("![a](att:x)", "id"),
            Attach.Result.CantRead("doc.pdf"),
            Attach.Result.NoSpace("big.mp4", video = true, needed = 900 * mb, free = 300 * mb),
            Attach.Result.NoSpace("photo.jpg", video = false, needed = 5 * mb, free = 3 * mb),
            Attach.Result.Failed("odd.png"),
        )
        assertEquals(listOf(
            "This file can't be read here" to "doc.pdf",
            "Not enough space to attach this video" to "big.mp4 needs 900 MB of space and 300 MB is free.",
            "Not enough space to attach this image" to "photo.jpg needs 5 MB of space and 3 MB is free.",
            "Not attached" to "Something went wrong while attaching odd.png. Try again.",
        ), AttachProblems.dialogs(results))
    }

    // the space needed and free, in one unit, so they compare at a glance
    @Test
    fun noSpaceGivesWhatIsNeededAndFreeInOneUnit() {
        assertEquals("clip.mp4 needs 3072 MB of space and 300 MB is free.",
            Attach.Result.NoSpace("clip.mp4", video = true, needed = 3L shl 30, free = 300 * mb).detail)
        // a copy that filled the disk does not know what it needed
        assertEquals("clip.mp4: 12 KB of space is free.", Attach.Result.NoSpace("clip.mp4", video = true, needed = 0, free = 12 * 1024).detail)
    }

    // picked while Writer could attach, and it no longer can once the picker closes
    @Test
    fun theEditorSaysWhenWriterCanNoLongerAttach() {
        assertEquals(
            "Not attached" to "Writer can't attach files now. Sign in to an encrypted Quick Note account with attachments to add images and videos.",
            AttachProblems.cantAttachNow(switchedOff = false, names = listOf("24.jpg")),
        )
    }

    // signed in to an encrypted account whose attachments the operator switched off: said in
    // Quick Note's words (Web-UI/src/attachments/attach.js attachMessages), never "Sign in"
    @Test
    fun theEditorSaysWhenAttachmentsAreOffForTheAccount() {
        assertEquals(
            "Not attached" to "Attachments are off for this account. Not attached: beach.jpg, clip.mp4.",
            AttachProblems.cantAttachNow(switchedOff = true, names = listOf("beach.jpg", "clip.mp4")),
        )
    }

    @Test
    fun theShareTargetSaysWhatHappenedToEachFile() {
        assertEquals(null, AttachProblems.shareLine(Attach.Result.Line("![a](att:x)", "id")))
        assertEquals("This file can't be read here: doc.pdf", AttachProblems.shareLine(Attach.Result.CantRead("doc.pdf")))
        assertEquals("Not enough space to attach this video. big.mp4 needs 900 MB of space and 300 MB is free.",
            AttachProblems.shareLine(Attach.Result.NoSpace("big.mp4", video = true, needed = 900 * mb, free = 300 * mb)))
        assertEquals("Something went wrong, so this wasn't added. Share it again: odd.png", AttachProblems.shareLine(Attach.Result.Failed("odd.png")))
    }

    // the note under an attachment the account's limit refused: its size and the limit the
    // server gave, in one unit
    @Test
    fun tooLargeGivesTheSizeAndTheLimit() {
        assertEquals("Too large for this account's storage: 5.1 MB, the limit is 1 MB", AttachmentMessages.tooLarge(5_400_000, mb))
        assertEquals("Too large for this account's storage: 2048 MB, the limit is 500 MB", AttachmentMessages.tooLarge(2L shl 30, 500 * mb))
        // no limit known
        assertEquals("Too large for this account's storage: 5.1 MB", AttachmentMessages.tooLarge(5_400_000, 0))
    }

    @Test
    fun theSyncScreenSaysWhatHasNotUploaded() {
        assertEquals(null, AttachmentMessages.uploads(0, 0))
        assertEquals("2 attachments waiting to upload", AttachmentMessages.uploads(2, 0))
        assertEquals("1 attachment not uploaded", AttachmentMessages.uploads(0, 1))
        // once any was refused, none of them is said to be waiting
        assertEquals("4 attachments not uploaded", AttachmentMessages.uploads(1, 3))
    }
}
