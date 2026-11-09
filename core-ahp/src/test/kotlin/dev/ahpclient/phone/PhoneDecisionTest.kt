package dev.ahpclient.phone

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The Android side of the signed phone decision (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5.1, M10). The two
 * fixtures in src/test/resources/phone are copies of the nexus repo's mcp-servers/ado-gap/test-fixtures files: the Kotlin here must
 * reproduce the row hashes and the signed text the TypeScript gate store builds, byte for byte.
 */
class PhoneDecisionTest {
    private fun resource(name: String): JsonObject =
        Json.parseToJsonElement(PhoneDecisionTest::class.java.getResourceAsStream("/phone/$name")!!.readBytes().decodeToString()).jsonObject

    private fun str(o: JsonObject, key: String): String = o.getValue(key).jsonPrimitive.content

    private fun rowsOf(array: JsonArray): List<GateRow> =
        array.map { r ->
            val o = r.jsonObject
            GateRow(str(o, "id"), str(o, "summary"), o["detail"]?.jsonPrimitive?.content, o["source"]?.jsonPrimitive?.content)
        }

    private fun decisionsOf(array: JsonArray): List<RowDecision> =
        array.map { d ->
            val o = d.jsonObject
            RowDecision(str(o, "rowId"), GateAction.entries.first { it.wire == str(o, "action") }, o["note"]?.jsonPrimitive?.content)
        }

    private val fixture = resource("phone-decision-v1.json")

    @Test
    fun `every row-hash vector reproduces`() {
        val vectors = resource("rows-hash-vectors-v1.json").getValue("vectors").jsonArray
        assertTrue(vectors.size >= 9)
        for (v in vectors) {
            val o = v.jsonObject
            assertEquals(str(o, "rowsHash"), PhoneDecision.rowsHash(rowsOf(o.getValue("rows").jsonArray)), str(o, "name"))
        }
    }

    @Test
    fun `the vectors that need care really carry the characters they are about`() {
        val vectors = resource("rows-hash-vectors-v1.json").getValue("vectors").jsonArray.map { it.jsonObject }
        fun summary(prefix: String) = rowsOf(vectors.first { str(it, "name").startsWith(prefix) }.getValue("rows").jsonArray)[0].summary
        val lone = summary("lone surrogates")
        assertTrue(lone.contains('\ud800') && lone.contains('\udc00'), "the parser kept the lone surrogates")
        assertTrue(summary("other control").contains('\u007f'), "DEL")
        assertTrue(summary("U+2028").contains('\u2028') && summary("U+2028").contains('\u2029'), "line and paragraph separators")
    }

    @Test
    fun `the signed text, its hash, the key id and the fingerprint match the fixture`() {
        val payload = fixture.getValue("payload").jsonObject
        val text = PhoneDecision.signedText(
            gateId = str(payload, "gateId"),
            challenge = str(payload, "challenge"),
            rowsHash = str(payload, "rowsHash"),
            decidedAt = str(payload, "decidedAt"),
            decisions = decisionsOf(payload.getValue("decisions").jsonArray),
        )
        assertEquals(str(fixture, "signedText"), text)
        assertEquals(str(fixture, "signedTextSha256"), PhoneDecision.hex(java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))))
        assertEquals(PhoneDecision.rowsHash(rowsOf(fixture.getValue("rows").jsonArray)), str(fixture, "rowsHash"))
        val spki = Base64.getDecoder().decode(str(fixture, "publicKey"))
        assertEquals(str(fixture, "keyId"), PhoneDecision.keyId(spki))
        assertEquals("2231 2BDA 66E0 463F B9DD C4D6 20DB 04C5", PhoneDecision.fingerprint(str(fixture, "keyId")))
    }

    private fun verifies(spki: ByteArray, text: String, signatureBase64: String): Boolean {
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
        return Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(text.toByteArray(Charsets.UTF_8))
            verify(Base64.getDecoder().decode(signatureBase64))
        }
    }

    @Test
    fun `the fixture signature verifies over the fixture text with the platform's own ECDSA, and a changed text does not`() {
        val spki = Base64.getDecoder().decode(str(fixture, "publicKey"))
        assertTrue(verifies(spki, str(fixture, "signedText"), str(fixture, "signature")))
        assertFalse(verifies(spki, str(fixture, "signedText").replace("apply", "skip"), str(fixture, "signature")))
        assertFalse(verifies(spki, str(fixture, "signedText").replace("r_3\tskip", "r_3\tapply"), str(fixture, "signature")))
    }

    @Test
    fun `jsonString escapes as JavaScript does`() {
        val j = PhoneDecision::jsonString
        assertEquals("\"plain\"", j("plain"))
        assertEquals("\"say \\\"hi\\\" \\\\ a/b\"", j("say \"hi\" \\ a/b"))
        assertEquals("\"\\b\\f\\n\\r\\t\"", j("\b\u000C\n\r\t"))
        assertEquals("\"\\u0000\\u0001\\u001f\"", j("\u0000\u0001\u001f"))
        assertEquals("\"\u007f\u2028\u2029\"", j("\u007f\u2028\u2029"), "DEL and the separators are left alone")
        assertEquals("\"\\ud800|\\udc00\"", j("\ud800|\udc00"), "lone surrogates, lowercase hex")
        assertEquals("\"\ud83d\ude80\"", j("\ud83d\ude80"), "a surrogate pair stays whole")
        assertEquals("\"\\ud83d\"", j("\ud83d"), "a high surrogate at the end is lone")
        assertEquals("\"\\udc00\ud83d\ude80\"", j("\udc00\ud83d\ude80"), "a lone low surrogate before a pair: the lone one is escaped, the pair stays whole")
    }

    @Test
    fun `timestamp is the store's form and matches java time`() {
        for (ms in listOf(0L, 1L, 999L, 1_000L, 1_709_208_000_000L, 1_762_624_212_345L, 951_782_400_000L, 4_102_444_799_999L, 253_402_300_799_999L)) {
            val expected = Instant.ofEpochMilli(ms).toString().let { s -> if (s.contains('.')) s else s.removeSuffix("Z") + ".000Z" }
            assertEquals(expected, PhoneDecision.timestamp(ms), "epoch $ms")
        }
        assertFailsWith<PhoneDecisionException> { PhoneDecision.timestamp(-1) }
        assertFailsWith<PhoneDecisionException> { PhoneDecision.timestamp(253_402_300_800_000L) }
    }

    @Test
    fun `parseTimestamp reads back what timestamp writes, and nothing else`() {
        for (ms in listOf(0L, 1L, 999L, 86_399_999L, 951_782_400_000L, 951_868_800_000L, 4_107_542_400_000L, 1_762_624_212_345L, 253_402_300_799_999L)) {
            assertEquals(ms, PhoneDecision.parseTimestamp(PhoneDecision.timestamp(ms)), "epoch $ms")
        }
        var ms = 7L
        while (ms <= 253_402_300_799_999L) {
            assertEquals(ms, PhoneDecision.parseTimestamp(PhoneDecision.timestamp(ms)), "epoch $ms")
            ms += 12_670_115_039L
        }
        assertEquals(1_762_624_212_000L, PhoneDecision.parseTimestamp("2025-11-08T17:50:12Z"), "no fraction")
        assertEquals(1_762_624_212_500L, PhoneDecision.parseTimestamp("2025-11-08T17:50:12.5Z"), "a tenth of a second")
        assertEquals(1_762_624_212_120L, PhoneDecision.parseTimestamp("2025-11-08T17:50:12.12Z"))
        assertEquals(951_782_400_000L, PhoneDecision.parseTimestamp("2000-02-29T00:00:00.000Z"), "2000 was a leap year")
        for (bad in listOf(
            "", "tomorrow", "2025-11-08", "2025-11-08T17:50:12", "2025-11-08T17:50:12z", "2025-11-08 17:50:12Z", "2025-11-08T17:50:12+00:00",
            "2025-11-08T17:50:12.1234Z", "2025-11-08T17:50:12.Z", "2025-02-29T00:00:00.000Z", "2100-02-29T00:00:00.000Z", "2025-02-30T00:00:00.000Z",
            "2025-04-31T00:00:00.000Z", "2025-13-01T00:00:00.000Z", "2025-00-10T00:00:00.000Z", "2025-11-00T00:00:00.000Z", "2025-11-08T24:00:00.000Z",
            "2025-11-08T17:60:00.000Z", "2025-11-08T17:50:60.000Z", "1969-12-31T23:59:59.999Z", "0000-01-01T00:00:00.000Z", "2025-11-08T17:50:12.000Z ",
        )) {
            assertNull(PhoneDecision.parseTimestamp(bad), "'$bad'")
        }
    }

    private val hex64 = "ab".repeat(32)
    private val ok = listOf(RowDecision("1", GateAction.APPLY), RowDecision("2", GateAction.EDIT, "use \u00fcn\u00ef \u2713\nsecond line"))
    private fun text(
        gateId: String = "g-0123456789abcdef",
        challenge: String = hex64,
        rowsHash: String = hex64,
        decidedAt: String = "2026-11-08T17:50:12.345Z",
        decisions: List<RowDecision> = ok,
    ) = PhoneDecision.signedText(gateId, challenge, rowsHash, decidedAt, decisions)

    @Test
    fun `signedText refuses what the store would refuse`() {
        val refusals = mapOf<String, () -> String>(
            "a gate id with a newline" to { text(gateId = "g-1\nrows x") },
            "an empty gate id" to { text(gateId = "") },
            "an uppercase challenge" to { text(challenge = "A".repeat(64)) },
            "a short challenge" to { text(challenge = "ab") },
            "a row hash with a trailing newline" to { text(rowsHash = hex64 + "\n") },
            "a time with an offset" to { text(decidedAt = "2026-11-08T17:50:12+00:00") },
            "a time without a zone" to { text(decidedAt = "2026-11-08T17:50:12") },
            "four fractional digits" to { text(decidedAt = "2026-11-08T17:50:12.3456Z") },
            "a month out of range" to { text(decidedAt = "2026-13-08T17:50:12.345Z") },
            "a row id with a tab" to { text(decisions = listOf(RowDecision("1\t2", GateAction.APPLY))) },
            "a row id longer than 32" to { text(decisions = listOf(RowDecision("a".repeat(33), GateAction.APPLY))) },
            "a repeated row id" to { text(decisions = listOf(RowDecision("1", GateAction.APPLY), RowDecision("1", GateAction.SKIP))) },
            "no decisions" to { text(decisions = emptyList()) },
            "too many decisions" to { text(decisions = (0..PhoneDecision.MAX_ROWS).map { RowDecision("r$it", GateAction.APPLY) }) },
            "a note over the limit" to { text(decisions = listOf(RowDecision("1", GateAction.EDIT, "n".repeat(PhoneDecision.MAX_TEXT + 1)))) },
            "a note with a lone surrogate" to { text(decisions = listOf(RowDecision("1", GateAction.EDIT, "bad \ud800 note"))) },
        )
        for ((what, build) in refusals) assertFailsWith<PhoneDecisionException>(what) { build() }
    }

    @Test
    fun `a note cannot add or move a line, and no note and an empty note sign the same text`() {
        val sneaky = text(decisions = listOf(RowDecision("1", GateAction.EDIT, "x\nrows ${"a".repeat(64)}\nat 2020-01-01T00:00:00Z\n9\tapply\t")))
        val lines = sneaky.split("\n")
        assertEquals(5 + 1 + 1, lines.size, "five header lines, one decision, and the empty piece after the last newline")
        assertEquals("rows $hex64", lines[3])
        assertEquals(
            text(decisions = listOf(RowDecision("1", GateAction.APPLY, null))),
            text(decisions = listOf(RowDecision("1", GateAction.APPLY, ""))),
        )
        assertTrue(text(decisions = listOf(RowDecision("1", GateAction.EDIT, "n".repeat(PhoneDecision.MAX_TEXT)))).isNotEmpty(), "a note at the limit")
        assertTrue(text(decisions = listOf(RowDecision("1", GateAction.EDIT, "\ud83d\ude00 paired surrogates are fine"))).isNotEmpty())
    }

    // --- deciding -------------------------------------------------------------------------------------------------

    private class SoftwareSigner(private val cancel: Boolean = false) : DeviceSigner {
        private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        override val publicKeySpki: ByteArray = pair.public.encoded
        var signed: ByteArray? = null

        override suspend fun sign(message: ByteArray): ByteArray? {
            if (cancel) return null
            signed = message
            return Signature.getInstance("SHA256withECDSA").run {
                initSign(pair.private)
                update(message)
                sign()
            }
        }
    }

    private val rows = listOf(GateRow("1", "Guard null user", source = "bot"), GateRow("2", "Rename helper", detail = "line one\nline two", source = "human"), GateRow("3", "Third"))
    private val request = PhoneDecisionRequest("g-0123456789abcdef", "Cycle 1", rows, PhoneDecision.rowsHash(rows), hex64, expiresAtEpochMillis = 2_000_000L)
    private val chosen = listOf(RowDecision("1", GateAction.APPLY), RowDecision("2", GateAction.EDIT, "use optional chaining \u2713"), RowDecision("3", GateAction.SKIP))

    @Test
    fun `a decision is signed over the gate's own text, in row order, and the signature verifies`() = runTest {
        val signer = SoftwareSigner()
        val outcome = PhoneDecider(signer, nowMillis = { 1_762_624_212_345L - 1_762_622_212_345L + 1_000_000L }).decide(request.copy(expiresAtEpochMillis = null), chosen.reversed())
        val answer = assertIs<DecisionOutcome.Signed>(outcome).answer
        assertEquals(chosen, answer.decisions, "the answer is in the gate's row order whatever order the person chose in")
        assertEquals(PhoneDecision.keyId(signer.publicKeySpki), answer.keyId)
        assertTrue(Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z$").matches(answer.decidedAt))
        val rebuilt = PhoneDecision.signedText(request.gateId, request.challenge, request.rowsHash, answer.decidedAt, answer.decisions)
        assertEquals(rebuilt, signer.signed!!.decodeToString(), "what the signer was given is exactly the text the store rebuilds")
        assertTrue(verifies(signer.publicKeySpki, rebuilt, answer.signature))
        assertFalse(verifies(signer.publicKeySpki, rebuilt.replace("apply", "skip"), answer.signature))
    }

    private suspend fun outcomeOf(
        req: PhoneDecisionRequest = request,
        decisions: List<RowDecision> = chosen,
        signer: SoftwareSigner = SoftwareSigner(),
        now: Long = 1_000_000L,
    ): DecisionOutcome = PhoneDecider(signer, nowMillis = { now }).decide(req, decisions)

    @Test
    fun `rows changed on the way are refused and nothing is signed`() = runTest {
        val signer = SoftwareSigner()
        val doctored = request.copy(rows = rows.map { if (it.id == "2") it.copy(summary = "Delete everything") else it })
        assertEquals(DecisionOutcome.Refused(Refusal.ROWS_CHANGED), outcomeOf(doctored, signer = signer))
        assertEquals(null, signer.signed, "the signer was never asked")
        assertEquals(DecisionOutcome.Refused(Refusal.ROWS_CHANGED), outcomeOf(request.copy(rowsHash = "f".repeat(64)), signer = signer))
    }

    @Test
    fun `an expired gate is refused, and one that expires later is signed`() = runTest {
        assertEquals(DecisionOutcome.Refused(Refusal.EXPIRED), outcomeOf(now = 2_000_000L))
        assertIs<DecisionOutcome.Signed>(outcomeOf(now = 1_999_999L))
    }

    @Test
    fun `an incomplete, repeated or unknown-row decision is refused, and so is an edit with no note`() = runTest {
        assertEquals(DecisionOutcome.Refused(Refusal.INCOMPLETE), outcomeOf(decisions = chosen.dropLast(1)))
        assertEquals(DecisionOutcome.Refused(Refusal.INCOMPLETE), outcomeOf(decisions = chosen + RowDecision("1", GateAction.SKIP)))
        assertEquals(DecisionOutcome.Refused(Refusal.INCOMPLETE), outcomeOf(decisions = chosen.dropLast(1) + RowDecision("9", GateAction.SKIP)))
        assertEquals(DecisionOutcome.Refused(Refusal.EDIT_NEEDS_NOTE), outcomeOf(decisions = chosen.map { if (it.rowId == "2") it.copy(note = null) else it }))
        assertEquals(DecisionOutcome.Refused(Refusal.EDIT_NEEDS_NOTE), outcomeOf(decisions = chosen.map { if (it.rowId == "2") it.copy(note = "") else it }))
    }

    @Test
    fun `a field the store would refuse is INVALID, not signed`() = runTest {
        val signer = SoftwareSigner()
        assertEquals(DecisionOutcome.Refused(Refusal.INVALID), outcomeOf(decisions = chosen.map { if (it.rowId == "2") it.copy(note = "bad \ud800 note") else it }, signer = signer))
        assertEquals(DecisionOutcome.Refused(Refusal.INVALID), outcomeOf(request.copy(challenge = "NOT-HEX"), signer = signer))
        assertEquals(null, signer.signed)
    }

    @Test
    fun `cancelling the device check declines and leaves nothing to pass on`() = runTest {
        assertEquals(DecisionOutcome.Declined, outcomeOf(signer = SoftwareSigner(cancel = true)))
    }

    @Test
    fun `the answer carries the key id the registry derives and a standard base64 DER signature`() = runTest {
        val signer = SoftwareSigner()
        val answer = assertIs<DecisionOutcome.Signed>(outcomeOf(signer = signer)).answer
        assertNotNull(answer.signature)
        assertTrue(Regex("^[A-Za-z0-9+/]+={0,2}$").matches(answer.signature))
        val der = Base64.getDecoder().decode(answer.signature)
        assertEquals(0x30, der[0].toInt(), "an ASN.1 sequence, not the raw r||s form")
        assertTrue(der.size in 8..80)
        assertTrue(Regex("^[0-9a-f]{32}$").matches(answer.keyId))
    }
}
