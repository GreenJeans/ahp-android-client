package dev.ahpclient.clienttools

import dev.ahpclient.phone.DecisionOutcome
import dev.ahpclient.phone.GateRow
import dev.ahpclient.phone.PhoneDecider
import dev.ahpclient.phone.PhoneDecision
import dev.ahpclient.phone.PhoneDecisionRequest
import dev.ahpclient.phone.Refusal
import dev.ahpclient.phone.RowDecision
import dev.ahpclient.platform.currentTimeMillis
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * The three tools Phase A offers an agent session (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, section 5):
 * phone_presence, phone_notify and phone_request_decision. Everything that touches the device (the presence setting, a notification,
 * the decision screen, the signing key) is behind a small interface, so this file holds the rules and the screens plug in.
 *
 * What an agent sends here is untrusted: the model may have been steered by text it read. So the rules sit on the phone, not on the host:
 * text is shown as plain text, a link may only open a session, notifications are rate limited, and a gate's rows are checked against
 * their hash before the person sees them.
 */

/** Where the person says they are. A setting they choose; nothing here reads a sensor. */
enum class Presence(val wire: String) {
    AT_DESK("at_desk"),
    AWAY("away"),
    DO_NOT_DISTURB("do_not_disturb"),
}

data class PresenceReading(val state: Presence, val sinceEpochMillis: Long)

fun interface PresenceSource {
    suspend fun current(): PresenceReading
}

/** Shows a notification. [sessionLink] is null or a link that passed the check, and is the only action a notification may carry. Returns whether it was shown. */
fun interface Notifier {
    suspend fun show(title: String, body: String, sessionLink: String?): Boolean
}

/**
 * Puts a gate on screen and waits for the person. Returns one decision per row, or null if they dismissed it. The rows have already been
 * checked against their hash; the biometric check happens when the decision is signed, not here.
 */
fun interface DecisionPrompter {
    suspend fun ask(request: PhoneDecisionRequest): List<RowDecision>?
}

/** At most [max] in any [windowMillis]. Not thread-safe: tools run one at a time. */
class NotifyLimiter(private val max: Int, private val windowMillis: Long, private val nowMillis: () -> Long) {
    private val times = ArrayDeque<Long>()

    fun tryAcquire(): Boolean {
        val now = nowMillis()
        while (times.isNotEmpty() && now - times.first() >= windowMillis) times.removeFirst()
        if (times.size >= max) return false
        times.addLast(now)
        return true
    }
}

/**
 * The tools for one session. Make one per session and do not share it: its rate limit counts that session's notifications (M13).
 * [isSessionLink] decides which links a notification may open; the default accepts only `agent-host-session://ahp-session/<id>`.
 */
class PhoneTools(
    private val presence: PresenceSource,
    private val notifier: Notifier,
    private val prompter: DecisionPrompter,
    private val decider: PhoneDecider,
    private val nowMillis: () -> Long = ::currentTimeMillis,
    private val isSessionLink: (String) -> Boolean = { SESSION_LINK.matches(it) },
    private val limiter: NotifyLimiter = NotifyLimiter(NOTIFY_MAX, NOTIFY_WINDOW_MS, nowMillis),
    /** Whether this phone has a decision key that can sign now. With none, a gate is refused before the person is asked to decide something that cannot be signed. */
    private val canSign: () -> Boolean = { true },
) {
    // All three are tools the person agreed to by turning Provide tools on, none reads a sensor (spec 5.3), so the host's confirmation is answered here.
    fun tools(): List<ClientTool> = listOf(presenceTool(), notifyTool(), decisionTool())

    private fun presenceTool() = ClientTool(
        name = "phone_presence",
        title = "Phone presence",
        description = "Says whether the user has marked themselves at their desk, away or do-not-disturb on their phone. It is a setting the user chooses, not a reading from a sensor.",
        inputSchema = schema(emptyMap(), emptyList()),
        confirmsItself = true,
    ) {
        val reading = presence.current()
        val since = try {
            PhoneDecision.timestamp(reading.sinceEpochMillis)
        } catch (_: Exception) {
            null
        }
        ClientToolResult.Success(
            buildJsonObject {
                put("state", reading.state.wire)
                if (since != null) put("since", since)
                put("attached", true)
            }.toString(),
            pastTense = "Read the phone's presence",
        )
    }

    private fun notifyTool() = ClientTool(
        name = "phone_notify",
        title = "Notify the user's phone",
        description = "Shows the user a short plain-text notification on their phone. Use it for something they should come back for, not for progress. At most $NOTIFY_MAX in $NOTIFY_WINDOW_MINUTES minutes; a notification can only open a session, so sessionLink must be an agent-host-session link.",
        inputSchema = schema(
            mapOf("title" to stringProperty(), "body" to stringProperty(), "sessionLink" to stringProperty()),
            listOf("title", "body"),
        ),
        confirmsItself = true,
    ) { input ->
        val title = plain(input.string("title") ?: "", MAX_TITLE, keepNewlines = false)
        val body = plain(input.string("body") ?: "", MAX_BODY, keepNewlines = true)
        val link = input["sessionLink"]
        val sessionLink = when {
            link == null || link is JsonNull -> null
            link is JsonPrimitive && link.isString && isSessionLink(link.content) -> link.content
            else -> return@ClientTool ClientToolResult.Failure("sessionLink must be a link to a session")
        }
        if (title.isEmpty() || body.isEmpty()) return@ClientTool ClientToolResult.Failure("a notification needs a title and a body")
        if (!limiter.tryAcquire()) {
            return@ClientTool ClientToolResult.Success(
                buildJsonObject { put("delivered", false); put("reason", "rate_limited") }.toString(),
                pastTense = "Did not notify the phone: rate limited",
            )
        }
        val delivered = notifier.show(title, body, sessionLink)
        ClientToolResult.Success(buildJsonObject { put("delivered", delivered) }.toString(), pastTense = if (delivered) "Notified the phone" else "Did not notify the phone")
    }

    private fun decisionTool() = ClientTool(
        name = "phone_request_decision",
        title = "Ask the user to decide a gate on their phone",
        description = "Shows a gate opened with gate_open_phone on the user's phone and waits for them to decide each row and confirm with their fingerprint or face. " +
            "Pass exactly the gateId, title, rows, rowsHash, challenge and expiresAt that gate_open_phone returned; changed rows are refused. " +
            "A status of signed returns the signed decision: pass it unchanged to gate_submit_phone_decision. Any other status (declined, timeout) or an error means no decision: leave the gate open and use the typed reply.",
        inputSchema = schema(
            mapOf(
                "gateId" to stringProperty(),
                "title" to stringProperty(),
                "rows" to buildJsonObject {
                    put("type", "array")
                    put(
                        "items",
                        buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject { for (n in listOf("id", "summary", "detail", "source")) put(n, stringProperty()) })
                            put("required", JsonArray(listOf(JsonPrimitive("id"), JsonPrimitive("summary"))))
                        },
                    )
                },
                "rowsHash" to stringProperty(),
                "challenge" to stringProperty(),
                "expiresAt" to stringProperty(),
            ),
            listOf("gateId", "title", "rows", "rowsHash", "challenge", "expiresAt"),
        ),
        confirmsItself = true,
    ) { input -> decide(input) }

    private suspend fun decide(input: JsonObject): ClientToolResult {
        val request = try {
            parseRequest(input)
        } catch (e: IllegalArgumentException) {
            return ClientToolResult.Failure(e.message ?: "the request is not in the form phone_request_decision takes")
        }
        // The agent relayed these rows. They are checked here, before the person sees them, against the hash the gate store computed.
        if (PhoneDecision.rowsHash(request.rows) != request.rowsHash) return ClientToolResult.Failure(refusal(Refusal.ROWS_CHANGED))
        val now = nowMillis()
        val expires = request.expiresAtEpochMillis ?: return ClientToolResult.Failure("expiresAt is missing")
        if (now >= expires) return ClientToolResult.Failure(refusal(Refusal.EXPIRED))
        if (!canSign()) return ClientToolResult.Failure("This phone has no usable decision key, so nothing was shown. Pair it again in the app's settings (no_key).")

        val asked = withTimeoutOrNull(minOf(DECISION_TIMEOUT_MS, expires - now)) { Asked(prompter.ask(request)) }
            ?: return status("timeout", "The user did not decide in time")
        val choices = asked.choices ?: return status("declined", "The user dismissed the gate")
        return when (val outcome = decider.decide(request, choices)) {
            is DecisionOutcome.Signed -> {
                val a = outcome.answer
                ClientToolResult.Success(
                    buildJsonObject {
                        put("status", "signed")
                        put("gateId", a.gateId)
                        put("keyId", a.keyId)
                        put("decidedAt", a.decidedAt)
                        put("signature", a.signature)
                        put(
                            "decisions",
                            JsonArray(
                                a.decisions.map { d ->
                                    buildJsonObject {
                                        put("rowId", d.rowId)
                                        put("action", d.action.wire)
                                        if (d.note != null) put("note", d.note)
                                    }
                                },
                            ),
                        )
                    }.toString(),
                    pastTense = "The user decided the gate on their phone",
                )
            }
            is DecisionOutcome.Refused -> ClientToolResult.Failure(refusal(outcome.reason))
            DecisionOutcome.Declined -> status("declined", "The user declined on the phone")
        }
    }

    private class Asked(val choices: List<RowDecision>?)

    private fun status(value: String, pastTense: String) =
        ClientToolResult.Success(buildJsonObject { put("status", value) }.toString(), pastTense = pastTense)

    private fun refusal(reason: Refusal): String = when (reason) {
        Refusal.ROWS_CHANGED -> "The rows do not match the hash the gate was opened with, so nothing was shown or signed (rows_changed)."
        Refusal.EXPIRED -> "The gate has expired, so nothing was signed (expired)."
        Refusal.INCOMPLETE -> "The decisions did not cover every row once (incomplete)."
        Refusal.EDIT_NEEDS_NOTE -> "An edit needs a note (edit_needs_note)."
        Refusal.INVALID -> "A field is not in a form the gate store accepts, so nothing was signed (invalid)."
    }

    private fun parseRequest(input: JsonObject): PhoneDecisionRequest {
        val rowsJson = input["rows"] as? JsonArray ?: throw IllegalArgumentException("rows must be a list")
        require(rowsJson.isNotEmpty()) { "rows is empty" }
        require(rowsJson.size <= PhoneDecision.MAX_ROWS) { "more than ${PhoneDecision.MAX_ROWS} rows" }
        val rows = rowsJson.map { element ->
            val row = element as? JsonObject ?: throw IllegalArgumentException("each row must be an object")
            GateRow(
                id = row.string("id") ?: throw IllegalArgumentException("a row has no id"),
                summary = row.string("summary") ?: throw IllegalArgumentException("a row has no summary"),
                detail = row.optionalString("detail"),
                source = row.optionalString("source"),
            )
        }
        val expiresAt = input.string("expiresAt") ?: throw IllegalArgumentException("expiresAt is missing")
        val expires = PhoneDecision.parseTimestamp(expiresAt) ?: throw IllegalArgumentException("expiresAt is not a timestamp like 2026-11-08T17:50:12.345Z")
        return PhoneDecisionRequest(
            gateId = input.string("gateId") ?: throw IllegalArgumentException("gateId is missing"),
            title = plain(input.string("title") ?: "", MAX_GATE_TITLE, keepNewlines = false).ifEmpty { "Nexus approval" },
            rows = rows,
            rowsHash = input.string("rowsHash") ?: throw IllegalArgumentException("rowsHash is missing"),
            challenge = input.string("challenge") ?: throw IllegalArgumentException("challenge is missing"),
            expiresAtEpochMillis = expires,
        )
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Absent or null is no value (a model often relays an absent field as null, and the hash counts both as empty); anything else that is not text is an error. */
    private fun JsonObject.optionalString(key: String): String? {
        val value = this[key] ?: return null
        if (value is JsonNull) return null
        if (value is JsonPrimitive && value.isString) return value.content
        throw IllegalArgumentException("$key must be text")
    }

    private fun stringProperty(): JsonObject = buildJsonObject { put("type", "string") }

    private fun schema(properties: Map<String, JsonObject>, required: List<String>): JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { for ((name, value) in properties) put(name, value) })
        put("required", JsonArray(required.map { JsonPrimitive(it) }))
    }

    companion object {
        const val DECISION_TIMEOUT_MS = 600_000L
        const val NOTIFY_MAX = 5
        const val NOTIFY_WINDOW_MS = 600_000L
        private const val NOTIFY_WINDOW_MINUTES = NOTIFY_WINDOW_MS / 60_000
        private const val MAX_TITLE = 80
        private const val MAX_BODY = 400
        private const val MAX_GATE_TITLE = 120
        private val SESSION_LINK = Regex("^agent-host-session://ahp-session/[A-Za-z0-9._-]{1,128}$")

        /**
         * Text for a notification or a title as the person will see it: control characters and the characters that reorder or hide text
         * (the bidirectional marks and overrides) are removed, a tab becomes a space, newlines are kept only if [keepNewlines], and it is cut to [max]
         * characters without splitting a surrogate pair. No markup is interpreted anywhere it is shown.
         */
        fun plain(text: String, max: Int, keepNewlines: Boolean): String {
            val out = StringBuilder()
            for (c in text) {
                when {
                    c == '\n' -> if (keepNewlines) out.append('\n') else out.append(' ')
                    c == '\t' -> out.append(' ')
                    c < ' ' || c in '\u007F'..'\u009F' -> Unit
                    c == '\u200E' || c == '\u200F' || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069' -> Unit
                    else -> out.append(c)
                }
            }
            var result = out.toString().trim()
            if (result.length > max) {
                result = result.substring(0, max)
                if (result.last().isHighSurrogate()) result = result.dropLast(1)
                result = result.trimEnd()
            }
            return result
        }
    }
}
