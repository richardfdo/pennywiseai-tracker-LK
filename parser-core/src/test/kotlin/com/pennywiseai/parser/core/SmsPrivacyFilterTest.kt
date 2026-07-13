package com.pennywiseai.parser.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SmsPrivacyFilterTest {

    // ── shouldDrop: OTP / verification / 2FA messages must be dropped ────────

    @Test
    fun `drops classic OTP message`() {
        assertTrue(
            SmsPrivacyFilter.shouldDrop(
                "123456 is your OTP for login to NetBanking. Valid for 10 mins."
            )
        )
    }

    @Test
    fun `drops verification code message`() {
        assertTrue(
            SmsPrivacyFilter.shouldDrop("Your verification code is 4821.")
        )
    }

    @Test
    fun `drops colon-form code and 'is the code' phrasings`() {
        assertTrue(SmsPrivacyFilter.shouldDrop("Your code: 483920. Valid for 5 minutes."))
        assertTrue(SmsPrivacyFilter.shouldDrop("483920 is the code to complete your registration."))
        assertTrue(SmsPrivacyFilter.shouldDrop("Login code: 55231"))
    }

    @Test
    fun `redact masks a non-OTP-phrased collection PIN but keeps amounts`() {
        // "Collection code 4821" isn't caught by shouldDrop, so redact() is the
        // backstop before this body reaches the review table.
        val redacted = SmsPrivacyFilter.redact("Payment of Rs. 2,500 done. Collection code 4821.")
        assertTrue(redacted.contains("2,500"))
        assertFalse(redacted.contains("4821"))
        assertTrue(redacted.contains(SmsPrivacyFilter.REDACTED))
    }

    @Test
    fun `drops one-time password message`() {
        assertTrue(
            SmsPrivacyFilter.shouldDrop(
                "Use one-time password 99887 to complete your registration."
            )
        )
    }

    @Test
    fun `drops 2FA token message`() {
        assertTrue(SmsPrivacyFilter.shouldDrop("Your 2FA code: 445566"))
    }

    @Test
    fun `drops code-is-your pattern without the word otp`() {
        assertTrue(SmsPrivacyFilter.shouldDrop("483920 is your Uber code."))
    }

    @Test
    fun `drops do-not-share warnings`() {
        assertTrue(
            SmsPrivacyFilter.shouldDrop("Code 7391. Do not share this with anyone.")
        )
    }

    // ── shouldDrop: legitimate transactions must pass ─────────────────────────

    @Test
    fun `allows transaction with account ending`() {
        assertFalse(
            SmsPrivacyFilter.shouldDrop(
                "Your A/c ending 1234 is debited for Rs. 2,500.00 on 12-06-26. " +
                    "Avl Bal Rs. 10,000.50. Ref 987654321."
            )
        )
    }

    @Test
    fun `allows transaction containing promo keywords`() {
        // Promo wording is not a privacy concern — a genuine debit alert with a
        // marketing footer must not be dropped by this filter.
        assertFalse(
            SmsPrivacyFilter.shouldDrop(
                "Spent LKR 4,500.00 at KEELLS SUPER using card ending 5678. " +
                    "Enjoy a 10% discount offer on your next visit!"
            )
        )
    }

    @Test
    fun `allows credited LKR transaction`() {
        assertFalse(
            SmsPrivacyFilter.shouldDrop(
                "LKR 25,000.00 Credited to A/c No. 004510012345 on 13.07.2026 " +
                    "via CEFT. Bal LKR 78,450.10"
            )
        )
    }

    // ── redact: mask code-like tokens, keep financial tokens ─────────────────

    @Test
    fun `redacts standalone code-like token`() {
        assertEquals(
            "Your delivery PIN is [REDACTED] for the package",
            SmsPrivacyFilter.redact("Your delivery PIN is 483920 for the package")
        )
    }

    @Test
    fun `keeps account ending token`() {
        val body = "Your A/c ending 1234 is debited"
        assertEquals(body, SmsPrivacyFilter.redact(body))
    }

    @Test
    fun `keeps currency amounts and references`() {
        val body = "Rs. 2500 debited from A/c ending 1234. Ref No 987654. Avl Bal Rs 10,500.75"
        assertEquals(body, SmsPrivacyFilter.redact(body))
    }

    @Test
    fun `keeps amount after transaction verb without currency marker`() {
        val body = "Your account was debited with 5000 on 12 Jan"
        assertEquals(body, SmsPrivacyFilter.redact(body))
    }

    @Test
    fun `keeps amount with trailing currency code`() {
        val body = "You received 4500 LKR from John"
        assertEquals(body, SmsPrivacyFilter.redact(body))
    }

    @Test
    fun `keeps dates years and masked card tails`() {
        val body = "Purchase on 15/06/2026 using card XX4521, booked for 2027"
        assertEquals(body, SmsPrivacyFilter.redact(body))
    }

    @Test
    fun `keeps long digit runs like phone numbers intact`() {
        val body = "Call 0112345678 for support"
        assertEquals(body, SmsPrivacyFilter.redact(body))
    }

    @Test
    fun `leaves body without digit tokens unchanged`() {
        val body = "Your statement is ready for download"
        assertEquals(body, SmsPrivacyFilter.redact(body))
    }

    @Test
    fun `redacts decimal-free code but keeps decimal amount in same body`() {
        assertEquals(
            "Use [REDACTED] at the counter after paying 1250.50",
            SmsPrivacyFilter.redact("Use 78214 at the counter after paying 1250.50")
        )
    }
}
