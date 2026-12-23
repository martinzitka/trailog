package io.github.martinzitka.trailog.core.recording

import java.util.UUID
import kotlin.time.Duration

/**
 * Something recovery did **without asking**, kept so the user can be told about it.
 *
 * Only the two automatic outcomes produce one: [RecoveryDecision.ResumeIntoNewSegment] and
 * [RecoveryDecision.FinalizeAutomatically]. [RecoveryDecision.PromptUser] already puts a question
 * in front of the user, so there is nothing to report after the fact.
 *
 * @property activityId the activity that was recovered.
 * @property decision what recovery did.
 * @property gap how long recording had been dead: from the last stored fix (or the session start,
 *   if no fix was ever stored) to the moment recovery ran. Never negative.
 */
data class RecoveryReport(
    val activityId: UUID,
    val decision: RecoveryDecision,
    val gap: Duration,
) {
    init {
        require(decision != RecoveryDecision.PromptUser) {
            "a prompt is answered by the user, not reported to them"
        }
        require(!gap.isNegative()) { "gap must not be negative" }
    }
}
