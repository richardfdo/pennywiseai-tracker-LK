package com.pennywiseai.tracker.worker

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pennywiseai.tracker.data.email.GmailAuthManager
import com.pennywiseai.tracker.data.email.GmailAuthException
import com.pennywiseai.tracker.data.email.GmailMessageParser
import com.pennywiseai.tracker.data.email.GmailService
import com.pennywiseai.tracker.data.email.GmailTokenStore
import com.pennywiseai.tracker.data.manager.SmsTransactionProcessor
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

/**
 * Vector B of the dual-vector ingestion pipeline: a background Gmail poller.
 *
 * Runs periodically on unmetered Wi-Fi and pulls messages the user has
 * explicitly labeled for PennyWise (the [GMAIL_LABEL] label — applied manually
 * or by the user's own Gmail filters/inbox rules). Each message body is routed
 * through the unified [SmsTransactionProcessor.processAndSaveTransaction], so
 * `SmsPrivacyFilter` (OTP drop / redaction) and `ParseConfidence` routing
 * (HIGH → save, LOW/financial-looking → review queue) apply exactly as they do
 * for SMS. The sender fed to the pipeline is derived from the From header via
 * [senderFromEmail] and is always '@'-free, as the generic parser requires.
 *
 * Auth is OAuth2 via [GmailAuthManager] (AppAuth / Chrome Custom Tabs),
 * strictly scoped to gmail.readonly. Until a Gmail account is connected —
 * [GmailConnectActivity] — every run is a cheap no-op.
 */
@HiltWorker
class EmailIngestionWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val processor: SmsTransactionProcessor,
    private val gmailAuthManager: GmailAuthManager,
    private val gmailService: GmailService,
    private val gmailTokenStore: GmailTokenStore
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        if (!gmailAuthManager.isConnected()) {
            Log.i(TAG, "EmailIngestion: no Gmail account connected — skipping.")
            return Result.success()
        }

        val accessToken = gmailAuthManager.validAccessToken()
        if (accessToken == null) {
            // Either the grant was revoked (tokens now cleared → future runs
            // no-op) or the refresh hit a transient failure — retry later.
            Log.w(TAG, "EmailIngestion: no valid access token — will retry.")
            return Result.retry()
        }

        return try {
            val watermark = gmailTokenStore.lastSyncInternalDate()
            // Bound the query to mail newer than the watermark (Gmail `after:` is
            // seconds-granular; the per-message millis check below dedupes the
            // boundary second) and page through ALL matches, so a labeled backlog
            // larger than one page is never dropped.
            val query = if (watermark > 0) "$GMAIL_QUERY after:${watermark / 1000}" else GMAIL_QUERY
            val messageIds = gmailService.listMessageIds(accessToken, query, PAGE_SIZE, MAX_PAGES)
            if (messageIds.isEmpty()) return Result.success()

            var newestSeen = watermark
            var processed = 0

            // Gmail lists newest-first; process oldest-first and advance the
            // watermark per message, so a per-run cap leaves the watermark at a
            // safe contiguous point and the remaining (newer) mail is picked up
            // on the next run — no message is ever skipped.
            for (messageId in messageIds.asReversed()) {
                if (processed >= PER_RUN_LIMIT) {
                    Log.i(TAG, "EmailIngestion: hit per-run cap ($PER_RUN_LIMIT); remaining mail drains next run.")
                    break
                }
                val message = gmailService.getMessage(accessToken, messageId)
                val internalDate = GmailMessageParser.internalDate(message) ?: continue
                if (internalDate <= watermark) continue

                val body = GmailMessageParser.extractPlainTextBody(message)
                val from = GmailMessageParser.headerValue(message, "From")
                if (!body.isNullOrBlank() && !from.isNullOrBlank()) {
                    processor.processAndSaveTransaction(
                        sender = senderFromEmail(from),
                        body = body,
                        timestamp = internalDate
                    )
                }
                processed++

                if (internalDate > newestSeen) {
                    newestSeen = internalDate
                    gmailTokenStore.setLastSyncInternalDate(newestSeen)
                }
            }

            Log.i(TAG, "EmailIngestion: processed $processed of ${messageIds.size} labeled messages.")
            Result.success()
        } catch (e: GmailAuthException) {
            // Token went stale mid-run; the next attempt refreshes it.
            Log.w(TAG, "EmailIngestion: access token rejected — retrying.")
            Result.retry()
        } catch (e: Exception) {
            Log.w(TAG, "EmailIngestion failed: ${e.message}")
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "EmailIngestionWorker"
        private const val WORK_NAME_PERIODIC = "email_ingestion_periodic"
        private const val WORK_NAME_ONE_SHOT = "email_ingestion_once"
        private const val REPEAT_INTERVAL_HOURS = 6L
        private const val PAGE_SIZE = 100          // Gmail messages.list page size
        private const val MAX_PAGES = 25           // runaway guard (≤2500 ids/run)
        private const val PER_RUN_LIMIT = 100      // full-message fetches per run

        /** Gmail label the user (or their inbox rules) applies to financial mail. */
        const val GMAIL_LABEL = "PennyWise"

        /** Only explicitly-labeled threads are ever read. */
        private const val GMAIL_QUERY = "label:$GMAIL_LABEL"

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

        /** Immediate run right after the account is connected. */
        fun enqueueOneShot(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<EmailIngestionWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME_ONE_SHOT, ExistingWorkPolicy.REPLACE, request)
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
