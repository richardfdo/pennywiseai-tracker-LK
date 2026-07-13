package com.pennywiseai.parser.core

/**
 * Privacy gate for SMS bodies before they touch persistent storage.
 *
 * This filter does NOT decide whether a message is a transaction — parsers do
 * that. It answers two narrower questions:
 *
 *  - [shouldDrop]: is this body an OTP / verification-code / 2FA message that
 *    must never be written to disk at all? Deliberately aggressive: at the
 *    call sites (e.g. the unrecognized-SMS review table) a false positive
 *    costs one un-reviewable message, while a false negative writes a live
 *    secret to disk.
 *  - [redact]: mask standalone 4–8 digit tokens that could be codes, while
 *    preserving amounts, references, account tails, dates and years, so a
 *    transaction body can be stored without carrying a usable secret.
 *
 * Promotional keywords ("offer", "discount", …) are intentionally NOT grounds
 * for dropping here — a genuine transaction alert with a promo footer must
 * pass through.
 */
object SmsPrivacyFilter {

    const val REDACTED = "[REDACTED]"

    private val OTP_PHRASES = Regex(
        listOf(
            """\botps?\b""",
            """\bone[\s-]?time\s+(?:password|passcode|pin|code)\b""",
            """\bverification\s+(?:code|pin|number)\b""",
            """\bsecurity\s+code\b""",
            """\bauthentication\s+code\b""",
            """\bauth\s+code\b""",
            """\bactivation\s+code\b""",
            """\bconfirmation\s+code\b""",
            """\blogin\s+(?:code|pin)\b""",
            """\b2fa\b""",
            """\btwo[\s-]?factor\b""",
            """\bpasscode\b""",
            """\bcode\s+to\s+(?:verify|log\s*in|sign\s*in|confirm|proceed)\b""",
            """\b\d{4,8}\s+is\s+(?:your|the)\b""",
            """\byour\s+(?:[a-z ]{0,20}\s)?code\s*(?::|is\b)\s*:?\s*\d{4,8}\b""",
            """\bcode\s*:\s*\d{4,8}\b""",
            """\bdo\s+not\s+share\b""",
            """\bdon'?t\s+share\b""",
            """\bnever\s+share\b""",
        ).joinToString("|"),
        RegexOption.IGNORE_CASE
    )

    /** True if the body looks like an OTP/verification/2FA message. */
    fun shouldDrop(body: String): Boolean = OTP_PHRASES.containsMatchIn(body)

    private val DIGIT_TOKEN = Regex("""\d{4,8}""")

    /** Currency marker immediately before the token → it's an amount. */
    private val CURRENCY_BEFORE = Regex(
        """(?:\b(?:rs|inr|lkr|usd|eur|gbp|aed|sar|npr|pkr|bdt|kes|tzs|mzn|thb|irr|mmk)\.?|₹|\$|€|£)\s*$""",
        RegexOption.IGNORE_CASE
    )

    /** Currency marker immediately after the token → it's an amount. */
    private val CURRENCY_AFTER = Regex(
        """^\s*(?:rs|inr|lkr|usd|eur|gbp|aed|sar|npr|pkr|bdt|kes|tzs|mzn|thb|irr|mmk)\b""",
        RegexOption.IGNORE_CASE
    )

    /** Amount-ish context: transaction verb or amount/balance label before the token. */
    private val AMOUNT_CONTEXT_BEFORE = Regex(
        """\b(?:debited|credited|paid|spent|received|withdrawn|deposited|transferred|charged|deducted|amount|amt|bal(?:ance)?|avl)\s*(?:by|of|with|for|:)?\s*$""",
        RegexOption.IGNORE_CASE
    )

    /** Reference / account context before the token → keep it. */
    private val REFERENCE_BEFORE = Regex(
        """\b(?:ref(?:erence)?|txn|transaction|utr|rrn|upi|imps|neft|rtgs|order|invoice|bill|no|num(?:ber)?|id|a/c|acc?(?:oun)?t|card|ending(?:\s+with)?|ends\s+with|last)\s*[.:#-]?\s*$""",
        RegexOption.IGNORE_CASE
    )

    /** How far back we look for currency/reference/amount context. */
    private const val CONTEXT_WINDOW = 24

    /**
     * Masks standalone 4–8 digit tokens that are not amounts, references,
     * account tails, dates/times, or years with [REDACTED].
     */
    fun redact(body: String): String = DIGIT_TOKEN.replace(body) { match ->
        if (isProtected(body, match.range)) match.value else REDACTED
    }

    private fun isProtected(body: String, range: IntRange): Boolean {
        val before = if (range.first > 0) body[range.first - 1] else null
        val after = if (range.last + 1 < body.length) body[range.last + 1] else null

        // Not standalone: part of a longer digit run (card/phone numbers).
        if (before?.isDigit() == true || after?.isDigit() == true) return true

        // Decimal or thousands-grouped amount: 1234.56 / 1,234 / .1234
        if (before in listOf('.', ',') && range.first >= 2 && body[range.first - 2].isDigit()) return true
        if (after in listOf('.', ',') && range.last + 2 < body.length && body[range.last + 2].isDigit()) return true

        // Date/time component: 12/06/2026, 12-06-2026, 09:41
        if (before in listOf('/', '-', ':') || after in listOf('/', '-', ':')) return true

        // Masked account tail: XX1234, **1234, x1234
        if (before != null && (before.lowercaseChar() == 'x' || before == '*' || before == '•')) return true

        // Plausible calendar year.
        val token = body.substring(range)
        if (token.length == 4 && token.toInt() in 1900..2099) return true

        val prefix = body.substring(maxOf(0, range.first - CONTEXT_WINDOW), range.first)
        if (CURRENCY_BEFORE.containsMatchIn(prefix)) return true
        if (AMOUNT_CONTEXT_BEFORE.containsMatchIn(prefix)) return true
        if (REFERENCE_BEFORE.containsMatchIn(prefix)) return true

        val suffix = body.substring(range.last + 1, minOf(body.length, range.last + 1 + CONTEXT_WINDOW))
        if (CURRENCY_AFTER.containsMatchIn(suffix)) return true

        return false
    }
}
