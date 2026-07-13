package com.pennywiseai.tracker.data.manager

import android.content.Context
import android.util.Log
import com.pennywiseai.parser.core.ParseConfidence
import com.pennywiseai.parser.core.ParsedTransaction
import com.pennywiseai.parser.core.SmsPrivacyFilter
import com.pennywiseai.parser.core.bank.BankParserFactory
import com.pennywiseai.parser.core.bank.GenericTransactionParser
import com.pennywiseai.tracker.data.database.entity.AccountBalanceEntity
import com.pennywiseai.tracker.data.database.entity.ProfileEntity
import com.pennywiseai.tracker.data.database.entity.CardType
import com.pennywiseai.tracker.data.database.entity.TransactionEntity
import com.pennywiseai.tracker.data.database.entity.TransactionType
import com.pennywiseai.tracker.data.database.entity.UnrecognizedSmsEntity
import com.pennywiseai.tracker.data.mapper.toEntity
import com.pennywiseai.tracker.data.mapper.toEntityType
import com.pennywiseai.tracker.data.mapper.withRedactedSmsBody
import com.pennywiseai.tracker.data.preferences.UserPreferencesRepository
import com.pennywiseai.tracker.data.repository.AccountBalanceRepository
import com.pennywiseai.tracker.data.repository.CardRepository
import com.pennywiseai.tracker.data.repository.MerchantMappingRepository
import com.pennywiseai.tracker.data.repository.SubscriptionRepository
import com.pennywiseai.tracker.data.repository.TransactionRepository
import com.pennywiseai.tracker.data.repository.UnrecognizedSmsRepository
import com.pennywiseai.tracker.domain.model.rule.TransactionRule
import com.pennywiseai.tracker.domain.repository.RuleRepository
import com.pennywiseai.tracker.domain.service.RuleEngine
import kotlinx.coroutines.flow.first
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Shared processor for SMS transactions. Used by both SmsBroadcastReceiver
 * and OptimizedSmsReaderWorker to ensure consistent transaction processing.
 */
@Singleton
class SmsTransactionProcessor @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val transactionRepository: TransactionRepository,
    private val accountBalanceRepository: AccountBalanceRepository,
    private val cardRepository: CardRepository,
    private val merchantMappingRepository: MerchantMappingRepository,
    private val subscriptionRepository: SubscriptionRepository,
    private val ruleRepository: RuleRepository,
    private val ruleEngine: RuleEngine,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val unrecognizedSmsRepository: UnrecognizedSmsRepository
) {
    companion object {
        private const val TAG = "SmsTransactionProcessor"
    }

    /**
     * Result of processing an SMS message
     */
    data class ProcessingResult(
        val success: Boolean,
        val transactionId: Long? = null,
        val reason: String? = null,
        val outcome: Outcome = Outcome.OTHER
    )

    /** Machine-readable outcome so callers (e.g. the scan worker) can keep stats. */
    enum class Outcome {
        SAVED,
        UPDATED_DUPLICATE,
        SKIPPED_DUPLICATE,
        SKIPPED_EXISTING,
        BLOCKED,
        STORED_FOR_REVIEW,
        NOT_PARSED,
        NO_PARSER,
        ERROR,
        OTHER
    }

    /**
     * Preloaded lookups for bulk scans. The historical-scan worker loads these
     * once and passes them in so a 10k-message scan doesn't pay one merchant
     * mapping + one rule query per message. Real-time callers pass null and
     * the repositories are queried directly.
     */
    data class ScanCaches(
        val merchantCategories: Map<String, String>,
        val rulesByType: Map<TransactionType, List<TransactionRule>>
    )

    /**
     * Parses and saves a transaction from an SMS message.
     *
     * @param sender SMS sender address
     * @param body SMS body text
     * @param timestamp SMS timestamp in milliseconds
     * @return ProcessingResult indicating success/failure and transaction ID
     */
    suspend fun processAndSaveTransaction(
        sender: String,
        body: String,
        timestamp: Long
    ): ProcessingResult {
        try {
            // Some senders are shared by multiple parsers (e.g. M-Pesa
            // Kenya/Tanzania/Mozambique all use "M-Pesa"), so try every parser
            // that handles this sender and use the first whose content parses.
            val parsers = BankParserFactory.getParsers(sender)
            if (parsers.isEmpty()) {
                return processWithGenericParser(sender, body, timestamp)
            }

            // Parse the SMS
            val parsedTransaction = parsers.firstNotNullOfOrNull { it.parse(body, sender, timestamp) }
            if (parsedTransaction == null) {
                return ProcessingResult(
                    false,
                    reason = "Could not parse transaction from SMS",
                    outcome = Outcome.NOT_PARSED
                )
            }

            Log.d(TAG, "Parsed transaction: ${parsedTransaction.amount} from ${parsedTransaction.bankName}")

            // Save the transaction
            return saveParsedTransaction(parsedTransaction, body)
        } catch (e: Exception) {
            Log.e(TAG, "Error processing SMS", e)
            return ProcessingResult(false, reason = e.message, outcome = Outcome.ERROR)
        }
    }

    /**
     * Fallback for senders no registered parser handles. A HIGH-confidence
     * generic parse (explicit currency marker) is saved like any other
     * transaction; a LOW-confidence parse (assumed currency) or a
     * financial-looking message with no extractable amount is stored in the
     * unrecognized-SMS review queue, so unsupported banks surface for manual
     * review instead of vanishing — and guessed currencies never pollute the
     * transactions table.
     */
    private suspend fun processWithGenericParser(
        sender: String,
        body: String,
        timestamp: Long
    ): ProcessingResult {
        val generic = GenericTransactionParser(
            ambiguousCurrencyDefault = userPreferencesRepository.baseCurrency.first()
        )
        if (!generic.canHandle(sender)) {
            return ProcessingResult(
                false,
                reason = "No parser found for sender: $sender",
                outcome = Outcome.NO_PARSER
            )
        }

        val parsed = generic.parse(body, sender, timestamp)
        if (parsed != null && parsed.confidence == ParseConfidence.HIGH) {
            Log.d(TAG, "Generic parser handled message from unknown sender: $sender")
            return saveParsedTransaction(parsed, body)
        }

        // LOW confidence (currency assumed) or verb-with-no-amount: review queue.
        // looksFinancial()/parse() already exclude OTP/verification bodies via
        // SmsPrivacyFilter, so nothing secret reaches the review table.
        if (parsed != null || generic.looksFinancial(body)) {
            return storeForReview(sender, body, timestamp)
        }

        return ProcessingResult(
            false,
            reason = "No parser found for sender: $sender",
            outcome = Outcome.NO_PARSER
        )
    }

    /** Stores a financial-looking but unparseable SMS in the review queue. */
    suspend fun storeForReview(sender: String, body: String, timestamp: Long): ProcessingResult {
        // Redact stray 4-8 digit codes so a live OTP/PIN never lands in the
        // review table in plaintext (this sink is not covered by the
        // transaction-path redaction). Dedupe on the redacted body so the
        // stored value and the existence check stay consistent.
        val safeBody = SmsPrivacyFilter.redact(body)
        if (!unrecognizedSmsRepository.exists(sender, safeBody)) {
            unrecognizedSmsRepository.insert(
                UnrecognizedSmsEntity(
                    sender = sender,
                    smsBody = safeBody,
                    receivedAt = LocalDateTime.ofInstant(
                        Instant.ofEpochMilli(timestamp),
                        ZoneId.systemDefault()
                    )
                )
            )
        }
        return ProcessingResult(
            false,
            reason = "Stored unparsed financial SMS for review",
            outcome = Outcome.STORED_FOR_REVIEW
        )
    }

    /**
     * Saves a parsed transaction to the database with all necessary processing:
     * - Duplicate detection (hash + potential-duplicate replacement)
     * - Merchant mapping
     * - Rule application
     * - Subscription matching
     * - Balance updates
     *
     * This is THE single persistence path for parsed SMS transactions — both
     * the real-time receiver and the historical-scan worker route through it.
     *
     * @param caches preloaded merchant/rule lookups for bulk scans (null →
     *        query repositories per call)
     * @param enqueueWidgetUpdate false during bulk scans, which refresh the
     *        widget once at the end instead of per transaction
     */
    suspend fun saveParsedTransaction(
        parsedTransaction: ParsedTransaction,
        smsBody: String,
        caches: ScanCaches? = null,
        enqueueWidgetUpdate: Boolean = true
    ): ProcessingResult {
        return try {
            // Defensive: LOW-confidence parses carry an assumed currency and
            // must never be inserted (Hard Constraint: money is currency-tagged).
            if (parsedTransaction.confidence == ParseConfidence.LOW) {
                return storeForReview(
                    parsedTransaction.sender,
                    smsBody,
                    parsedTransaction.timestamp
                )
            }

            // Redact OTP-like digit tokens from the body before anything is
            // persisted (transactions.sms_body, account_balance.sms_source).
            val sanitized = parsedTransaction.withRedactedSmsBody()
            val entity = sanitized.toEntity()

            // Check if this transaction was previously deleted by the user
            val existingTransaction = transactionRepository.getTransactionByHash(entity.transactionHash)
            if (existingTransaction != null) {
                if (existingTransaction.isDeleted) {
                    Log.d(TAG, "Skipping previously deleted transaction with hash: ${entity.transactionHash}")
                    return ProcessingResult(
                        false,
                        reason = "Transaction was previously deleted",
                        outcome = Outcome.SKIPPED_EXISTING
                    )
                }
                // Transaction already exists and not deleted - normal deduplication
                Log.d(TAG, "Transaction already exists: ${entity.transactionHash}")
                return ProcessingResult(
                    false,
                    reason = "Duplicate transaction",
                    outcome = Outcome.SKIPPED_EXISTING
                )
            }

            // Check for custom merchant mapping. The caches hold ALL mappings,
            // so a cache miss means "no mapping" — never fall through to the DB.
            val customCategory = if (caches != null) {
                caches.merchantCategories[entity.merchantName]
            } else {
                merchantMappingRepository.getCategoryForMerchant(entity.merchantName)
            }
            val entityWithMapping = if (customCategory != null) {
                Log.d(TAG, "Found custom category mapping: ${entity.merchantName} -> $customCategory")
                entity.copy(category = customCategory)
            } else {
                entity
            }

            // Apply rule engine to the transaction
            val activeRules = if (caches != null) {
                caches.rulesByType[entityWithMapping.transactionType] ?: emptyList()
            } else {
                ruleRepository.getActiveRulesByType(entityWithMapping.transactionType)
            }

            // Check if this transaction should be blocked
            val blockingRule = ruleEngine.shouldBlockTransaction(
                entityWithMapping,
                smsBody,
                activeRules
            )

            if (blockingRule != null) {
                Log.d(TAG, "Transaction blocked by rule: ${blockingRule.name}")
                return ProcessingResult(
                    false,
                    reason = "Blocked by rule: ${blockingRule.name}",
                    outcome = Outcome.BLOCKED
                )
            }

            val (entityWithRules, ruleApplications) = ruleEngine.evaluateRules(
                entityWithMapping,
                smsBody,
                activeRules
            )

            if (ruleApplications.isNotEmpty()) {
                Log.d(TAG, "Applied ${ruleApplications.size} rules to transaction")
            }

            // Check if this transaction matches an active subscription
            val matchedSubscription = subscriptionRepository.matchTransactionToSubscription(
                entityWithRules.merchantName,
                entityWithRules.amount
            )

            val finalEntity = if (matchedSubscription != null) {
                Log.d(TAG, "Transaction matched to active subscription: ${matchedSubscription.merchantName}")
                subscriptionRepository.updateNextPaymentDateAfterCharge(
                    matchedSubscription.id,
                    entityWithRules.dateTime.toLocalDate()
                )
                entityWithRules.copy(isRecurring = true)
            } else {
                entityWithRules
            }

            // Potential-duplicate handling (e.g. bank SMS + GPay notification
            // for the same payment): replace when the incoming row is richer,
            // otherwise skip.
            val duplicate = transactionRepository.findPotentialDuplicates(finalEntity).firstOrNull()
            if (duplicate != null) {
                if (TransactionDeduplication.shouldReplaceWithIncoming(duplicate, finalEntity)) {
                    val replacement = finalEntity.copy(
                        id = duplicate.id,
                        transactionHash = duplicate.transactionHash,
                        isRecurring = duplicate.isRecurring || finalEntity.isRecurring,
                        createdAt = duplicate.createdAt
                    )
                    transactionRepository.updateTransaction(replacement)
                    accountBalanceRepository.deleteBalancesForTransaction(duplicate.id)
                    ruleRepository.deleteRuleApplicationsForTransaction(duplicate.id.toString())
                    saveRuleApplications(duplicate.id, ruleApplications)
                    processBalanceUpdate(sanitized, replacement, duplicate.id)
                    if (enqueueWidgetUpdate) {
                        com.pennywiseai.tracker.widget.RecentTransactionsWidgetUpdateWorker.enqueueOneShot(appContext)
                    }
                    return ProcessingResult(
                        true,
                        transactionId = duplicate.id,
                        outcome = Outcome.UPDATED_DUPLICATE
                    )
                }
                return ProcessingResult(
                    false,
                    reason = "Potential duplicate of transaction ${duplicate.id}",
                    outcome = Outcome.SKIPPED_DUPLICATE
                )
            }

            val rowId = transactionRepository.insertTransaction(finalEntity)
            if (rowId != -1L) {
                Log.d(TAG, "Saved new transaction with ID: $rowId${if (finalEntity.isRecurring) " (Recurring)" else ""}")

                saveRuleApplications(rowId, ruleApplications)

                // Process balance updates
                processBalanceUpdate(sanitized, finalEntity, rowId)

                if (enqueueWidgetUpdate) {
                    com.pennywiseai.tracker.widget.RecentTransactionsWidgetUpdateWorker.enqueueOneShot(appContext)
                }

                return ProcessingResult(true, transactionId = rowId, outcome = Outcome.SAVED)
            } else {
                Log.d(TAG, "Transaction already exists (duplicate): ${entity.transactionHash}")
                return ProcessingResult(
                    false,
                    reason = "Duplicate transaction",
                    outcome = Outcome.SKIPPED_EXISTING
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error saving transaction: ${e.message}")
            return ProcessingResult(false, reason = e.message, outcome = Outcome.ERROR)
        }
    }

    /** Persists rule applications tagged with the owning transaction id. */
    private suspend fun saveRuleApplications(
        transactionId: Long,
        ruleApplications: List<com.pennywiseai.tracker.domain.model.rule.RuleApplication>
    ) {
        if (ruleApplications.isEmpty()) return
        ruleRepository.saveRuleApplications(
            ruleApplications.map { it.copy(transactionId = transactionId.toString()) }
        )
    }

    private suspend fun processBalanceUpdate(
        parsedTransaction: ParsedTransaction,
        entity: TransactionEntity,
        rowId: Long
    ) {
        if (parsedTransaction.accountLast4 == null) {
            // Mobile-money wallets (eMola, M-Pesa Mozambique) have no per-account
            // number — the whole wallet is one account. Derive a single service-level
            // account row from the running balance the SMS carries, so the wallet shows
            // up as an account and counts toward the total balance.
            if (parsedTransaction.isMobileWallet && parsedTransaction.balance != null) {
                upsertWalletBalance(parsedTransaction, entity, rowId)
            }
            return
        }

        val isFromCard = parsedTransaction.isFromCard

        val targetAccountLast4: String? = if (isFromCard) {
            var card = parsedTransaction.accountLast4?.let {
                cardRepository.getCard(parsedTransaction.bankName, it)
            }

            if (card == null) {
                val isCredit = (parsedTransaction.type.toEntityType() == TransactionType.CREDIT)
                parsedTransaction.accountLast4?.let { accountLast4 ->
                    cardRepository.findOrCreateCard(
                        cardLast4 = accountLast4,
                        bankName = parsedTransaction.bankName,
                        isCredit = isCredit
                    )
                }
                card = parsedTransaction.accountLast4?.let {
                    cardRepository.getCard(parsedTransaction.bankName, it)
                }
            }

            if (card == null) {
                Log.w(TAG, "Could not create/find card for ${parsedTransaction.bankName}")
                null
            } else {
                // Update card's balance
                cardRepository.updateCardBalance(
                    cardId = card.id,
                    balance = parsedTransaction.balance,
                    source = parsedTransaction.smsBody.take(200),
                    date = LocalDateTime.ofInstant(
                        Instant.ofEpochMilli(parsedTransaction.timestamp),
                        ZoneId.systemDefault()
                    )
                )

                when {
                    card.cardType == CardType.CREDIT -> parsedTransaction.accountLast4
                    card.cardType == CardType.DEBIT && card.accountLast4 != null -> card.accountLast4
                    else -> parsedTransaction.accountLast4
                }
            }
        } else {
            parsedTransaction.accountLast4
        }

        if (targetAccountLast4 != null) {
            val isCreditCard = (parsedTransaction.type.toEntityType() == TransactionType.CREDIT) ||
                    parsedTransaction.accountLast4?.let {
                        cardRepository.getCard(parsedTransaction.bankName, it)?.cardType
                    } == CardType.CREDIT

            val existingAccount = accountBalanceRepository.getLatestBalance(
                parsedTransaction.bankName,
                targetAccountLast4
            )

            val newBalance = when {
                parsedTransaction.balance != null -> parsedTransaction.balance!!
                isCreditCard -> {
                    val currentBalance = existingAccount?.balance ?: BigDecimal.ZERO
                    currentBalance + parsedTransaction.amount
                }
                existingAccount?.isCreditCard == true && parsedTransaction.type.toEntityType() == TransactionType.INCOME -> {
                    val currentBalance = existingAccount.balance ?: BigDecimal.ZERO
                    (currentBalance - parsedTransaction.amount).max(BigDecimal.ZERO)
                }
                else -> {
                    // SMS doesn't have explicit balance - calculate based on transaction type
                    val currentBalance = existingAccount?.balance ?: BigDecimal.ZERO
                    when (parsedTransaction.type.toEntityType()) {
                        TransactionType.INCOME -> {
                            // Money coming in - add to balance
                            currentBalance + parsedTransaction.amount
                        }
                        TransactionType.EXPENSE, TransactionType.INVESTMENT -> {
                            // Money going out - subtract from balance
                            (currentBalance - parsedTransaction.amount).max(BigDecimal.ZERO)
                        }
                        TransactionType.CREDIT, TransactionType.TRANSFER -> {
                            // Keep existing balance for transfers (complex logic needed)
                            // Credit should be handled above, this is fallback
                            currentBalance
                        }
                    }
                }
            }

            // Credit-card SMS report the AVAILABLE limit, not the total. The UI derives
            // available = creditLimit − balance, so store total = available + outstanding
            // (the post-transaction balance) to keep that math correct. Falls back to the
            // existing stored limit when the SMS carries no limit. (#486)
            val resolvedCreditLimit = if (isCreditCard && parsedTransaction.creditLimit != null) {
                parsedTransaction.creditLimit!! + newBalance
            } else {
                existingAccount?.creditLimit
            }

            val balanceEntity = AccountBalanceEntity(
                bankName = parsedTransaction.bankName,
                accountLast4 = targetAccountLast4,
                balance = newBalance,
                timestamp = entity.dateTime,
                transactionId = if (rowId != -1L) rowId else null,
                creditLimit = resolvedCreditLimit,
                isCreditCard = isCreditCard || (existingAccount?.isCreditCard ?: false),
                smsSource = parsedTransaction.smsBody.take(500),
                sourceType = "TRANSACTION",
                currency = parsedTransaction.currency,
                profileId = existingAccount?.profileId ?: ProfileEntity.PERSONAL_ID,
                alias = existingAccount?.alias,
                lowBalanceThreshold = existingAccount?.lowBalanceThreshold
            )

            accountBalanceRepository.insertBalance(balanceEntity)
            Log.d(TAG, "Saved balance update for ${parsedTransaction.bankName} **$targetAccountLast4")
        }
    }

    /**
     * Derives a single service-level account row for a mobile-money wallet
     * (eMola, M-Pesa Mozambique). These SMS carry the running balance but no
     * per-account number, so the account is keyed on bankName with the
     * [AccountBalanceEntity.WALLET_ACCOUNT_MARKER] sentinel and the balance is
     * taken straight from the SMS (never a card, never credit).
     */
    private suspend fun upsertWalletBalance(
        parsedTransaction: ParsedTransaction,
        entity: TransactionEntity,
        rowId: Long
    ) {
        val balance = parsedTransaction.balance ?: return
        val existingAccount = accountBalanceRepository.getLatestBalance(
            parsedTransaction.bankName,
            AccountBalanceEntity.WALLET_ACCOUNT_MARKER
        )

        val balanceEntity = AccountBalanceEntity(
            bankName = parsedTransaction.bankName,
            accountLast4 = AccountBalanceEntity.WALLET_ACCOUNT_MARKER,
            balance = balance,
            timestamp = entity.dateTime,
            transactionId = if (rowId != -1L) rowId else null,
            creditLimit = null,
            isCreditCard = false,
            smsSource = parsedTransaction.smsBody.take(500),
            sourceType = "TRANSACTION",
            currency = parsedTransaction.currency,
            profileId = existingAccount?.profileId ?: ProfileEntity.PERSONAL_ID,
            alias = existingAccount?.alias,
            lowBalanceThreshold = existingAccount?.lowBalanceThreshold
        )

        accountBalanceRepository.insertBalance(balanceEntity)
        Log.d(TAG, "Saved wallet balance for ${parsedTransaction.bankName}")
    }
}
