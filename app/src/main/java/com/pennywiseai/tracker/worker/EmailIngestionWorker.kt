package com.pennywiseai.tracker.worker

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pennywiseai.tracker.data.manager.SmsTransactionProcessor
import com.pennywiseai.tracker.data.preferences.UserPreferencesRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

/**
 * Vector B of the dual-vector ingestion pipeline: a background email poller.
 *
 * Runs periodically on unmetered Wi-Fi. When it eventually has Gmail access it
 * will pull financial messages and route each body through the unified
 * [SmsTransactionProcessor.processAndSaveTransaction], so `SmsPrivacyFilter` and
 * `ParseConfidence` routing apply exactly as they do for SMS.
 *
 * OAuth2 / Gmail API access is STUBBED in this phase — no account integration
 * exists yet and no new dependencies are introduced. Until a Gmail credential
 * is stored, [doWork] no-ops (returns success immediately). The real polling
 * flow is sketched in comments below the early return.
 */
@HiltWorker
class EmailIngestionWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val processor: SmsTransactionProcessor,
    private val userPreferencesRepository: UserPreferencesRepository
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        // ── OAuth gate (STUB) ────────────────────────────────────────────────
        // No Gmail account can be connected yet, so there is never a stored
        // token. Bail out cheaply until the connect-account feature lands; the
        // periodic schedule stays registered (KEEP) so it starts working with
        // zero re-wiring once a credential exists.
        val hasGmailCredential = false // TODO(email): read stored OAuth token
        if (!hasGmailCredential) {
            Log.i(TAG, "EmailIngestion: no Gmail credential connected — skipping.")
            return Result.success()
        }

        // ── Real polling flow (to be implemented when OAuth lands) ──────────
        // 1. Acquire/refresh an OAuth2 access token for the connected account.
        // 2. Query the Gmail API for candidate threads, e.g.
        //      newer_than:1d (from:{bank/merchant domains} OR subject:{keywords})
        //    FINANCIAL_KEYWORDS / FINANCIAL_SENDER_DOMAINS below seed that query.
        // 3. For each message: extract the plain-text body (and/or PDF
        //    attachments via PdfTextExtractor), then:
        //       val sender = senderFromEmail(fromHeader)   // '@'-free, see below
        //       processor.processAndSaveTransaction(sender, body, epochMillis)
        //    The processor applies the privacy filter + confidence routing, so
        //    OTP/verification mails are dropped and low-confidence parses go to
        //    the review queue automatically.
        // 4. Persist a high-water mark (historyId / last message id) so each run
        //    only fetches new mail. Ambiguous-amount currency is resolved inside
        //    the processor via userPreferencesRepository.baseCurrency.
        //
        // `processor` and `userPreferencesRepository` are injected now so the
        // real implementation needs no constructor change.

        return Result.success()
    }

    companion object {
        private const val TAG = "EmailIngestionWorker"
        private const val WORK_NAME_PERIODIC = "email_ingestion_periodic"
        private const val REPEAT_INTERVAL_HOURS = 6L

        /** Seeds for the future Gmail query (kept here so the stub documents intent). */
        val FINANCIAL_KEYWORDS = listOf(
            "receipt", "invoice", "payment", "transaction", "debited",
            "credited", "statement", "bill", "order confirmation"
        )
        val FINANCIAL_SENDER_DOMAINS = listOf(
            "hdfcbank.net", "icicibank.com", "sbi.co.in", "axisbank.com",
            "combank.lk", "hnb.lk", "boc.lk", "sampath.lk"
        )

        /**
         * Schedules the periodic poll on unmetered Wi-Fi only. Idempotent
         * (KEEP), so calling it on every app start is safe.
         */
        fun enqueuePeriodic(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .build()
            val request = PeriodicWorkRequestBuilder<EmailIngestionWorker>(
                REPEAT_INTERVAL_HOURS, TimeUnit.HOURS
            ).setConstraints(constraints).build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(
                    WORK_NAME_PERIODIC,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
        }

        /** For a future Settings toggle that disconnects email ingestion. */
        fun cancelPeriodic(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME_PERIODIC)
        }
    }
}

/**
 * Derives a parser-friendly sender from an email `From` header. The generic
 * parser rejects any sender containing '@', so we reduce an address to its
 * domain (dropping a leading "mail."/"alerts." style subdomain is left to the
 * caller). A display-name-only header is returned trimmed. Pure + Android-free
 * so CI unit-tests exercise it ahead of the real email flow.
 *
 * Examples:
 *   "HDFC Bank <alerts@hdfcbank.net>" -> "hdfcbank.net"
 *   "alerts@combank.lk"               -> "combank.lk"
 *   "Commercial Bank"                 -> "Commercial Bank"
 */
internal fun senderFromEmail(fromHeader: String): String {
    val trimmed = fromHeader.trim()
    // Prefer the address inside angle brackets if present.
    val address = Regex("<([^>]+)>").find(trimmed)?.groupValues?.get(1)?.trim()
        ?: trimmed
    val atIndex = address.indexOf('@')
    if (atIndex >= 0) {
        val domain = address.substring(atIndex + 1).trim().trimEnd('>')
        if (domain.isNotEmpty()) return domain
    }
    // No address form — fall back to the display name, guaranteed '@'-free.
    return address.substringBefore('<').replace("@", " ").trim()
}
