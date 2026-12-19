package com.flawiddsouza.writer.attachments

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

// The video service's queue (VideoPrepService): what signing out and a cancelled attach stop.
class VideoJobsTest {
    private class Job(override val id: String, override val generation: Long) : VideoJobs.Job

    private var generation = 0L
    private val jobs = VideoJobs<Job> { generation }

    // Signing out moves the generation (AttachmentStore.retire), then empties the queue. A job
    // whose attach was past its checks joins after that and becomes the current one: it is
    // cancelled before the service copies or re-encodes anything.
    @Test
    fun aJobThatJoinsAfterSigningOutEmptiedTheQueueIsCancelled() {
        val late = Job("late", generation)
        generation++
        assertEquals(emptyList<Job>(), jobs.cancelAll())
        jobs.add(late)
        assertSame(late, jobs.next())
        assertTrue(jobs.cancelled(late))
    }

    // the case it must let through: a job of the session it was made in, after an earlier cancel
    @Test
    fun aJobOfTheCurrentSessionIsNotCancelledByAnEarlierCancel() {
        jobs.cancelAll()
        val job = Job("now", generation)
        jobs.add(job)
        assertSame(job, jobs.next())
        assertFalse(jobs.cancelled(job))
    }

    @Test
    fun cancelAllStopsTheCurrentJobAndHandsBackTheWaitingOnes() {
        val current = Job("a", generation)
        val waiting = Job("b", generation)
        jobs.add(current)
        jobs.add(waiting)
        assertSame(current, jobs.next())
        assertEquals(listOf(waiting), jobs.cancelAll())
        assertTrue(jobs.cancelled(current))
        assertTrue(jobs.isEmpty())
        assertNull(jobs.next())
    }

    @Test
    fun cancellingOneIdStopsOnlyThatJob() {
        val current = Job("a", generation)
        val waiting = Job("b", generation)
        val other = Job("c", generation)
        jobs.add(current)
        jobs.add(waiting)
        jobs.add(other)
        assertSame(current, jobs.next())
        assertSame(waiting, jobs.cancel("b"))
        assertFalse(jobs.cancelled(current))
        assertNull(jobs.cancel("a"))
        assertTrue(jobs.cancelled(current))
        assertSame(other, jobs.next())
        assertFalse(jobs.cancelled(other))
    }
}
