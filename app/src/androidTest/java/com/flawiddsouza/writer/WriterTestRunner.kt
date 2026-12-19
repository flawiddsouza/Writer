package com.flawiddsouza.writer

import android.os.Bundle
import androidx.test.runner.AndroidJUnitRunner
import com.flawiddsouza.writer.attachments.UNREACHABLE_API
import com.flawiddsouza.writer.sync.QuickNoteApi

// Every device test runs with the app's API at an address nothing answers, whatever the build
// names, so no test reaches a real server. Android creates the runner before the app's own
// Application starts, so nothing in the app sends a request first.
class WriterTestRunner : AndroidJUnitRunner() {
    override fun onCreate(arguments: Bundle?) {
        QuickNoteApi.apiUrl = UNREACHABLE_API
        super.onCreate(arguments)
    }
}
