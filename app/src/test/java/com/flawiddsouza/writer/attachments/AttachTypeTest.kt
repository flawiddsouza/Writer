package com.flawiddsouza.writer.attachments

import org.junit.Assert.assertEquals
import org.junit.Test

// Which type a picked or shared file is attached as (Attach.describe): the provider's, unless it
// names none, then the one the share named.
class AttachTypeTest {
    @Test
    fun theProvidersTypeWins() {
        assertEquals("image/png", Attach.typeOf("image/png", "video/*"))
        assertEquals("application/pdf", Attach.typeOf("application/pdf", "image/*"))
    }

    @Test
    fun aProviderWithoutATypeTakesTheSharesType() {
        assertEquals("image/jpeg", Attach.typeOf(null, "image/jpeg"))
        assertEquals("video/*", Attach.typeOf("", "video/*"))
        assertEquals("image/*", Attach.typeOf("application/octet-stream", "image/*"))
        assertEquals("video/mp4", Attach.typeOf(null, "Video/MP4"))
    }

    @Test
    fun aShareOfNoImageOrVideoTypeAddsNothing() {
        assertEquals("", Attach.typeOf(null, null))
        assertEquals("", Attach.typeOf(null, "*/*"))
        assertEquals("application/octet-stream", Attach.typeOf("application/octet-stream", "text/plain"))
    }
}
