package com.flawiddsouza.writer.attachments

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

// What the video player says (VideoPlayerActivity), from the reason AttachmentDataSource carries
// inside the player's error.
class PlayProblemTest {
    // as the player hands it over: its own exception, around the IOException the DataSource threw
    private fun playerError(kind: AttachmentRemote.Kind) =
        RuntimeException("Source error", IOException("Part 3: $kind", AttachmentRemote.Problem(kind)))

    @Test
    fun aPartTheServerDoesNotHaveMidPlayIsNotOnTheServer() {
        assertEquals("Not on the server yet", playProblem(playerError(AttachmentRemote.Kind.MISSING)))
    }

    @Test
    fun saysWhyEachKindOfPartCouldNotBeRead() {
        assertEquals("Connect to play video", playProblem(playerError(AttachmentRemote.Kind.OFFLINE)))
        assertEquals("Log in to load", playProblem(playerError(AttachmentRemote.Kind.SIGNED_OUT)))
        // the server refused the token and a sign in is on its way: the player tries again after it
        assertEquals("Loading", playProblem(playerError(AttachmentRemote.Kind.SIGNING_IN)))
        assertEquals("Video can't be played", playProblem(playerError(AttachmentRemote.Kind.BROKEN)))
        // before playing, part 0 failing to load is the Problem itself
        assertEquals("Not on the server yet", playProblem(AttachmentRemote.Problem(AttachmentRemote.Kind.MISSING)))
    }

    @Test
    fun anErrorWithoutAReasonCannotBePlayed() {
        assertEquals("Video can't be played", playProblem(IllegalStateException("decoder failed")))
        assertEquals("Video can't be played", playProblem(null))
    }
}
