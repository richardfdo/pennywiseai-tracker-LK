package com.pennywiseai.tracker.ingestion

import com.pennywiseai.tracker.data.manager.SmsTransactionProcessor.Outcome
import com.pennywiseai.tracker.data.manager.SmsTransactionProcessor.ProcessingResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards [resultToMessage] — the mapping from a share ingestion outcome to the
 * toast the user sees. Each pipeline outcome must produce a distinct,
 * non-blank, non-failure-sounding message where appropriate.
 */
class IngestionResultMessageTest {

    @Test
    fun `saved transaction reports added`() {
        val msg = resultToMessage(ProcessingResult(success = true, outcome = Outcome.SAVED))
        assertEquals("Transaction added", msg)
    }

    @Test
    fun `updated duplicate reports updated`() {
        val msg = resultToMessage(
            ProcessingResult(success = true, outcome = Outcome.UPDATED_DUPLICATE)
        )
        assertEquals("Transaction updated", msg)
    }

    @Test
    fun `low-confidence review outcome points user to the review queue`() {
        val msg = resultToMessage(
            ProcessingResult(success = false, outcome = Outcome.STORED_FOR_REVIEW)
        )
        assertTrue(msg.contains("review", ignoreCase = true))
    }

    @Test
    fun `duplicate outcomes report already added, not failure`() {
        for (outcome in listOf(Outcome.SKIPPED_DUPLICATE, Outcome.SKIPPED_EXISTING)) {
            val msg = resultToMessage(ProcessingResult(success = false, outcome = outcome))
            assertEquals("Already added earlier", msg)
        }
    }

    @Test
    fun `blocked outcome mentions rules`() {
        val msg = resultToMessage(ProcessingResult(success = false, outcome = Outcome.BLOCKED))
        assertTrue(msg.contains("rule", ignoreCase = true))
    }

    @Test
    fun `unparseable outcomes report no transaction found`() {
        for (outcome in listOf(Outcome.NO_PARSER, Outcome.NOT_PARSED, Outcome.OTHER)) {
            val msg = resultToMessage(ProcessingResult(success = false, outcome = outcome))
            assertEquals("No transaction found in the shared content", msg)
        }
    }
}
