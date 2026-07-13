package com.pennywiseai.tracker.data.email

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

/**
 * Guards [GmailMessageParser] — the pure extraction over Gmail
 * `messages.get?format=full` JSON that feeds the ingestion pipeline.
 */
class GmailMessageParserTest {

    private fun b64(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun message(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `extracts plain text from multipart message`() {
        val body = "Your account was debited with LKR 4,500.00 at KEELLS"
        val msg = message(
            """
            {
              "internalDate": "1770000000000",
              "payload": {
                "mimeType": "multipart/alternative",
                "headers": [
                  {"name": "From", "value": "ComBank <alerts@combank.lk>"},
                  {"name": "Subject", "value": "Transaction alert"}
                ],
                "parts": [
                  {"mimeType": "text/html", "body": {"data": "${b64("<b>html</b>")}"}},
                  {"mimeType": "text/plain", "body": {"data": "${b64(body)}"}}
                ]
              }
            }
            """.trimIndent()
        )

        assertEquals(body, GmailMessageParser.extractPlainTextBody(msg))
        assertEquals("ComBank <alerts@combank.lk>", GmailMessageParser.headerValue(msg, "From"))
        assertEquals("ComBank <alerts@combank.lk>", GmailMessageParser.headerValue(msg, "from"))
        assertEquals(1770000000000L, GmailMessageParser.internalDate(msg))
    }

    @Test
    fun `falls back to top-level body for single-part messages`() {
        val body = "Payment of LKR 890.00 received"
        val msg = message(
            """
            {
              "internalDate": "1770000000001",
              "payload": {
                "mimeType": "text/plain",
                "headers": [{"name": "From", "value": "alerts@hnb.lk"}],
                "body": {"data": "${b64(body)}"}
              }
            }
            """.trimIndent()
        )
        assertEquals(body, GmailMessageParser.extractPlainTextBody(msg))
    }

    @Test
    fun `multipart with no text part yields null`() {
        val msg = message(
            """
            {
              "payload": {
                "mimeType": "multipart/mixed",
                "parts": [
                  {"mimeType": "application/pdf", "body": {"attachmentId": "abc"}}
                ]
              }
            }
            """.trimIndent()
        )
        assertNull(GmailMessageParser.extractPlainTextBody(msg))
    }

    @Test
    fun `missing header and unparseable date yield null`() {
        val msg = message("""{"payload": {"mimeType": "text/plain"}}""")
        assertNull(GmailMessageParser.headerValue(msg, "From"))
        assertNull(GmailMessageParser.internalDate(msg))
    }

    @Test
    fun `invalid base64 body data yields null`() {
        assertNull(GmailMessageParser.decodeBase64Url("!!! not base64 !!!"))
    }
}
