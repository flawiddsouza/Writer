package com.flawiddsouza.writer.sync

// What signing out of an encrypted account would lose (design.md in the quick-note repository,
// Logging out), and what the dialog says about it. `changes` counts notes and categories added,
// changed or deleted here and attachments made here that have not reached the account. No
// Android, so the JVM tests run it.
class SignOutWarning(val changes: Int) {
    val anythingAtRisk: Boolean get() = changes > 0

    val message: String
        get() = if (changes == 0) {
            "Your notes and attachments will be deleted from this device. They stay in your account."
        } else {
            "${if (changes == 1) "1 change hasn't" else "$changes changes haven't"} synced yet. " +
                "Signing out deletes your notes and attachments from this device and loses ${if (changes == 1) "it" else "them"}."
        }
}
