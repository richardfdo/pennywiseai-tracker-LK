package com.pennywiseai.tracker.data.email

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Pure helpers over Gmail API `users.messages.get?format=full` JSON. Kept free
 * of Android and network types so JVM unit tests cover the extraction ahead of
 * live Gmail traffic.
 */
object GmailMessageParser {

    /** Value of a payload header (e.g. "From", case-insensitive), or null. */
    fun headerValue(message: JsonObject, name: String): String? =
        message["payload"]?.jsonObject?.get("headers")?.jsonArray
            ?.firstNotNullOfOrNull { header ->
                val obj = header.jsonObject
                val headerName = obj["name"]?.jsonPrimitive?.content
                if (headerName != null && headerName.equals(name, ignoreCase = true)) {
                    obj["value"]?.jsonPrimitive?.content
                } else {
                    null
                }
            }

    /** Gmail internalDate — epoch millis the message was received. */
    fun internalDate(message: JsonObject): Long? =
        message["internalDate"]?.jsonPrimitive?.content?.toLongOrNull()

    /**
     * The message's plain-text body: the first `text/plain` part found by
     * depth-first walk of the MIME tree, falling back to the top-level body of
     * single-part messages. Null when nothing decodable exists.
     */
    fun extractPlainTextBody(message: JsonObject): String? {
        val payload = message["payload"]?.jsonObject ?: return null
        return findPlainText(payload)?.takeIf { it.isNotBlank() }
            ?: fallbackBody(payload)?.takeIf { it.isNotBlank() }
    }

    private fun findPlainText(part: JsonObject): String? {
        val mimeType = part["mimeType"]?.jsonPrimitive?.content ?: ""
        if (mimeType.equals("text/plain", ignoreCase = true)) {
            bodyData(part)?.let { return decodeBase64Url(it) }
        }
        part["parts"]?.jsonArray?.forEach { child ->
            findPlainText(child.jsonObject)?.let { return it }
        }
        return null
    }

    /** Single-part (non-multipart) messages carry the body at the top level. */
    private fun fallbackBody(payload: JsonObject): String? {
        val mimeType = payload["mimeType"]?.jsonPrimitive?.content ?: ""
        if (mimeType.startsWith("multipart", ignoreCase = true)) return null
        return bodyData(payload)?.let { decodeBase64Url(it) }
    }

    private fun bodyData(part: JsonObject): String? =
        part["body"]?.jsonObject?.get("data")?.jsonPrimitive?.content

    internal fun decodeBase64Url(data: String): String? = try {
        String(java.util.Base64.getUrlDecoder().decode(data), Charsets.UTF_8)
    } catch (e: IllegalArgumentException) {
        null
    }
}
