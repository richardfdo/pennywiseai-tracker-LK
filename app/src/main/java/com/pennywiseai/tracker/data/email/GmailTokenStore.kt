package com.pennywiseai.tracker.data.email

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

private val Context.gmailAuthDataStore by preferencesDataStore(name = "gmail_auth")

/**
 * Persistence for the Gmail OAuth tokens and the ingestion sync watermark.
 *
 * The token is scoped to gmail.readonly only, which bounds the blast radius of
 * a leak; moving this store onto an encrypted backend is a worthwhile
 * follow-up, but DataStore keeps it consistent with the rest of the app's
 * preference storage today.
 */
@Singleton
class GmailTokenStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private object Keys {
        val ACCESS_TOKEN = stringPreferencesKey("access_token")
        val REFRESH_TOKEN = stringPreferencesKey("refresh_token")
        val EXPIRES_AT_MILLIS = longPreferencesKey("expires_at_millis")
        val LAST_SYNC_INTERNAL_DATE = longPreferencesKey("last_sync_internal_date")
    }

    suspend fun accessToken(): String? =
        context.gmailAuthDataStore.data.first()[Keys.ACCESS_TOKEN]

    suspend fun refreshToken(): String? =
        context.gmailAuthDataStore.data.first()[Keys.REFRESH_TOKEN]

    suspend fun expiresAtMillis(): Long =
        context.gmailAuthDataStore.data.first()[Keys.EXPIRES_AT_MILLIS] ?: 0L

    /** internalDate (epoch millis) of the newest Gmail message already ingested. */
    suspend fun lastSyncInternalDate(): Long =
        context.gmailAuthDataStore.data.first()[Keys.LAST_SYNC_INTERNAL_DATE] ?: 0L

    suspend fun isConnected(): Boolean = refreshToken() != null

    suspend fun saveTokens(accessToken: String, refreshToken: String?, expiresAtMillis: Long?) {
        context.gmailAuthDataStore.edit { prefs ->
            prefs[Keys.ACCESS_TOKEN] = accessToken
            refreshToken?.let { prefs[Keys.REFRESH_TOKEN] = it }
            // Google access tokens live ~1h; assume 55 min when the response
            // carries no explicit expiry so we refresh early rather than late.
            prefs[Keys.EXPIRES_AT_MILLIS] =
                expiresAtMillis ?: (System.currentTimeMillis() + 55L * 60 * 1000)
        }
    }

    suspend fun setLastSyncInternalDate(internalDate: Long) {
        context.gmailAuthDataStore.edit { prefs ->
            prefs[Keys.LAST_SYNC_INTERNAL_DATE] = internalDate
        }
    }

    /** Disconnect: drop tokens (keeps the sync watermark for a future reconnect). */
    suspend fun clearTokens() {
        context.gmailAuthDataStore.edit { prefs ->
            prefs.remove(Keys.ACCESS_TOKEN)
            prefs.remove(Keys.REFRESH_TOKEN)
            prefs.remove(Keys.EXPIRES_AT_MILLIS)
        }
    }
}
