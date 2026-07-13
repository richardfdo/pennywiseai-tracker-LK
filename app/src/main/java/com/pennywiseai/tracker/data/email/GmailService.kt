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

    /**
     * All message ids matching [query], newest first, following `nextPageToken`
     * across pages so the caller sees the whole match set — not just the first
     * page. Bounded by [maxPages] as a runaway guard.
     */
    suspend fun listMessageIds(
        accessToken: String,
        query: String,
        pageSize: Int,
        maxPages: Int
    ): List<String> {
        val ids = mutableListOf<String>()
        var pageToken: String? = null
        var pages = 0
        do {
            val response = client.get("$BASE_URL/messages") {
                parameter("q", query)
                parameter("maxResults", pageSize)
                pageToken?.let { parameter("pageToken", it) }
                header(HttpHeaders.Authorization, "Bearer $accessToken")
            }
            val root = parseOrThrow(response.status, response.bodyAsText(), "list")
            root["messages"]?.jsonArray?.forEach { el ->
                el.jsonObject["id"]?.jsonPrimitive?.content?.let { ids += it }
            }
            pageToken = root["nextPageToken"]?.jsonPrimitive?.content
            pages++
        } while (pageToken != null && pages < maxPages)
        return ids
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
