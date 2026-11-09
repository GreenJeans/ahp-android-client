package dev.ahpclient.phone

import dev.ahpclient.platform.base64Encode
import dev.ahpclient.platform.base64UrlEncodeNoPad
import dev.ahpclient.platform.currentTimeMillis
import dev.ahpclient.platform.sha256

/*
 * Deciding a Nexus approval gate on this phone (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5.1 and M10).
 *
 * The gate store hands the phone a gate (its rows, their hash and a one-time challenge) through the agent. The person decides each
 * row here, and the phone signs a short text that binds the gate id, the challenge, the row hash, the time and every decision, with
 * a key that never leaves the device. The store checks that signature, so the agent can pass the decision on but not change it.
 *
 * Everything in this file must produce the same bytes as `mcp-servers/ado-gap/src/gates/phone-proof.ts` and `store.ts` (`hashRows`) in
 * the nexus repo. `PhoneDecisionTest` holds the two fixtures that pin that: `phone-decision-v1.json` and `rows-hash-vectors-v1.json`,
 * copied from `mcp-servers/ado-gap/test-fixtures/`.
 */

/** One row of an approval gate, as the gate store holds it. */
data class GateRow(val id: String, val summary: String, val detail: String? = null, val source: String? = null)

enum class GateAction(val wire: String) {
    APPLY("apply"),
    SKIP("skip"),
    EDIT("edit"),
}

/** The person's decision for one row. A note is required for an edit and optional for the others. */
data class RowDecision(val rowId: String, val action: GateAction, val note: String? = null)

/** A field is not in the form the gate store accepts, so the text cannot be signed. */
class PhoneDecisionException(message: String) : Exception(message)

object PhoneDecision {
    const val VERSION = "nexus-phone-decision/v1"
    const val MAX_ROWS = 50
    const val MAX_TEXT = 2000

    private const val HEX = "0123456789abcdef"
    private const val DAY_MS = 86_400_000L
    private const val MAX_EPOCH_MILLIS = 253_402_300_799_999L
    private val GATE_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val ROW_ID = Regex("^[A-Za-z0-9_-]{1,32}$")
    private val HEX_32_BYTES = Regex("^[0-9a-f]{64}$")
    private val TIMESTAMP = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,3})?Z$")

    /**
     * The gate's row hash: the lowercase hex SHA-256 of what JavaScript's `JSON.stringify` makes of `[[id, summary, detail ?? "", source ?? ""], ...]`.
     * The store computes it that way, so the escaping here is JavaScript's, not a general JSON writer's (see [jsonString]).
     */
    fun rowsHash(rows: List<GateRow>): String {
        val json = rows.joinToString(separator = ",", prefix = "[", postfix = "]") { row ->
            listOf(row.id, row.summary, row.detail ?: "", row.source ?: "").joinToString(separator = ",", prefix = "[", postfix = "]") { jsonString(it) }
        }
        return hex(sha256(json.encodeToByteArray()))
    }

    /**
     * The exact text the phone signs, UTF-8, every line ending in a newline: the version line, then `gate`, `challenge`, `rows` and `at`
     * lines, then one `rowId TAB action TAB note` line per row in the gate's row order, the note as base64url without padding or empty.
     * Refuses anything the store would refuse, so what is signed is always accepted in form.
     */
    fun signedText(gateId: String, challenge: String, rowsHash: String, decidedAt: String, decisions: List<RowDecision>): String {
        if (!GATE_ID.matches(gateId)) throw PhoneDecisionException("gateId is not in the expected form")
        if (!HEX_32_BYTES.matches(challenge)) throw PhoneDecisionException("challenge is not in the expected form")
        if (!HEX_32_BYTES.matches(rowsHash)) throw PhoneDecisionException("rowsHash is not in the expected form")
        if (!isTimestamp(decidedAt)) throw PhoneDecisionException("decidedAt is not in the expected form")
        if (decisions.isEmpty() || decisions.size > MAX_ROWS) throw PhoneDecisionException("decisions must hold 1-$MAX_ROWS items")
        val seen = HashSet<String>()
        val lines = decisions.map { d ->
            if (!ROW_ID.matches(d.rowId)) throw PhoneDecisionException("rowId is not in the expected form")
            if (!seen.add(d.rowId)) throw PhoneDecisionException("duplicate row id ${d.rowId}")
            "${d.rowId}\t${d.action.wire}\t${noteField(d.rowId, d.note)}"
        }
        return (listOf(VERSION, "gate $gateId", "challenge $challenge", "rows $rowsHash", "at $decidedAt") + lines).joinToString("\n") + "\n"
    }

    /** The key's id: the first 32 hex characters of the SHA-256 of its SPKI DER. The gate server derives the same. */
    fun keyId(publicKeySpki: ByteArray): String = hex(sha256(publicKeySpki)).take(32)

    /** What the person compares with `tools/phone-pair.mjs`: the key id in capitals, four characters at a time. */
    fun fingerprint(keyId: String): String = keyId.uppercase().chunked(4).joinToString(" ")

    /**
     * A time in the form the store accepts, `YYYY-MM-DDTHH:mm:ss.SSSZ`, always with three fractional digits. The platform's own
     * `Instant.toString()` can print six or nine, which the store refuses.
     */
    fun timestamp(epochMillis: Long): String {
        if (epochMillis < 0 || epochMillis > MAX_EPOCH_MILLIS) throw PhoneDecisionException("the time is outside the years 1970 to 9999")
        val days = epochMillis.floorDiv(DAY_MS)
        val msOfDay = epochMillis.mod(DAY_MS)
        // Civil date from days since 1970-01-01 (H. Hinnant's algorithm).
        val z = days + 719_468
        val era = z / 146_097
        val doe = z - era * 146_097
        val yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val day = doy - (153 * mp + 2) / 5 + 1
        val month = if (mp < 10) mp + 3 else mp - 9
        val year = yoe + era * 400 + if (month <= 2) 1 else 0
        val hour = msOfDay / 3_600_000
        val minute = msOfDay / 60_000 % 60
        val second = msOfDay / 1_000 % 60
        val milli = msOfDay % 1_000
        return "${pad(year, 4)}-${pad(month, 2)}-${pad(day, 2)}T${pad(hour, 2)}:${pad(minute, 2)}:${pad(second, 2)}.${pad(milli, 3)}Z"
    }

    /** The inverse of [timestamp]: epoch milliseconds from `YYYY-MM-DDTHH:mm:ss(.S to .SSS)Z`, or null for anything else, including a date that does not exist. */
    fun parseTimestamp(text: String): Long? {
        if (!TIMESTAMP.matches(text)) return null
        val year = text.substring(0, 4).toLong()
        val month = text.substring(5, 7).toLong()
        val day = text.substring(8, 10).toLong()
        val hour = text.substring(11, 13).toLong()
        val minute = text.substring(14, 16).toLong()
        val second = text.substring(17, 19).toLong()
        val fraction = if (text.length > 20) text.substring(20, text.length - 1).padEnd(3, '0') else "000"
        if (month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 59) return null
        // Days since 1970-01-01 from a civil date (H. Hinnant's algorithm, the inverse of the one in [timestamp]).
        val y = if (month <= 2) year - 1 else year
        val era = y.floorDiv(400)
        val yoe = y - era * 400
        val mp = if (month > 2) month - 3 else month + 9
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        val days = era * 146_097 + doe - 719_468
        val epoch = days * DAY_MS + hour * 3_600_000 + minute * 60_000 + second * 1_000 + fraction.toLong()
        // A day that does not exist (31 February) rolls over into the next month, so it no longer reads back as the same text.
        return if (epoch in 0..MAX_EPOCH_MILLIS && timestamp(epoch) == "${text.substring(0, 19)}.${fraction}Z") epoch else null
    }

    /**
     * The string as JavaScript's `JSON.stringify` writes it: `"` and `\` escaped; backspace, form feed, newline, return and tab as `\b \f \n \r \t`;
     * any other character below U+0020 as lowercase `\u00xx`; a lone surrogate as lowercase `\udxxx`. Everything else is left as it is, including `/`,
     * DEL (U+007F), U+2028 and U+2029, and every character outside the first plane (a surrogate pair is kept whole).
     */
    internal fun jsonString(value: String): String {
        val out = StringBuilder(value.length + 2)
        out.append('"')
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\b' -> out.append("\\b")
                c == '\u000C' -> out.append("\\f")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c < ' ' -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                c.isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate() -> {
                    out.append(c).append(value[i + 1])
                    i++
                }
                c.isSurrogate() -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else -> out.append(c)
            }
            i++
        }
        out.append('"')
        return out.toString()
    }

    internal fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return out.toString()
    }

    /** True for a time the store accepts: the exact form, with every field in range. */
    private fun isTimestamp(value: String): Boolean {
        if (!TIMESTAMP.matches(value)) return false
        val month = value.substring(5, 7).toInt()
        val day = value.substring(8, 10).toInt()
        val hour = value.substring(11, 13).toInt()
        val minute = value.substring(14, 16).toInt()
        val second = value.substring(17, 19).toInt()
        return month in 1..12 && day in 1..31 && hour in 0..23 && minute in 0..59 && second in 0..59
    }

    private fun noteField(rowId: String, note: String?): String {
        if (note.isNullOrEmpty()) return ""
        if (note.length > MAX_TEXT || hasLoneSurrogate(note)) throw PhoneDecisionException("note for row $rowId is not valid text of at most $MAX_TEXT characters")
        return base64UrlEncodeNoPad(note.encodeToByteArray())
    }

    /** UTF-8 would replace a lone surrogate, so two different notes could sign the same bytes; the store refuses one too. */
    private fun hasLoneSurrogate(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate()) {
                if (i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                    i += 2
                    continue
                }
                return true
            }
            if (c.isLowSurrogate()) return true
            i++
        }
        return false
    }

    private fun pad(value: Long, width: Int): String = value.toString().padStart(width, '0')
}

/** What the gate store sent for the phone to show and sign: the result of `gate_open_phone`, with the time it stops accepting a decision. */
data class PhoneDecisionRequest(
    val gateId: String,
    val title: String,
    val rows: List<GateRow>,
    val rowsHash: String,
    val challenge: String,
    val expiresAtEpochMillis: Long? = null,
)

/** What the phone gives back for `gate_submit_phone_decision`, exactly as it will be passed on. */
data class PhoneDecisionAnswer(
    val gateId: String,
    val keyId: String,
    val decidedAt: String,
    /** Standard base64 of the ASN.1 DER ECDSA signature. */
    val signature: String,
    val decisions: List<RowDecision>,
)

enum class Refusal {
    /** The rows shown do not hash to the gate's row hash: they were changed on the way. Nothing is signed. */
    ROWS_CHANGED,

    /** The gate no longer accepts a decision. */
    EXPIRED,

    /** A row has no decision, a decision names a row the gate does not have, or a row is decided twice. */
    INCOMPLETE,

    /** An edit has no note. */
    EDIT_NEEDS_NOTE,

    /** A field is not in the form the store accepts (a note with a lone surrogate, a note over the limit). */
    INVALID,
}

sealed interface DecisionOutcome {
    data class Signed(val answer: PhoneDecisionAnswer) : DecisionOutcome

    data class Refused(val reason: Refusal) : DecisionOutcome

    /** The person cancelled the device check, so nothing was signed and the gate stays open. */
    data object Declined : DecisionOutcome
}

/** The phone's signing key. The implementation for Android keeps it in the Keystore, behind the device check; it never leaves the device. */
interface DeviceSigner {
    /** The public key as SPKI DER, what the gate registry stores. */
    val publicKeySpki: ByteArray

    /** Signs [message] with SHA256withECDSA (ASN.1 DER) after the device check, or returns null when the person cancels the check. */
    suspend fun sign(message: ByteArray): ByteArray?
}

/** Turns the person's choices for a gate into a signed answer, after checking that what was shown is what the gate holds. */
class PhoneDecider(
    private val signer: DeviceSigner,
    private val nowMillis: () -> Long = ::currentTimeMillis,
) {
    suspend fun decide(request: PhoneDecisionRequest, decisions: List<RowDecision>): DecisionOutcome {
        // The agent relayed these rows, so they are checked against the hash the store computed from its own copy.
        if (PhoneDecision.rowsHash(request.rows) != request.rowsHash) return DecisionOutcome.Refused(Refusal.ROWS_CHANGED)
        val now = nowMillis()
        if (request.expiresAtEpochMillis != null && now >= request.expiresAtEpochMillis) return DecisionOutcome.Refused(Refusal.EXPIRED)

        val byRow = HashMap<String, RowDecision>()
        for (d in decisions) {
            if (request.rows.none { it.id == d.rowId } || byRow.put(d.rowId, d) != null) return DecisionOutcome.Refused(Refusal.INCOMPLETE)
            if (d.action == GateAction.EDIT && d.note.isNullOrEmpty()) return DecisionOutcome.Refused(Refusal.EDIT_NEEDS_NOTE)
        }
        if (byRow.size != request.rows.size) return DecisionOutcome.Refused(Refusal.INCOMPLETE)
        val ordered = request.rows.map { byRow.getValue(it.id) }

        val decidedAt = try {
            PhoneDecision.timestamp(now)
        } catch (_: PhoneDecisionException) {
            return DecisionOutcome.Refused(Refusal.INVALID)
        }
        val text = try {
            PhoneDecision.signedText(request.gateId, request.challenge, request.rowsHash, decidedAt, ordered)
        } catch (_: PhoneDecisionException) {
            return DecisionOutcome.Refused(Refusal.INVALID)
        }
        val signature = signer.sign(text.encodeToByteArray()) ?: return DecisionOutcome.Declined
        return DecisionOutcome.Signed(
            PhoneDecisionAnswer(
                gateId = request.gateId,
                keyId = PhoneDecision.keyId(signer.publicKeySpki),
                decidedAt = decidedAt,
                signature = base64Encode(signature),
                decisions = ordered,
            ),
        )
    }
}
