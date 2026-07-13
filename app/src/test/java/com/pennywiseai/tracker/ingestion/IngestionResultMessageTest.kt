package com.pennywiseai.tracker.ingestion

import com.pennywiseai.tracker.R
import com.pennywiseai.tracker.data.manager.SmsTransactionProcessor.Outcome
import com.pennywiseai.tracker.data.manager.SmsTransactionProcessor.ProcessingResult
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Guards [resultToMessage] — the mapping from a share ingestion outcome to the
 * localized toast the user sees. Messages are string resources so the Crowdin
 * localization pipeline covers them; the mapping itself stays pure and
 * JVM-testable (resource IDs are plain ints).
 */
class IngestionResultMessageTest {

    @Test
    fun `saved transaction reports added`() {
        assertEquals(
            R.string.ingestion_result_added,
            resultToMessage(ProcessingResult(success = true, outcome = Outcome.SAVED))
        )
    }

    @Test
    fun `updated duplicate reports updated`() {
        assertEquals(
            R.string.ingestion_result_updated,
            resultToMessage(ProcessingResult(success = true, outcome = Outcome.UPDATED_DUPLICATE))
        )
    }

    @Test
    fun `low-confidence review outcome points user to the review queue`() {
        assertEquals(
            R.string.ingestion_result_review,
            resultToMessage(ProcessingResult(success = false, outcome = Outcome.STORED_FOR_REVIEW))
        )
    }

    @Test
    fun `duplicate outcomes report already added, not failure`() {
        for (outcome in listOf(Outcome.SKIPPED_DUPLICATE, Outcome.SKIPPED_EXISTING)) {
            assertEquals(
                R.string.ingestion_result_duplicate,
                resultToMessage(ProcessingResult(success = false, outcome = outcome))
            )
        }
    }

    @Test
    fun `blocked outcome maps to the rules message`() {
        assertEquals(
            R.string.ingestion_result_blocked,
            resultToMessage(ProcessingResult(success = false, outcome = Outcome.BLOCKED))
        )
    }

    @Test
    fun `unparseable outcomes report no transaction found`() {
        for (outcome in listOf(Outcome.NO_PARSER, Outcome.NOT_PARSED, Outcome.OTHER)) {
            assertEquals(
                R.string.ingestion_result_not_found,
                resultToMessage(ProcessingResult(success = false, outcome = outcome))
            )
        }
    }
}
