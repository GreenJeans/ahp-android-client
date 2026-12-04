package dev.ahpclient.push

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * What one opened push message says, as `@ahpd/push` 0.16 writes it: `{ title, body, data: { uri, kind } }`. Title and body are clamped for the
 * notification shade; [uri] is kept only when it looks like a session address, and is opened later only if the host it came from lists it.
 */
data class PushNotice(val title: String, val body: String, val uri: String?, val needsInput: Boolean) {
    companion object {
        /** As a finished-session notification's title is clamped. */
        const val MAX_TITLE = 120
        const val MAX_BODY = 240
        const val MAX_URI = 2_048

        /** What is shown when a message cannot be opened or read: fixed words, never anything of the message. */
        const val PLACEHOLDER_TITLE = "Hostline: a session needs you"

        /** `kind` for a session that needs a person; `idle` is one that completed or failed. */
        const val KIND_NEEDS_INPUT = "needsInput"

        private val json = Json { ignoreUnknownKeys = true }

        /** A notice from [plain], the opened message, or null when it is not one. Never throws. */
        fun parse(plain: ByteArray): PushNotice? {
            val obj = try {
                json.parseToJsonElement(plain.decodeToString()) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return null
            val title = text(obj["title"])?.let(::clean)?.takeIf { it.isNotEmpty() } ?: return null
            val body = text(obj["body"])?.let(::clean).orEmpty()
            val data = obj["data"] as? JsonObject
            val uri = text(data?.get("uri"))?.takeIf(::isSessionUri)
            val kind = text(data?.get("kind"))
            return PushNotice(clamp(title, MAX_TITLE), clamp(body, MAX_BODY), uri, needsInput = kind == KIND_NEEDS_INPUT)
        }

        /**
         * Whether [uri] can be a session's address: a scheme and a path, no whitespace or control characters, and not a scheme that is a
         * web or device address. It is only ever compared with the addresses the host lists, never opened, so this keeps out the obvious only.
         */
        fun isSessionUri(uri: String): Boolean {
            if (uri.isEmpty() || uri.length > MAX_URI) return false
            if (uri.any { it.isWhitespace() || it.isISOControl() }) return false
            val scheme = uri.substringBefore(':', missingDelimiterValue = "")
            if (scheme.isEmpty() || !scheme[0].isLetter() || !scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) return false
            return scheme.lowercase() !in REFUSED_SCHEMES && uri.length > scheme.length + 1
        }

        private val REFUSED_SCHEMES = setOf("http", "https", "javascript", "intent", "file", "content", "data", "push", "x-ahpd-push", "mailto", "tel", "sms")

        private fun text(element: kotlinx.serialization.json.JsonElement?): String? = (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        /** One line: control characters become spaces and runs of space close up. */
        private fun clean(value: String): String = value.map { if (it.isISOControl()) ' ' else it }.joinToString("").replace(Regex("\\s+"), " ").trim()

        private fun clamp(value: String, max: Int): String = if (value.length <= max) value else value.take(max - 1).trimEnd() + "…"
    }
}
