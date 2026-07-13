package com.pennywiseai.tracker.ingestion

import com.pennywiseai.tracker.data.manager.SmsTransactionProcessor.Outcome
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Guards [summarizeStatementOutcomes] — the aggregation behind the toast shown
 * after a multi-row statement PDF is shared into the app.
 */
class StatementShareSummaryTest {

    @Test
    fun `saved and updated rows count as imported`() {
        val summary = summarizeStatementOutcomes(
            listOf(Outcome.SAVED, Outcome.UPDATED_DUPLICATE, Outcome.SAVED)
        )
        assertEquals(StatementShareSummary(imported = 3, alreadyExisted = 0), summary)
    }

    @Test
    fun `duplicate rows count as already existed`() {
        val summary = summarizeStatementOutcomes(
            listOf(Outcome.SAVED, Outcome.SKIPPED_DUPLICATE, Outcome.SKIPPED_EXISTING)
        )
        assertEquals(StatementShareSummary(imported = 1, alreadyExisted = 2), summary)
    }

    @Test
    fun `blocked review and error rows are neither imported nor existed`() {
        val summary = summarizeStatementOutcomes(
            listOf(Outcome.BLOCKED, Outcome.STORED_FOR_REVIEW, Outcome.ERROR, Outcome.OTHER)
        )
        assertEquals(StatementShareSummary(imported = 0, alreadyExisted = 0), summary)
    }

    @Test
    fun `empty outcome list yields zero summary`() {
        assertEquals(
            StatementShareSummary(imported = 0, alreadyExisted = 0),
            summarizeStatementOutcomes(emptyList())
        )
    }
}
