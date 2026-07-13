package com.pennywiseai.tracker.ingestion

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.lifecycle.lifecycleScope
import com.pennywiseai.tracker.R
import com.pennywiseai.tracker.data.email.GmailAuthManager
import com.pennywiseai.tracker.worker.EmailIngestionWorker
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Launches the AppAuth (Chrome Custom Tabs) consent flow for the strictly
 * read-only Gmail scope and stores the resulting tokens. Transparent trampoline
 * like [IngestionActivity]; start it with [intent] (e.g. from a future
 * Settings → "Connect Gmail" row). On success it kicks an immediate ingestion
 * run so the user sees results without waiting for the 6-hour period.
 */
@AndroidEntryPoint
class GmailConnectActivity : ComponentActivity() {

    @Inject
    lateinit var gmailAuthManager: GmailAuthManager

    private val authLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (data == null) {
            toastAndFinish(R.string.gmail_connect_failed)
        } else {
            lifecycleScope.launch {
                val connected = gmailAuthManager.exchangeAuthorizationResponse(data)
                if (connected) {
                    EmailIngestionWorker.enqueueOneShot(applicationContext)
                    toastAndFinish(R.string.gmail_connect_success)
                } else {
                    toastAndFinish(R.string.gmail_connect_failed)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!gmailAuthManager.isConfigured) {
            toastAndFinish(R.string.gmail_connect_not_configured)
            return
        }
        authLauncher.launch(gmailAuthManager.authorizationRequestIntent())
    }

    private fun toastAndFinish(@StringRes messageRes: Int) {
        Toast.makeText(applicationContext, getString(messageRes), Toast.LENGTH_LONG).show()
        finish()
    }

    companion object {
        fun intent(context: Context): Intent = Intent(context, GmailConnectActivity::class.java)
    }
}
