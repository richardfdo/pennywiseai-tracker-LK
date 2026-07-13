package com.pennywiseai.parser.core.bank

import com.pennywiseai.parser.core.ParseConfidence
import com.pennywiseai.parser.core.TransactionType
import com.pennywiseai.parser.core.test.ExpectedTransaction
import com.pennywiseai.parser.core.test.ParserTestCase
import com.pennywiseai.parser.core.test.ParserTestUtils
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.math.BigDecimal

class GenericTransactionParserTest {

    private val parser = GenericTransactionParser(ambiguousCurrencyDefault = "LKR")

    @Test
    fun `dollar sign resolves to base currency, not hardcoded USD`() {
        val aud = GenericTransactionParser(ambiguousCurrencyDefault = "AUD")
        val parsed = aud.parse("Purchase of \$25.99 at COLES on card ending 4521", "COLES", 0L)
        assertNotNull(parsed)
        assertEquals("AUD", parsed!!.currency)
        assertEquals(BigDecimal("25.99"), parsed.amount)
        assertEquals(ParseConfidence.HIGH, parsed.confidence)
    }

    @Test
    fun `credit-limit amount stated before the real spend is not chosen`() {
        // "Rs.50,000 is your available credit limit. Rs.2,000 spent…" must pick
        // 2,000 (the spend), not 50,000 (the limit that follows-labels itself).
        val parsed = parser.parse(
            "Rs.50,000 is your available credit limit. Rs.2,000 spent on card XX1234",
            "MYBANK",
            0L
        )
        assertNotNull(parsed)
        assertEquals(BigDecimal("2000"), parsed!!.amount)
    }

    @Test
    fun `trailing balance clause does not steal the real amount`() {
        // Regression guard: the genuine spend must still win when a balance is
        // mentioned in a separate later clause with its own number.
        val parsed = parser.parse(
            "Spent LKR 4,500.00 at KEELLS on 12/07/2026. Avl Bal LKR 78,450.10",
            "COMBANK",
            0L
        )
        assertNotNull(parsed)
        assertEquals(BigDecimal("4500.00"), parsed!!.amount)
    }

    @TestFactory
    fun `generic parser handles unknown-bank financial SMS`(): List<DynamicTest> {
        val cases = listOf(
            ParserTestCase(
                name = "LKR debit with merchant, account and balance",
                message = "Your account ending 1234 has been debited with LKR 4,500.00 " +
                    "at KEELLS SUPER on 12/07/2026. Avl Bal LKR 78,450.10",
                sender = "COMBANK",
                expected = ExpectedTransaction(
                    amount = BigDecimal("4500.00"),
                    currency = "LKR",
                    type = TransactionType.EXPENSE,
                    merchant = "KEELLS SUPER",
                    accountLast4 = "1234",
                    balance = BigDecimal("78450.10")
                )
            ),
            ParserTestCase(
                name = "LKR credit",
                message = "LKR 25,000.00 received from JOHN PERERA on 13/07/2026",
                sender = "HNB",
                expected = ExpectedTransaction(
                    amount = BigDecimal("25000.00"),
                    currency = "LKR",
                    type = TransactionType.INCOME,
                    merchant = "JOHN PERERA"
                )
            ),
            ParserTestCase(
                name = "Ambiguous Rs maps to configured default currency",
                message = "Rs. 1,250.50 spent at CARGILLS FOOD CITY on 10/07/2026",
                sender = "PEOPLES",
                expected = ExpectedTransaction(
                    amount = BigDecimal("1250.50"),
                    currency = "LKR",
                    type = TransactionType.EXPENSE,
                    merchant = "CARGILLS FOOD CITY"
                )
            ),
            ParserTestCase(
                name = "USD card purchase",
                message = "Purchase of USD 25.99 at AMAZON US on card ending 4521",
                sender = "SEYLAN",
                expected = ExpectedTransaction(
                    amount = BigDecimal("25.99"),
                    currency = "USD",
                    type = TransactionType.EXPENSE,
                    merchant = "AMAZON US"
                )
            ),
            ParserTestCase(
                name = "Transaction with promo footer still parses",
                message = "Spent LKR 890.00 at PIZZA HUT on 10/07/2026. " +
                    "Get 20% discount offer on your next order!",
                sender = "NDB",
                expected = ExpectedTransaction(
                    amount = BigDecimal("890.00"),
                    currency = "LKR",
                    type = TransactionType.EXPENSE,
                    merchant = "PIZZA HUT"
                )
            ),
            ParserTestCase(
                name = "Date fragments are never read as amounts",
                message = "On 12.07.2026 USD 40.00 was debited from your account",
                sender = "BOC",
                expected = ExpectedTransaction(
                    amount = BigDecimal("40.00"),
                    currency = "USD",
                    type = TransactionType.EXPENSE
                )
            ),
            ParserTestCase(
                name = "OTP with money context is rejected",
                message = "Your OTP for payment of Rs. 5,000.00 is 483920. Do not share.",
                sender = "COMBANK",
                shouldParse = false
            ),
            ParserTestCase(
                name = "Promo without transaction verb is rejected",
                message = "Get 50% discount at KEELLS this weekend!",
                sender = "KEELLS",
                shouldParse = false
            ),
            ParserTestCase(
                name = "Payment request is rejected",
                message = "JOHN has requested Rs 500.00 from you via eZ Cash. Ignore if already paid.",
                sender = "EZCASH",
                shouldParse = false
            ),
            ParserTestCase(
                name = "Payment reminder is rejected",
                message = "Your credit card payment of LKR 15,000.00 is due on 15/07/2026",
                sender = "COMBANK",
                shouldParse = false
            )
        )

        return ParserTestUtils.runTestSuite(parser, cases)
    }

    @Test
    fun `handles only alphanumeric sender ids`() {
        assertTrue(parser.canHandle("COMBANK"))
        assertTrue(parser.canHandle("AX-NDB-S"))
        assertTrue(parser.canHandle("8822 HNB"))
        assertFalse(parser.canHandle("+94771234567"))
        assertFalse(parser.canHandle("0771234567"))
        assertFalse(parser.canHandle("someone@example.com"))
    }

    @Test
    fun `explicit currency marker yields HIGH confidence`() {
        val parsed = parser.parse(
            "Debited LKR 900.00 at ODEL on 10/07/2026",
            "COMBANK",
            0L
        )
        assertNotNull(parsed)
        assertEquals(ParseConfidence.HIGH, parsed!!.confidence)
    }

    @Test
    fun `no currency marker parses with LOW confidence and default currency`() {
        // Verb + bare amount but no currency: the currency is assumed, so the
        // result is LOW confidence — pipelines route it to the review queue,
        // never into the transactions table.
        val parsed = parser.parse(
            "Your account has been debited with 5000 for the standing order",
            "COMBANK",
            0L
        )
        assertNotNull(parsed)
        assertEquals(ParseConfidence.LOW, parsed!!.confidence)
        assertEquals(BigDecimal("5000"), parsed.amount)
        assertEquals("LKR", parsed.currency)
    }

    @Test
    fun `looksFinancial routes unparseable transactions to review`() {
        // Financial verb + digits, but the only number is a reference —
        // parse() returns null yet the message should reach the review queue.
        val body = "Payment received. Ref 987654321"
        assertNull(parser.parse(body, "COMBANK", 0L))
        assertTrue(parser.looksFinancial(body))

        assertFalse(parser.looksFinancial("Hello, are we still meeting at 5?"))
        assertFalse(parser.looksFinancial("Your OTP is 483920. Do not share."))
        assertFalse(parser.looksFinancial("Get 50% discount at KEELLS this weekend!"))
    }

    @Test
    fun `bank name is derived from the sender id`() {
        val parsed = parser.parse(
            "Debited LKR 900.00 at ODEL on 10/07/2026",
            "AX-COMBANK-S",
            0L
        )
        assertNotNull(parsed)
        assertEquals("COMBANK", parsed!!.bankName)
        assertEquals("LKR", parsed.currency)
    }

    @Test
    fun `transfer keyword maps to TRANSFER`() {
        val parsed = parser.parse(
            "You have transferred LKR 10,000.00 to JOHN PERERA on 12/07/2026",
            "COMBANK",
            0L
        )
        assertNotNull(parsed)
        assertEquals(TransactionType.TRANSFER, parsed!!.type)
    }

    @Test
    fun `factory falls back to generic parser only for unknown senders`() {
        // Unknown sender: registered parsers can't handle it, fallback parses.
        val fromUnknown = BankParserFactory.parseWithFallback(
            "Debited LKR 900.00 at ODEL on 10/07/2026",
            "COMBANK",
            0L,
            ambiguousCurrencyDefault = "LKR"
        )
        assertNotNull(fromUnknown)
        assertEquals("LKR", fromUnknown!!.currency)
        assertEquals(BigDecimal("900.00"), fromUnknown.amount)

        // Registered sender: the registered parser's result wins — bankName is
        // the registered parser's name, not the sender-derived generic name.
        val fromRegistered = BankParserFactory.parseWithFallback(
            "Dear MR SILVA,LKR 2,500.00 Debited from your A/c XXXXXXXX1234 " +
                "on 10/07/2026 at 10:00. AvlBal LKR 9,437.61.Internet-Mobile " +
                "Withdrawal.Thank you for banking with us.Call Centre 1972.",
            "NSB",
            0L,
            ambiguousCurrencyDefault = "LKR"
        )
        assertNotNull(fromRegistered)
        assertEquals("National Savings Bank", fromRegistered!!.bankName)
        // Phone numbers never reach the generic parser.
        assertNull(
            BankParserFactory.parseWithFallback(
                "Debited LKR 900.00 at ODEL on 10/07/2026",
                "+94771234567",
                0L,
                ambiguousCurrencyDefault = "LKR"
            )
        )
    }
}
