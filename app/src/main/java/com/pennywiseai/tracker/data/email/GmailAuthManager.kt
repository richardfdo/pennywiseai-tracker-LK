package com.pennywiseai.tracker.data.email

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.pennywiseai.tracker.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.suspendCancellableCoroutine
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.GrantTypeValues
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenRequest
import net.openid.appauth.TokenResponse
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * OAuth2 for Gmail via AppAuth (Chrome Custom Tabs) — no Play Services, so it
 * works on the fdroid flavor too.
 *
 * SECURITY CONSTRAINT: the token is requested with exactly ONE scope,
 * [GMAIL_READONLY_SCOPE] — read-only mail access, nothing else. The client id
 * comes from BuildConfig.GMAIL_OAUTH_CLIENT_ID (local.properties); with no
 * client id configured the whole feature is inert ([isConfigured] = false).
 */
@Singleton
class GmailAuthManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val tokenStore: GmailTokenStore
) {
    private val clientId: String get() = BuildConfig.GMAIL_OAUTH_CLIENT_ID

    val isConfigured: Boolean get() = clientId.isNotBlank()

    suspend fun isConnected(): Boolean = isConfigured && tokenStore.isConnected()

    private val serviceConfig = AuthorizationServiceConfiguration(
        Uri.parse(AUTH_ENDPOINT),
        Uri.parse(TOKEN_ENDPOINT)
    )

    /** The Custom-Tabs authorization intent for [GmailConnectActivity] to launch. */
    fun authorizationRequestIntent(): Intent {
        val request = AuthorizationRequest.Builder(
            serviceConfig,
            clientId,
            ResponseTypeValues.CODE,
            Uri.parse("${BuildConfig.APPLICATION_ID}$REDIRECT_PATH")
        )
            .setScope(GMAIL_READONLY_SCOPE)
            // Google only issues a refresh token for offline access with an
            // explicit consent prompt.
            .setAdditionalParameters(
                mapOf("access_type" to "offline", "prompt" to "consent")
            )
            .build()

        val service = AuthorizationService(context)
        return try {
            service.getAuthorizationRequestIntent(request)
        } finally {
            service.dispose()
        }
    }

    /**
     * Exchanges the authorization redirect for tokens and persists them.
     * Returns true when the account is connected.
     */
    suspend fun exchangeAuthorizationResponse(data: Intent): Boolean {
        val response = AuthorizationResponse.fromIntent(data)
        if (response == null) {
            val error = AuthorizationException.fromIntent(data)
            Log.w(TAG, "Gmail authorization failed: ${error?.errorDescription ?: "no response"}")
            return false
        }
        return try {
            val token = performTokenRequest(response.createTokenExchangeRequest())
            val accessToken = token.accessToken ?: return false
            tokenStore.saveTokens(accessToken, token.refreshToken, token.accessTokenExpirationTime)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Gmail token exchange failed: ${e.message}")
            false
        }
    }

    /**
     * A currently-valid access token, refreshing through the stored refresh
     * token when the cached one is missing or near expiry. Null when the
     * account is not connected or the refresh fails; a revoked grant clears
     * the stored tokens so the worker goes back to its no-op state.
     */
    suspend fun validAccessToken(): String? {
        if (!isConfigured) return null
        val cached = tokenStore.accessToken()
        if (cached != null &&
            tokenStore.expiresAtMillis() > System.currentTimeMillis() + EXPIRY_MARGIN_MILLIS
        ) {
            return cached
        }

        val refreshToken = tokenStore.refreshToken() ?: return null
        return try {
            val token = performTokenRequest(
                TokenRequest.Builder(serviceConfig, clientId)
                    .setGrantType(GrantTypeValues.REFRESH_TOKEN)
                    .setRefreshToken(refreshToken)
                    .build()
            )
            val accessToken = token.accessToken ?: return null
            tokenStore.saveTokens(
                accessToken,
                token.refreshToken ?: refreshToken,
                token.accessTokenExpirationTime
            )
            accessToken
        } catch (e: AuthorizationException) {
            if (e.type == AuthorizationException.TYPE_OAUTH_TOKEN_ERROR) {
                Log.w(TAG, "Gmail grant revoked — disconnecting: ${e.errorDescription}")
                tokenStore.clearTokens()
            } else {
                Log.w(TAG, "Gmail token refresh failed: ${e.errorDescription}")
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "Gmail token refresh failed: ${e.message}")
            null
        }
    }

    suspend fun disconnect() = tokenStore.clearTokens()

    private suspend fun performTokenRequest(request: TokenRequest): TokenResponse {
        val service = AuthorizationService(context)
        try {
            return suspendCancellableCoroutine { continuation ->
                service.performTokenRequest(request) { response, exception ->
                    when {
                        response != null -> continuation.resume(response)
                        exception != null -> continuation.resumeWithException(exception)
                        else -> continuation.resumeWithException(
                            IllegalStateException("AppAuth returned neither response nor error")
                        )
                    }
                }
            }
        } finally {
            service.dispose()
        }
    }

    companion object {
        private const val TAG = "GmailAuthManager"

        /** The ONLY scope ever requested — read-only Gmail access. */
        const val GMAIL_READONLY_SCOPE = "https://www.googleapis.com/auth/gmail.readonly"

        private const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
        private const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
        private const val REDIRECT_PATH = ":/oauth2redirect"

        /** Refresh when less than a minute of validity remains. */
        private const val EXPIRY_MARGIN_MILLIS = 60_000L
    }
}
