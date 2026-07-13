package com.pennywiseai.parser.core.bank

import com.pennywiseai.parser.core.ParseConfidence
import com.pennywiseai.parser.core.ParsedTransaction
import com.pennywiseai.parser.core.SmsPrivacyFilter
import com.pennywiseai.parser.core.TransactionType
import java.math.BigDecimal

/**
 * Catch-all parser for financial SMS from senders no registered bank parser
 * handles. It is deliberately NOT registered in [BankParserFactory]'s parser
 * list — registered parsers always win; this parser only runs as an explicit
 * fallback (see [BankParserFactory.parseWithFallback]).
 *
 * Confidence semantics:
 *  - HIGH: the message carries an explicit currency marker adjacent to the
 *    amount, so the stored currency is never guessed. The one ambiguity
 *    allowed is "Rs"/"₨" (used by several rupee currencies — LKR, INR, PKR,
 *    NPR, …), which maps to [ambiguousCurrencyDefault]; callers wire that to
 *    the user's base-currency setting.
 *  - LOW: a financial verb and a plausible bare amount exist but no currency
 *    marker — the currency is assumed ([ambiguousCurrencyDefault]). Pipelines
 *    MUST route LOW results to the unrecognized-SMS review queue, never into
 *    the transactions table.
 * Messages with a verb but no extractable amount return null; [looksFinancial]
 * still identifies them for review-queue routing.
 */
class GenericTransactionParser(
    private val ambiguousCurrencyDefault: String = "INR"
) : BankParser() {

    override fun getBankName() = "Unknown Bank"

    override fun getCurrency() = ambiguousCurrencyDefault

    /**
     * Alphanumeric sender IDs only (COMBANK, AX-HNB-S, …). Personal phone
     * numbers never match, so person-to-person texts are never parsed.
     */
    override fun canHandle(sender: String): Boolean {
        val trimmed = sender.trim()
        return trimmed.any { it.isLetter() } && '@' !in trimmed
    }

    /**
     * True when the message reads like a transaction (financial verb, not an
     * OTP/request/reminder) and carries digits, but may still fail [parse] —
     * e.g. no explicit currency marker. Pipelines use this to route the
     * message to the unrecognized-SMS review queue instead of dropping it.
     */
    fun looksFinancial(message: String): Boolean =
        isTransactionMessage(message) && message.any { it.isDigit() }

    override fun isTransactionMessage(message: String): Boolean {
        if (SmsPrivacyFilter.shouldDrop(message)) return false

        val lowerMessage = message.lowercase()
        if (REJECT_PHRASES.any { it in lowerMessage }) return false
        if ("pls pay" in lowerMessage && "min of" in lowerMessage) return false

        // Unlike the base gate, promotional keywords alone do not reject the
        // message — a genuine debit alert with a marketing footer must parse.
        return TXN_VERBS.containsMatchIn(message)
    }

    override fun parse(
        smsBody: String,
        sender: String,
        timestamp: Long
    ): ParsedTransaction? {
        if (!isTransactionMessage(smsBody)) return null

        val explicit = extractCurrencyAmount(smsBody)
        val currency: String
        val amount: BigDecimal
        val confidence: ParseConfidence
        if (explicit != null) {
            currency = explicit.first
            amount = explicit.second
            confidence = ParseConfidence.HIGH
        } else {
            amount = extractBareAmount(smsBody) ?: return null
            currency = ambiguousCurrencyDefault
            confidence = ParseConfidence.LOW
        }
        val type = extractTransactionType(smsBody) ?: return null

        return ParsedTransaction(
            amount = amount,
            type = type,
            merchant = extractMerchant(smsBody, sender),
            reference = extractReference(smsBody),
            accountLast4 = extractAccountLast4(smsBody),
            balance = extractBalance(smsBody),
            smsBody = smsBody,
            sender = sender,
            timestamp = timestamp,
            bankName = displayName(sender),
            isFromCard = detectIsCard(smsBody),
            currency = currency,
            confidence = confidence
        )
    }

    /**
     * A bare amount for LOW-confidence parses: the first standalone number
     * that is not in reference/account/balance context, not a date fragment,
     * not a percentage, and not a plausible year.
     */
    private fun extractBareAmount(message: String): BigDecimal? {
        for (match in BARE_AMOUNT.findAll(message)) {
            val prefix = message.substring(
                maxOf(0, match.range.first - CONTEXT_WINDOW),
                match.range.first
            )
            if (BALANCE_PREFIX.containsMatchIn(prefix)) continue
            if (PROTECTED_PREFIX.containsMatchIn(prefix)) continue
            if (balanceLabelFollows(message, match.range.last)) continue

            val raw = match.groupValues[1]
            if (raw.length == 4 && '.' !in raw && ',' !in raw && raw.toInt() in 1900..2099) continue

            val amount = raw.replace(",", "").toBigDecimalOrNull() ?: continue
            if (amount <= BigDecimal.ZERO) continue
            return amount
        }
        return null
    }

    override fun extractTransactionType(message: String): TransactionType? {
        super.extractTransactionType(message)?.let { return it }
        val lowerMessage = message.lowercase()
        return when {
            "withdrawal" in lowerMessage -> TransactionType.EXPENSE
            "transferred" in lowerMessage || "transfer" in lowerMessage -> TransactionType.TRANSFER
            "payment" in lowerMessage -> TransactionType.EXPENSE
            else -> null
        }
    }

    override fun extractBalance(message: String): BigDecimal? {
        super.extractBalance(message)?.let { return it }
        val match = BALANCE_WITH_CURRENCY.find(message) ?: return null
        return match.groupValues[1].replace(",", "").toBigDecimalOrNull()
    }

    /**
     * The transaction amount together with the currency marker that proves it,
     * or null when no amount has an explicit marker. Amounts in balance/limit
     * context are skipped so "debited … Avl Bal LKR 78,450" never picks the
     * balance as the amount.
     */
    fun extractCurrencyAmount(message: String): Pair<String, BigDecimal>? {
        val candidates = buildList {
            CURRENCY_THEN_AMOUNT.findAll(message).forEach { match ->
                val token = match.groupValues[1].ifEmpty { match.groupValues[2] }
                add(Triple(match.range, token, match.groupValues[3]))
            }
            AMOUNT_THEN_CURRENCY.findAll(message).forEach { match ->
                add(Triple(match.range, match.groupValues[2], match.groupValues[1]))
            }
        }.sortedBy { it.first.first }

        for ((range, token, amountText) in candidates) {
            val prefix = message.substring(maxOf(0, range.first - CONTEXT_WINDOW), range.first)
            // Skip amounts whose balance/limit label sits BEFORE ("Avl Bal LKR 78,450")
            // or AFTER ("Rs.50,000 is your available credit limit") the number.
            if (BALANCE_PREFIX.containsMatchIn(prefix)) continue
            if (balanceLabelFollows(message, range.last)) continue
            val amount = amountText.replace(",", "").toBigDecimalOrNull() ?: continue
            if (amount <= BigDecimal.ZERO) continue
            return normalizeCurrency(token) to amount
        }
        return null
    }

    /**
     * True if a balance/limit label immediately follows the amount ending at
     * [endIndex], before any other digit — e.g. "50,000 is your credit limit".
     * The digit boundary keeps a later separate balance clause
     * ("spent 2,000 … Avl Bal 78,450") from disqualifying the real amount.
     */
    private fun balanceLabelFollows(message: String, endIndex: Int): Boolean {
        val after = message.substring(
            minOf(message.length, endIndex + 1),
            minOf(message.length, endIndex + 1 + CONTEXT_WINDOW)
        )
        val untilNextDigit = after.takeWhile { !it.isDigit() }
        return BALANCE_LABEL.containsMatchIn(untilNextDigit)
    }

    private fun normalizeCurrency(token: String): String = when (token.uppercase()) {
        // "$" is locale-ambiguous (USD/AUD/CAD/SGD/NZD/HKD/…). Like "Rs" it
        // resolves to the user's base currency rather than being guessed as USD.
        "RS", "₨", "$" -> ambiguousCurrencyDefault
        "₹" -> "INR"
        "€" -> "EUR"
        "£" -> "GBP"
        else -> token.uppercase()
    }

    /** "AX-COMBANK-S" → "COMBANK": strips DLT-style prefix and suffix. */
    private fun displayName(sender: String): String {
        val upper = sender.trim().uppercase()
        val stripped = upper
            .replace(Regex("""-[A-Z]$"""), "")
            .replace(Regex("""^[A-Z]{2}-"""), "")
        return stripped.ifBlank { upper }
    }

    companion object {
        private const val CONTEXT_WINDOW = 24

        /** Explicit list — a bare [A-Z]{3} would false-match month names etc. */
        private const val ISO_CODES =
            "LKR|INR|USD|EUR|GBP|AED|SAR|QAR|OMR|BHD|KWD|NPR|PKR|BDT|KES|TZS|MZN|" +
                "THB|MYR|SGD|AUD|CAD|JPY|CNY|ZAR|PHP|IDR|VND|NGN|GHS|MMK|IRR|ETB"

        private const val AMOUNT = """([0-9][0-9,]*(?:\.[0-9]{1,2})?)"""

        private val CURRENCY_THEN_AMOUNT = Regex(
            """(?:\b($ISO_CODES|Rs)\.?|([₹₨$€£]))\s*$AMOUNT""",
            RegexOption.IGNORE_CASE
        )

        /**
         * The negative lookbehind keeps date fragments out: in "12.07.2026 USD"
         * the "2026" is preceded by '.' and never becomes an amount candidate.
         */
        private val AMOUNT_THEN_CURRENCY = Regex(
            """(?<![\d.,/-])$AMOUNT\s*\b($ISO_CODES|Rs)\b""",
            RegexOption.IGNORE_CASE
        )

        // Balance/limit label immediately BEFORE the number. `avl(?:\s*bal)?`
        // also matches the glued "AvlBal" form. The gap excludes '.' so the
        // label must belong to THIS clause — a previous sentence's
        // "…credit limit. Rs.2,000" does not disqualify the real amount.
        private val BALANCE_PREFIX = Regex(
            """\b(?:bal(?:ance)?|avl(?:\s*bal)?|available|credit\s+limit|limit|lmt)\b[^0-9.]{0,20}$""",
            RegexOption.IGNORE_CASE
        )

        // Same label vocabulary, matched anywhere in a short window (used for the
        // AFTER-the-number check in balanceLabelFollows).
        private val BALANCE_LABEL = Regex(
            """\b(?:bal(?:ance)?|avl(?:\s*bal)?|available|credit\s+limit|limit|lmt)\b""",
            RegexOption.IGNORE_CASE
        )

        private val BALANCE_WITH_CURRENCY = Regex(
            """\b(?:bal(?:ance)?|avl\s+bal|available\s+balance)\s*:?\s*(?:\b(?:$ISO_CODES|Rs)\.?|[₹₨])\s*$AMOUNT""",
            RegexOption.IGNORE_CASE
        )

        private val BARE_AMOUNT = Regex("""(?<![\d.,/-])([0-9][0-9,]*(?:\.[0-9]{1,2})?)(?![\d.,/%-])""")

        /** Reference/account/code context — a number here is not an amount. */
        private val PROTECTED_PREFIX = Regex(
            """\b(?:ref(?:erence)?|txn|transaction|utr|rrn|upi|imps|neft|rtgs|order|invoice|bill|no|num(?:ber)?|id|a/c|acc?(?:oun)?t|card|ending(?:\s+with)?|ends\s+with|last|otp|code|pin)\s*[.:#-]?\s*$""",
            RegexOption.IGNORE_CASE
        )

        private val TXN_VERBS = Regex(
            """\b(?:debited|credited|withdrawn|withdrawal|deposited|spent|received|transferred|paid|payment|purchased?|charged|deducted)\b""",
            RegexOption.IGNORE_CASE
        )

        /** Payment requests, reminders and acknowledgements — not transactions. */
        private val REJECT_PHRASES = listOf(
            "has requested",
            "payment request",
            "collect request",
            "requesting payment",
            "requests rs",
            "ignore if already paid",
            "have received payment",
            "is due",
            "min amount due",
            "minimum amount due",
            "in arrears",
            "is overdue",
            "ignore if paid",
            "will be debited"
        )
    }
}
