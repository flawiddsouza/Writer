package com.flawiddsouza.writer.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// What the sign-out dialog of an encrypted account says. "They stay in your account" only when
// nothing here is missing from it.
class SignOutWarningTest {
    @Test
    fun saysEverythingStaysOnlyWhenNothingIsAtRisk() {
        val none = SignOutWarning(0)
        assertFalse(none.anythingAtRisk)
        assertEquals("Your notes and attachments will be deleted from this device. They stay in your account.", none.message)
    }

    @Test
    fun countsWhatHasNotSynced() {
        assertTrue(SignOutWarning(1).anythingAtRisk)
        assertEquals("1 change hasn't synced yet. Signing out deletes your notes and attachments from this device and loses it.",
            SignOutWarning(1).message)
        assertEquals("3 changes haven't synced yet. Signing out deletes your notes and attachments from this device and loses them.",
            SignOutWarning(3).message)
    }
}
