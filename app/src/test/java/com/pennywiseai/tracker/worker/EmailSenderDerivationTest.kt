package com.pennywiseai.tracker.worker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Guards [senderFromEmail]. The generic parser rejects any sender containing
 * '@', so a From header must always be reduced to an '@'-free string (domain or
 * display name) before it reaches the processor.
 */
class EmailSenderDerivationTest {

    @Test
    fun `display name with angle-bracket address yields domain`() {
        assertEquals("hdfcbank.net", senderFromEmail("HDFC Bank <alerts@hdfcbank.net>"))
    }

    @Test
    fun `bare address yields domain`() {
        assertEquals("combank.lk", senderFromEmail("alerts@combank.lk"))
    }

    @Test
    fun `display name only is returned trimmed`() {
        assertEquals("Commercial Bank", senderFromEmail("  Commercial Bank  "))
    }

    @Test
    fun `result never contains an at sign`() {
        val inputs = listOf(
            "HDFC Bank <alerts@hdfcbank.net>",
            "alerts@combank.lk",
            "Commercial Bank",
            "weird@name <no-domain@>",
            "plain text"
        )
        for (input in inputs) {
            assertFalse(
                "derived sender must be '@'-free for input: $input",
                senderFromEmail(input).contains('@')
            )
        }
    }
}
