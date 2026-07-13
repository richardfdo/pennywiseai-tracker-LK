package com.pennywiseai.tracker.data.email

import io.ktor.client.HttpClient
import io.ktor.client.engine.android.Android
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** The stored Gmail credential was rejected (401) — refresh or reconnect. */
class GmailAuthException : IOException("Gmail rejected the access token")

/**
 * Thin Gmail REST client (Ktor — same stack as ExchangeRateProvider). Only the
 * two read-only endpoints the ingestion worker needs; responses are handled as
 * JSON trees so no DTO schema has to track the Gmail API.
 */
@Singleton
class GmailService @Inject constructor() {

    private val client = HttpClient(Android) {
        install(HttpTimeout) {
            requestTimeoutMillis = 30_000
            connectTimeoutMillis = 15_000
        }
    }

    /** Ids of messages matching [query], newest first (Gmail's default order). */
    suspend fun listMessageIds(accessToken: String, query: String, maxResults: Int): List<String> {
        val response = client.get("$BASE_URL/messages") {
            parameter("q", query)
            parameter("maxResults", maxResults)
            header(HttpHeaders.Authorization, "Bearer $accessToken")
        }
        val root = parseOrThrow(response.status, response.bodyAsText(), "list")
        return root["messages"]?.jsonArray
            ?.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.content }
            ?: emptyList()
    }

    /** Full message (headers + MIME payload) for [GmailMessageParser]. */
    suspend fun getMessage(accessToken: String, messageId: String): JsonObject {
        val response = client.get("$BASE_URL/messages/$messageId") {
            parameter("format", "full")
            header(HttpHeaders.Authorization, "Bearer $accessToken")
        }
        return parseOrThrow(response.status, response.bodyAsText(), "get $messageId")
    }

    private fun parseOrThrow(status: HttpStatusCode, body: String, what: String): JsonObject {
        if (status == HttpStatusCode.Unauthorized) throw GmailAuthException()
        if (!status.isSuccess()) throw IOException("Gmail $what failed: $status")
        return Json.parseToJsonElement(body).jsonObject
    }

    companion object {
        private const val BASE_URL = "https://gmail.googleapis.com/gmail/v1/users/me"
    }
}
