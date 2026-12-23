package io.github.martinzitka.trailog.core.recording

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class RecoveryReportTest {

    private val id = UUID.fromString("01a019c7-0fb5-7e30-a52e-b39db0c642b8")

    @Test
    fun `both automatic outcomes can be reported`() {
        val resumed = RecoveryReport(id, RecoveryDecision.ResumeIntoNewSegment, 4.minutes)
        val finalised = RecoveryReport(id, RecoveryDecision.FinalizeAutomatically, 5.hours)

        assertEquals(4.minutes, resumed.gap)
        assertEquals(RecoveryDecision.FinalizeAutomatically, finalised.decision)
    }

    @Test
    fun `a zero gap is a valid report`() {
        assertEquals(Duration.ZERO, RecoveryReport(id, RecoveryDecision.ResumeIntoNewSegment, Duration.ZERO).gap)
    }

    @Test
    fun `a prompt is not something to report`() {
        assertFailsWith<IllegalArgumentException> {
            RecoveryReport(id, RecoveryDecision.PromptUser, 1.hours)
        }
    }

    @Test
    fun `a negative gap is refused`() {
        assertFailsWith<IllegalArgumentException> {
            RecoveryReport(id, RecoveryDecision.ResumeIntoNewSegment, (-1).seconds)
        }
    }
}
