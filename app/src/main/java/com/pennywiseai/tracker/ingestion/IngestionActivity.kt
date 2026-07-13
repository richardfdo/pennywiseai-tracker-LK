package com.pennywiseai.tracker.ingestion

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.pennywiseai.tracker.R
import com.pennywiseai.tracker.data.manager.SmsTransactionProcessor
import com.pennywiseai.tracker.data.manager.SmsTransactionProcessor.Outcome
import com.pennywiseai.tracker.data.manager.SmsTransactionProcessor.ProcessingResult
import com.pennywiseai.tracker.data.statement.PdfTextExtractor
import com.pennywiseai.tracker.di.ApplicationScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Vector A of the dual-vector ingestion pipeline: a Share target.
 *
 * Receives [Intent.ACTION_SEND] for `text/plain` and `application/pdf`, extracts
 * the payload to a plain string, and routes it through the unified
 * [SmsTransactionProcessor.processAndSaveTransaction] so `SmsPrivacyFilter`
 * (OTP drop / redaction) and `ParseConfidence` routing (HIGH → save, LOW /
 * financial-looking → review queue) apply automatically — the same guarantees
 * the SMS and notification paths get.
 *
 * Transparent, `noHistory`, finishes immediately (a trampoline). The DB write is
 * handed to the app-lifetime [appScope] so it survives [finish], mirroring
 * `QuickCategoryPickerActivity`.
 *
 * NOTE: the whole shared payload is processed as ONE message, so a multi-row
 * bank-statement PDF yields at most one transaction here. Full statement import
 * (many rows, dedicated parsers) remains the job of the existing Settings →
 * Import Statement flow; this share target is for single receipts / bills /
 * alert texts.
 */
@AndroidEntryPoint
class IngestionActivity : ComponentActivity() {

    @Inject
    lateinit var processor: SmsTransactionProcessor

    // App-lifetime scope so the DB write survives finish() — this activity closes
    // immediately after handing off the extracted text.
    @Inject
    @ApplicationScope
    lateinit var appScope: CoroutineScope

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent?.action != Intent.ACTION_SEND) {
            finish()
            return
        }

        when (intent.type) {
            MIME_TEXT -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
                if (text.isNullOrBlank()) {
                    toastAndFinish(R.string.ingestion_share_empty)
                } else {
                    processAndFinish(text)
                }
            }

            MIME_PDF -> {
                val uri = IntentCompat.getParcelableExtra(
                    intent, Intent.EXTRA_STREAM, Uri::class.java
                )
                if (uri == null) {
                    toastAndFinish(R.string.ingestion_share_empty)
                } else {
                    extractPdfThenFinish(uri)
                }
            }

            else -> toastAndFinish(R.string.ingestion_share_unsupported)
        }
    }

    /**
     * Extracts PDF text on the activity's own [lifecycleScope] so the one-time
     * read grant that `ACTION_SEND` attaches to this task is still valid — only
     * the resulting in-memory string is allowed to cross into [appScope]. The
     * URI is never touched after [finish].
     */
    private fun extractPdfThenFinish(uri: Uri) {
        lifecycleScope.launch {
            val text = try {
                withContext(Dispatchers.IO) { PdfTextExtractor.extractText(this@IngestionActivity, uri) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to extract shared PDF: ${e.message}", e)
                toastAndFinish(R.string.ingestion_share_read_error)
                return@launch
            }
            if (text.isBlank()) {
                toastAndFinish(R.string.ingestion_share_empty)
            } else {
                processAndFinish(text)
            }
        }
    }

    private fun processAndFinish(body: String) {
        val ctx = applicationContext
        appScope.launch {
            val result = try {
                processor.processAndSaveTransaction(
                    SHARED_SENDER, body, System.currentTimeMillis()
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to process shared payload: ${e.message}", e)
                null
            }
            val messageRes =
                if (result != null) resultToMessage(result) else R.string.ingestion_share_read_error
            withContext(Dispatchers.Main) {
                Toast.makeText(ctx, ctx.getString(messageRes), Toast.LENGTH_LONG).show()
            }
        }
        finish()
    }

    private fun toastAndFinish(@StringRes messageRes: Int) {
        Toast.makeText(applicationContext, getString(messageRes), Toast.LENGTH_LONG).show()
        finish()
    }

    companion object {
        private const val TAG = "IngestionActivity"

        /** Synthetic sender for shared payloads. Letters + no '@' so the generic
         *  parser's canHandle() accepts it and unknown-sender routing applies. */
        const val SHARED_SENDER = "SHARED"

        private const val MIME_TEXT = "text/plain"
        private const val MIME_PDF = "application/pdf"
    }
}

/**
 * Pure mapping from a [ProcessingResult] to the string resource of the toast
 * the user sees. Kept top-level and Android-free (resource IDs are plain ints)
 * so it is exercised by JVM unit tests in CI. All strings live in
 * res/values/strings.xml for the Crowdin localization pipeline.
 */
@StringRes
internal fun resultToMessage(result: ProcessingResult): Int = when {
    result.success && result.outcome == Outcome.UPDATED_DUPLICATE -> R.string.ingestion_result_updated
    result.success -> R.string.ingestion_result_added
    result.outcome == Outcome.STORED_FOR_REVIEW -> R.string.ingestion_result_review
    result.outcome == Outcome.SKIPPED_DUPLICATE ||
        result.outcome == Outcome.SKIPPED_EXISTING -> R.string.ingestion_result_duplicate
    result.outcome == Outcome.BLOCKED -> R.string.ingestion_result_blocked
    else -> R.string.ingestion_result_not_found
}
