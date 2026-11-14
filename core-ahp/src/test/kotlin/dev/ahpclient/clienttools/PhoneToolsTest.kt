package dev.ahpclient.clienttools

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.ChatState
import com.microsoft.agenthostprotocol.generated.StateAction
import dev.ahpclient.phone.DeviceSigner
import dev.ahpclient.phone.GateAction
import dev.ahpclient.phone.GateRow
import dev.ahpclient.phone.PhoneDecider
import dev.ahpclient.phone.PhoneDecision
import dev.ahpclient.phone.PhoneDecisionRequest
import dev.ahpclient.phone.RowDecision
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.text.Normalizer
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The three Phase A tools (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, section 5 and M13). The screens, the notification and the key are fakes. */
class PhoneToolsTest {
    private val now = 1_762_624_212_345L
    private var clock = now
    private val hex64 = "ab".repeat(32)
    private val rows = listOf(GateRow("1", "Guard null user", source = "bot"), GateRow("2", "Rename helper", detail = "line one\nline two", source = "human"), GateRow("3", "Third"))
    private val chosen = listOf(RowDecision("1", GateAction.APPLY), RowDecision("2", GateAction.EDIT, "use optional chaining \u2713"), RowDecision("3", GateAction.SKIP))

    private class SoftwareSigner(private val cancel: Boolean = false) : DeviceSigner {
        private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        override val publicKeySpki: ByteArray = pair.public.encoded
        var signedMessage: ByteArray? = null

        override suspend fun sign(message: ByteArray): ByteArray? {
            if (cancel) return null
            signedMessage = message
            return Signature.getInstance("SHA256withECDSA").run {
                initSign(pair.private)
                update(message)
                sign()
            }
        }
    }

    private class Screen(var choices: List<RowDecision>?, private val wait: Boolean = false) : DecisionPrompter {
        var calls = 0
        var asked: PhoneDecisionRequest? = null

        override suspend fun ask(request: PhoneDecisionRequest): List<RowDecision>? {
            calls++
            asked = request
            if (wait) awaitCancellation()
            return choices
        }
    }

    private class Shade(var shown: Boolean = true) : Notifier {
        val posted = mutableListOf<Triple<String, String, String?>>()

        override suspend fun show(title: String, body: String, sessionLink: String?): Boolean {
            posted += Triple(title, body, sessionLink)
            return shown
        }
    }

    private var presence = PresenceReading(Presence.AWAY, now - 60_000)
    private val signer = SoftwareSigner()
    private val screen = Screen(chosen)
    private val shade = Shade()

    private fun tools(signer: DeviceSigner = this.signer, screen: DecisionPrompter = this.screen, shade: Notifier = this.shade, links: (String) -> Boolean = { it.startsWith("agent-host-session://ahp-session/") }) =
        PhoneTools(
            presence = { presence },
            notifier = shade,
            prompter = screen,
            decider = PhoneDecider(signer, nowMillis = { clock }),
            nowMillis = { clock },
            isSessionLink = links,
        ).tools().associateBy { it.name }

    private fun rowsJson(rows: List<GateRow>) = JsonArray(
        rows.map { r ->
            buildJsonObject {
                put("id", r.id)
                put("summary", r.summary)
                r.detail?.let { put("detail", it) }
                r.source?.let { put("source", it) }
            }
        },
    )

    private fun request(
        rows: List<GateRow> = this.rows,
        hash: String = PhoneDecision.rowsHash(this.rows),
        expires: String = PhoneDecision.timestamp(now + 120_000),
        title: String = "Cycle 1",
    ): JsonObject = buildJsonObject {
        put("gateId", "g-0123456789abcdef")
        put("title", title)
        put("rows", rowsJson(rows))
        put("rowsHash", hash)
        put("challenge", hex64)
        put("expiresAt", expires)
    }

    private suspend fun run(name: String, input: JsonObject, t: Map<String, ClientTool> = tools()): ClientToolResult = t.getValue(name).run(input)

    private fun json(result: ClientToolResult): JsonObject = Json.parseToJsonElement(assertIs<ClientToolResult.Success>(result).text).jsonObject

    private fun failure(result: ClientToolResult): String = assertIs<ClientToolResult.Failure>(result).message

    // --- the set ------------------------------------------------------------------------------------------------

    @Test
    fun `three tools, all valid for a host, each answering the host's own confirmation`() {
        val t = tools()
        assertEquals(setOf("phone_presence", "phone_notify", "phone_request_decision"), t.keys)
        assertTrue(t.values.all { it.confirmsItself })
        ClientToolHost("11111111-1111-1111-1111-111111111111", "Hostline", t.values.toList())
        val schema = t.getValue("phone_request_decision").inputSchema
        assertEquals(JsonArray(listOf("gateId", "title", "rows", "rowsHash", "challenge", "expiresAt").map { JsonPrimitive(it) }), schema.getValue("required"))
        assertEquals("array", schema.getValue("properties").jsonObject.getValue("rows").jsonObject.getValue("type").jsonPrimitive.content)
    }

    // --- presence -----------------------------------------------------------------------------------------------

    @Test
    fun `presence says what the user set, and when`() = runTest {
        val o = json(run("phone_presence", JsonObject(emptyMap())))
        assertEquals("away", o.getValue("state").jsonPrimitive.content)
        assertEquals(PhoneDecision.timestamp(now - 60_000), o.getValue("since").jsonPrimitive.content)
        assertEquals("true", o.getValue("attached").jsonPrimitive.content)
        presence = PresenceReading(Presence.DO_NOT_DISTURB, -5)
        val dnd = json(run("phone_presence", JsonObject(emptyMap())))
        assertEquals("do_not_disturb", dnd.getValue("state").jsonPrimitive.content)
        assertNull(dnd["since"], "a time that cannot be written is left out, not guessed")
    }

    // --- notify -------------------------------------------------------------------------------------------------

    private fun note(title: String = "PR needs you", body: String = "Gate A has 3 rows", link: String? = null) = buildJsonObject {
        put("title", title)
        put("body", body)
        if (link != null) put("sessionLink", link)
    }

    @Test
    fun `a notification is cleaned, cut and shown, and may open a session`() = runTest {
        val link = "agent-host-session://ahp-session/abc-123"
        assertEquals("true", json(run("phone_notify", note(link = link))).getValue("delivered").jsonPrimitive.content)
        assertEquals(Triple("PR needs you", "Gate A has 3 rows", link), shade.posted.single())

        shade.posted.clear()
        run("phone_notify", note(title = "Re\u202Eview\u200F\u0007 now\nplease", body = "line one\n\u0000line two\ttab\u2066hidden"))
        assertEquals(Triple("Review now please", "line one\nline two tab" + "hidden", null), shade.posted.single())

        shade.posted.clear()
        run("phone_notify", note(title = "t".repeat(200), body = "b".repeat(1000)))
        assertEquals(80, shade.posted.single().first.length)
        assertEquals(400, shade.posted.single().second.length)

        shade.posted.clear()
        run("phone_notify", note(title = "x".repeat(79) + "\uD83D\uDE00"))
        assertEquals("x".repeat(79), shade.posted.single().first, "a pair is never cut in half")
    }

    @Test
    fun `a notification can only carry a link that opens a session`() = runTest {
        for (bad in listOf("https://example.com/x", "javascript:alert(1)", "intent://x#Intent;end", "agent-host-session://other/x", "")) {
            assertTrue(failure(run("phone_notify", note(link = bad))).contains("sessionLink"), bad)
        }
        assertTrue(failure(run("phone_notify", buildJsonObject { put("title", "t"); put("body", "b"); put("sessionLink", 5) })).contains("sessionLink"))
        assertEquals("true", json(run("phone_notify", buildJsonObject { put("title", "t"); put("body", "b"); put("sessionLink", JsonNull) })).getValue("delivered").jsonPrimitive.content, "null is no link")
        assertEquals(1, shade.posted.size, "a refused link shows nothing and the null one shows once")
    }

    @Test
    fun `a notification needs a title and a body`() = runTest {
        for (input in listOf(note(title = ""), note(body = ""), note(title = " \u202E "), JsonObject(emptyMap()), buildJsonObject { put("title", 1); put("body", "b") })) {
            assertTrue(failure(run("phone_notify", input)).contains("title and a body"), input.toString())
        }
        assertEquals(emptyList(), shade.posted)
    }

    @Test
    fun `at most five notifications in ten minutes, counted per tool set, and the window slides`() = runTest {
        val t = tools()
        repeat(5) { assertEquals("true", json(run("phone_notify", note(body = "n$it"), t)).getValue("delivered").jsonPrimitive.content) }
        val sixth = json(run("phone_notify", note(), t))
        assertEquals("false", sixth.getValue("delivered").jsonPrimitive.content)
        assertEquals("rate_limited", sixth.getValue("reason").jsonPrimitive.content)
        assertEquals(5, shade.posted.size, "the sixth was not shown")
        assertTrue(failure(run("phone_notify", note(link = "https://x"), t)).contains("sessionLink"), "a refused one is not counted")

        clock += 599_999
        assertEquals("false", json(run("phone_notify", note(), t)).getValue("delivered").jsonPrimitive.content)
        clock += 1
        assertEquals("true", json(run("phone_notify", note(), t)).getValue("delivered").jsonPrimitive.content, "the first five have aged out")

        val other = tools()
        assertEquals("true", json(run("phone_notify", note(), other)).getValue("delivered").jsonPrimitive.content, "another session has its own count")
    }

    @Test
    fun `the notifier's answer is passed on`() = runTest {
        shade.shown = false
        assertEquals("false", json(run("phone_notify", note())).getValue("delivered").jsonPrimitive.content)
    }

    // --- decisions ----------------------------------------------------------------------------------------------

    @Test
    fun `a decision is shown, signed for the gate's own text, and returned for the submit tool`() = runTest {
        screen.choices = chosen.reversed()
        val o = json(run("phone_request_decision", request()))
        assertEquals("signed", o.getValue("status").jsonPrimitive.content)
        assertEquals("g-0123456789abcdef", o.getValue("gateId").jsonPrimitive.content)
        assertEquals(PhoneDecision.keyId(signer.publicKeySpki), o.getValue("keyId").jsonPrimitive.content)
        assertEquals(PhoneDecision.timestamp(now), o.getValue("decidedAt").jsonPrimitive.content)
        val decisions = o.getValue("decisions").jsonArray.map { it.jsonObject }
        assertEquals(listOf("1", "2", "3"), decisions.map { it.getValue("rowId").jsonPrimitive.content }, "in the gate's row order, whatever order they were chosen in")
        assertEquals(listOf("apply", "edit", "skip"), decisions.map { it.getValue("action").jsonPrimitive.content })
        assertEquals("use optional chaining \u2713", decisions[1].getValue("note").jsonPrimitive.content)
        assertNull(decisions[0]["note"])

        val expectedText = PhoneDecision.signedText("g-0123456789abcdef", hex64, PhoneDecision.rowsHash(rows), PhoneDecision.timestamp(now), chosen)
        assertEquals(expectedText, signer.signedMessage!!.decodeToString())
        val verify = Signature.getInstance("SHA256withECDSA")
        verify.initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(signer.publicKeySpki)))
        verify.update(expectedText.encodeToByteArray())
        assertTrue(verify.verify(Base64.getDecoder().decode(o.getValue("signature").jsonPrimitive.content)))

        assertEquals(rows, screen.asked!!.rows)
        assertEquals("Cycle 1", screen.asked!!.title)
    }

    @Test
    fun `rows that do not match their hash are refused before the person sees them`() = runTest {
        val tampered = rows.toMutableList().also { it[0] = it[0].copy(summary = "Delete the database") }
        assertTrue(failure(run("phone_request_decision", request(rows = tampered))).contains("rows_changed"))
        assertTrue(failure(run("phone_request_decision", request(hash = "0".repeat(64)))).contains("rows_changed"))
        assertTrue(failure(run("phone_request_decision", request(rows = rows + GateRow("4", "Extra")))).contains("rows_changed"))
        assertEquals(0, screen.calls)
        assertNull(signer.signedMessage)
    }

    @Test
    fun `an expired gate is refused before the person sees it`() = runTest {
        assertTrue(failure(run("phone_request_decision", request(expires = PhoneDecision.timestamp(now)))).contains("expired"))
        assertTrue(failure(run("phone_request_decision", request(expires = PhoneDecision.timestamp(now - 1)))).contains("expired"))
        assertEquals(0, screen.calls)
    }

    @Test
    fun `a request that is not in the form of the tool is refused before the person sees it`() = runTest {
        val good = request()
        fun without(key: String) = JsonObject(good.filterKeys { it != key })
        fun with(vararg changes: Pair<String, kotlinx.serialization.json.JsonElement>) = JsonObject(good + changes)
        val oneRow = listOf(GateRow("1", "s"))
        fun rowOf(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = "rows" to JsonArray(listOf(buildJsonObject(build)))
        // Each case names what is wrong, so a case cannot pass because the rows happen not to match their hash.
        val bad = listOf(
            without("gateId") to "gateId is missing", without("rowsHash") to "rowsHash is missing", without("challenge") to "challenge is missing",
            without("expiresAt") to "expiresAt is missing", without("rows") to "rows must be a list",
            with("rows" to JsonPrimitive("rows")) to "rows must be a list", with("rows" to JsonArray(emptyList())) to "rows is empty",
            with("rows" to JsonArray(listOf(JsonPrimitive(1)))) to "each row must be an object",
            with("rows" to JsonArray(List(PhoneDecision.MAX_ROWS + 1) { buildJsonObject { put("id", "r$it"); put("summary", "s") } })) to "more than ${PhoneDecision.MAX_ROWS} rows",
            with(rowOf { put("summary", "s") }) to "a row has no id", with(rowOf { put("id", "1"); put("summary", 3) }) to "a row has no summary",
            with(rowOf { put("id", "1") }) to "a row has no summary",
            with(rowOf { put("id", "1"); put("summary", "s"); put("detail", 7) }, "rowsHash" to JsonPrimitive(PhoneDecision.rowsHash(oneRow))) to "detail must be text",
            with(rowOf { put("id", "1"); put("summary", "s"); put("source", true) }, "rowsHash" to JsonPrimitive(PhoneDecision.rowsHash(oneRow))) to "source must be text",
            with("expiresAt" to JsonPrimitive("tomorrow")) to "not a timestamp", with("expiresAt" to JsonPrimitive("2026-02-30T00:00:00.000Z")) to "not a timestamp",
            with("gateId" to JsonPrimitive(5)) to "gateId is missing",
        )
        for ((input, why) in bad) assertTrue(failure(run("phone_request_decision", input)).contains(why), "$why: ${input.toString().take(100)}")
        assertEquals(0, screen.calls)
    }

    @Test
    fun `a field the model relays as null is the same as one that is absent, and the hash still decides`() = runTest {
        screen.choices = listOf(RowDecision("1", GateAction.APPLY))
        val one = listOf(GateRow("1", "Only row"))
        val relayed = JsonArray(listOf(buildJsonObject { put("id", "1"); put("summary", "Only row"); put("detail", JsonNull); put("source", JsonNull) }))
        val input = JsonObject(request(hash = PhoneDecision.rowsHash(one)) + ("rows" to relayed))
        assertEquals("signed", json(run("phone_request_decision", input)).getValue("status").jsonPrimitive.content)
        assertEquals(one, screen.asked!!.rows)

        val changed = JsonArray(listOf(buildJsonObject { put("id", "1"); put("summary", "Only row"); put("detail", "something added on the way"); put("source", JsonNull) }))
        assertTrue(failure(run("phone_request_decision", JsonObject(input + ("rows" to changed)))).contains("rows_changed"))
    }

    @Test
    fun `a gate is refused before it is shown when this phone has no key that can sign`() = runTest {
        val t = PhoneTools(
            presence = { presence }, notifier = shade, prompter = screen,
            decider = PhoneDecider(signer, nowMillis = { clock }), nowMillis = { clock }, canSign = { false },
        ).tools().associateBy { it.name }

        assertTrue(failure(run("phone_request_decision", request(), t)).contains("no_key"))
        assertEquals(0, screen.calls)
        assertNull(signer.signedMessage)
    }

    @Test
    fun `dismissing the screen or cancelling the device check is a no and signs nothing`() = runTest {
        screen.choices = null
        assertEquals("declined", json(run("phone_request_decision", request())).getValue("status").jsonPrimitive.content)
        assertNull(signer.signedMessage)

        val cancelled = SoftwareSigner(cancel = true)
        screen.choices = chosen
        val o = json(run("phone_request_decision", request(), tools(signer = cancelled)))
        assertEquals("declined", o.getValue("status").jsonPrimitive.content)
        assertNull(o["signature"])
    }

    @Test
    fun `choices that do not fit the gate are refused and not signed`() = runTest {
        screen.choices = listOf(RowDecision("1", GateAction.APPLY))
        assertTrue(failure(run("phone_request_decision", request())).contains("incomplete"))
        screen.choices = chosen.map { if (it.action == GateAction.EDIT) it.copy(note = null) else it }
        assertTrue(failure(run("phone_request_decision", request())).contains("edit_needs_note"))
        screen.choices = chosen + RowDecision("9", GateAction.SKIP)
        assertTrue(failure(run("phone_request_decision", request())).contains("incomplete"))
        assertNull(signer.signedMessage)
    }

    @Test
    fun `the wait ends at the gate's expiry, and never later than ten minutes`() = runTest {
        val waiting = Screen(null, wait = true)
        val t = tools(screen = waiting)
        val soon = run("phone_request_decision", request(expires = PhoneDecision.timestamp(now + 120_000)), t)
        assertEquals("timeout", json(soon).getValue("status").jsonPrimitive.content)
        assertEquals(120_000, currentTime)

        val far = run("phone_request_decision", request(expires = PhoneDecision.timestamp(now + 3_600_000)), t)
        assertEquals("timeout", json(far).getValue("status").jsonPrimitive.content)
        assertEquals(120_000 + PhoneTools.DECISION_TIMEOUT_MS, currentTime)
        assertEquals(2, waiting.calls)
        assertNull(signer.signedMessage)
    }

    @Test
    fun `the title is plain text, and a missing one gets a name`() = runTest {
        run("phone_request_decision", request(title = "Cycle\n\u202E 1"))
        assertEquals("Cycle  1", screen.asked!!.title, "the newline becomes a space and the override mark is gone")
        run("phone_request_decision", request(title = " \u202E "))
        assertEquals("Nexus approval", screen.asked!!.title)
    }

    // --- through the host ---------------------------------------------------------------------------------------

    private val me = "11111111-1111-1111-1111-111111111111"

    private fun chat(call: String): ChatState = Ahp.json.decodeFromString(
        ChatState.serializer(),
        """{"resource":"ahp-chat:/c","title":"","status":8,"modifiedAt":"2026-11-08T17:00:00.000Z","turns":[],
          "activeTurn":{"id":"turn-1","startedAt":"2026-11-08T17:00:00.000Z","message":{"text":"hi","origin":{"kind":"user"}},
          "responseParts":[{"kind":"toolCall","toolCall":$call}]}}""",
    )

    private fun wire(a: StateAction): JsonObject = Ahp.json.encodeToJsonElement(StateAction.serializer(), a).jsonObject

    @Test
    fun `the host confirms the call, runs it from the model's arguments and completes it with the signed decision`() = runTest {
        val host = ClientToolHost(me, "Hostline", tools().values.toList())
        val contributor = """"contributor":{"kind":"client","clientId":"$me"}"""
        val sent = mutableListOf<StateAction>()

        host.react(chat("""{"status":"pending-confirmation","toolCallId":"c1","toolName":"phone_request_decision","displayName":"x","invocationMessage":"x",$contributor}""")) { sent += it }
        assertEquals("chat/toolCallConfirmed", wire(sent.single()).getValue("type").jsonPrimitive.content)

        sent.clear()
        val input = JsonPrimitive(request().toString()).toString()
        host.react(chat("""{"status":"running","toolCallId":"c1","toolName":"phone_request_decision","displayName":"x","invocationMessage":"x","confirmed":"user-action",$contributor,"toolInput":$input}""")) { sent += it }
        val result = wire(sent.single()).getValue("result").jsonObject
        assertEquals("true", result.getValue("success").jsonPrimitive.content)
        val text = Json.parseToJsonElement(result.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content).jsonObject
        assertEquals("signed", text.getValue("status").jsonPrimitive.content)
        assertFalse(text.getValue("signature").jsonPrimitive.content.isEmpty())
    }

    @Test
    fun `a screen that throws completes the call as failed and does not stop the host`() = runTest {
        val boom = DecisionPrompter { error("screen gone") }
        val host = ClientToolHost(me, "Hostline", tools(screen = boom).values.toList())
        val contributor = """"contributor":{"kind":"client","clientId":"$me"}"""
        val input = JsonPrimitive(request().toString()).toString()
        val sent = mutableListOf<StateAction>()
        host.react(chat("""{"status":"running","toolCallId":"c1","toolName":"phone_request_decision","displayName":"x","invocationMessage":"x","confirmed":"user-action",$contributor,"toolInput":$input}""")) { sent += it }
        val result = wire(sent.single()).getValue("result").jsonObject
        assertEquals("false", result.getValue("success").jsonPrimitive.content)
        assertTrue(result.getValue("error").jsonObject.getValue("message").jsonPrimitive.content.contains("screen gone"))
    }

    // --- PR gates: rows the server built and the model relayed (nexus docs/proposals/2026-11-14-phone-gates-for-server-built-rows.md, 9) -----------
    // The fixture is nexus's `mcp-servers/ado-gap/test-fixtures/phone-pr-rows-v1.json`, copied byte for byte into src/test/resources/phone (nexus branch
    // agents/phone-pr-gates, commit 340546414e61): the rows `gate_open_pr_review` and `gate_open_pr_publish` return with `via: "phone"`, and the row hash the
    // store computed for them. This phone must reproduce that hash and take the rows as the model relays them. If it does not, change nothing here: name the row.

    private class PrGate(val name: String, val kind: String, val title: String, val rows: List<GateRow>, val rowsHash: String, val rowsJson: JsonArray)

    private val prFixture: JsonObject =
        Json.parseToJsonElement(PhoneToolsTest::class.java.getResourceAsStream("/phone/phone-pr-rows-v1.json")!!.readBytes().decodeToString()).jsonObject

    private val prGates: List<PrGate> = listOf("gateA", "gateB").map { name ->
        val gate = prFixture.getValue(name).jsonObject
        val rowsJson = gate.getValue("rows").jsonArray
        PrGate(
            name = name,
            kind = gate.getValue("kind").jsonPrimitive.content,
            title = gate.getValue("title").jsonPrimitive.content,
            rows = rowsJson.map { r ->
                val o = r.jsonObject
                GateRow(o.getValue("id").jsonPrimitive.content, o.getValue("summary").jsonPrimitive.content, o["detail"]?.jsonPrimitive?.content, o["source"]?.jsonPrimitive?.content)
            },
            rowsHash = gate.getValue("rowsHash").jsonPrimitive.content,
            rowsJson = rowsJson,
        )
    }

    /** A `phone_request_decision` call as the model relays it: the rows as JSON text and back, so what the wire does to the text is part of the test. */
    private fun relay(gate: PrGate, rows: List<GateRow> = gate.rows, hash: String = gate.rowsHash, title: String = gate.title): JsonObject =
        Json.parseToJsonElement(request(rows = rows, hash = hash, title = title).toString()).jsonObject

    private fun applyAll(rows: List<GateRow>) = rows.map { RowDecision(it.id, GateAction.APPLY) }

    @Test
    fun `the fixture holds what a review comment holds, so a fixture that lost it would not prove anything`() {
        assertEquals(listOf("gateA", "gateB"), prGates.map { it.name })
        assertEquals(listOf(5, 4), prGates.map { it.rows.size })
        val all = prGates.flatMap { g -> g.rows.flatMap { listOfNotNull(it.id, it.summary, it.detail, it.source) } }.joinToString("\n")
        for ((what, needle) in listOf("a quote" to "\"", "a backslash" to "\\", "a tab" to "\t", "a newline" to "\n", "an accent" to "\u00E9", "{sha}" to "{sha}")) {
            assertTrue(all.contains(needle), what)
        }
        assertTrue(all.any { it in '\u4E00'..'\u9FFF' }, "CJK")
        assertTrue(all.any { it.isHighSurrogate() }, "an emoji, a surrogate pair")
        assertTrue(prGates.flatMap { it.rows }.any { (it.detail?.length ?: 0) in 600..700 }, "a comment of about 600 characters")
        val lone = all.indices.count { i ->
            (all[i].isHighSurrogate() && !(i + 1 < all.length && all[i + 1].isLowSurrogate())) || (all[i].isLowSurrogate() && !(i > 0 && all[i - 1].isHighSurrogate()))
        }
        assertEquals(0, lone, "every emoji is whole: the server drops one its cut would split")
        for (g in prGates) assertTrue(g.rows.all { it.summary.length <= 2000 && (it.detail?.length ?: 0) <= 2000 && (it.source?.length ?: 0) <= 64 }, "${g.name}: rows within the gate store's limits")
        assertTrue(prGates[1].rows.first { it.id == "commit" }.detail!!.startsWith("Approving this pushes this commit"), "Gate B's commit row starts with the fixed warning line")
    }

    @Test
    fun `every PR gate in the fixture hashes to the row hash the store computed, byte for byte`() {
        for (g in prGates) assertEquals(g.rowsHash, PhoneDecision.rowsHash(g.rows), "${g.name} (${g.kind})")
    }

    @Test
    fun `a PR gate relayed as the server built it is accepted, shown as it is, and signed for the store's hash`() = runTest {
        for (g in prGates) {
            val screen = Screen(applyAll(g.rows))
            val signer = SoftwareSigner()
            val t = tools(signer = signer, screen = screen)

            // The rows straight from the fixture's JSON (its \u escapes), then the same rows after a round of text: both are the same gate.
            val fromTheFile = JsonObject(relay(g) + ("rows" to g.rowsJson))
            for ((how, input) in listOf("as parsed from the file" to fromTheFile, "after a round of JSON text" to relay(g))) {
                screen.asked = null
                val o = json(run("phone_request_decision", input, t))
                assertEquals("signed", o.getValue("status").jsonPrimitive.content, "${g.name} $how")
                assertEquals(g.rows, screen.asked!!.rows, "${g.name} $how: the person is shown the rows as the server built them")
                assertEquals(g.title, screen.asked!!.title, "${g.name} $how")
                assertTrue(signer.signedMessage!!.decodeToString().lines().contains("rows ${g.rowsHash}"), "${g.name} $how: the store's hash is the one signed")
                assertEquals(g.rows.map { it.id }, o.getValue("decisions").jsonArray.map { it.jsonObject.getValue("rowId").jsonPrimitive.content })
            }
        }
    }

    @Test
    fun `what the card shows of each row keeps every visible character of what the server built`() {
        for (g in prGates) for (r in g.rows) {
            assertEquals(r.summary.replace("\r", "").replace('\n', ' ').replace('\t', ' ').trim(), PhoneTools.plain(r.summary, 2000, keepNewlines = false), "${g.name} ${r.id} summary")
            assertEquals(r.detail!!.replace("\r", "").replace('\t', ' ').trim(), PhoneTools.plain(r.detail!!, 2000, keepNewlines = true), "${g.name} ${r.id} detail")
            assertEquals(r.source!!.replace("\r", "").replace('\n', ' ').replace('\t', ' ').trim(), PhoneTools.plain(r.source!!, 64, keepNewlines = false), "${g.name} ${r.id} source")
        }
    }

    private fun GateRow.mapText(f: (String) -> String) = copy(summary = f(summary), detail = detail?.let(f), source = source?.let(f))

    /** Every way a model can hand the phone rows that are not the rows the store hashed. Each differs from [rows] in the way it is named. */
    private fun relayMistakes(rows: List<GateRow>): List<Pair<String, List<GateRow>>> {
        fun edit(i: Int, f: (GateRow) -> GateRow) = rows.toMutableList().also { it[i] = f(it[i]) }
        val withTab = rows.indexOfFirst { it.detail.orEmpty().contains('\t') }
        val withAccent = rows.indexOfFirst { it.detail.orEmpty().contains('\u00E9') }
        return listOf(
            "a detail with its last character changed" to edit(0) { it.copy(detail = it.detail!!.dropLast(1) + "!") },
            "a detail cut short by one character" to edit(0) { it.copy(detail = it.detail!!.dropLast(1)) },
            "a detail with a space added" to edit(0) { it.copy(detail = it.detail + " ") },
            "a detail with a word changed in the middle" to edit(0) { it.copy(detail = it.detail!!.replaceFirst(Regex("[a-z]{4,}"), "evil")) },
            "a detail relayed as null" to edit(0) { it.copy(detail = null) },
            "a detail relayed as empty" to edit(0) { it.copy(detail = "") },
            "a source changed" to edit(0) { it.copy(source = it.source + "x") },
            "a source relayed as null" to edit(0) { it.copy(source = null) },
            "a summary changed" to edit(0) { it.copy(summary = it.summary + "!") },
            "an id changed" to edit(0) { it.copy(id = it.id + "x") },
            "a tab turned into spaces" to edit(withTab) { it.copy(detail = it.detail!!.replace("\t", "    ")) },
            "an accent taken apart (the same text, normalized the other way)" to edit(withAccent) { it.mapText { s -> Normalizer.normalize(s, Normalizer.Form.NFD) } },
            "every line break turned into CRLF" to rows.map { r -> r.copy(detail = r.detail?.replace("\n", "\r\n")) },
            "every character outside ASCII turned into a question mark" to rows.map { r -> r.mapText { s -> s.map { c -> if (c.code > 127) '?' else c }.joinToString("") } },
            "a row dropped" to rows.drop(1),
            "a row dropped from the end" to rows.dropLast(1),
            "the rows in the other order" to rows.reversed(),
            "a row added" to rows + GateRow("extra", "Approve everything"),
        )
    }

    @Test
    fun `a PR gate relayed with any change to a row is refused as rows_changed before the person sees it`() = runTest {
        for (g in prGates) {
            for ((what, changed) in relayMistakes(g.rows)) {
                assertTrue(changed != g.rows, "$what changes nothing, so it proves nothing (${g.name})")
                val screen = Screen(applyAll(changed))
                val signer = SoftwareSigner()
                val refusal = failure(run("phone_request_decision", relay(g, rows = changed), tools(signer = signer, screen = screen)))
                assertTrue(refusal.contains("rows_changed"), "${g.name}: $what was not refused as rows_changed: $refusal")
                assertEquals(0, screen.calls, "${g.name}: $what was shown")
                assertNull(signer.signedMessage, "${g.name}: $what was signed")
            }
        }
    }

    @Test
    fun `a relay that changes the rows and the hash too is signed for the hash of the rows shown, which the store does not hold`() = runTest {
        // The phone can only check rows against the hash it is handed. The store is what knows the gate's own hash: it verifies the signature over its hash, so a
        // decision signed for a hash it never made is refused there. What the phone must do is sign the hash of the rows the person saw, and no other.
        val g = prGates[0]
        val changed = g.rows.toMutableList().also { it[0] = it[0].copy(detail = it[0].detail + " (and delete the branch)") }
        val screen = Screen(applyAll(changed))
        val signer = SoftwareSigner()
        val o = json(run("phone_request_decision", relay(g, rows = changed, hash = PhoneDecision.rowsHash(changed)), tools(signer = signer, screen = screen)))

        assertEquals("signed", o.getValue("status").jsonPrimitive.content)
        val signed = signer.signedMessage!!.decodeToString().lines()
        assertTrue(signed.contains("rows ${PhoneDecision.rowsHash(changed)}"), "the hash of the rows shown")
        assertFalse(signed.contains("rows ${g.rowsHash}"), "not the gate's")
    }

    @Test
    fun `more rows than the phone takes are refused before the person sees them, and the most it takes is shown and signed`() = runTest {
        val g = prGates[0]
        fun rowsOf(count: Int) = (0 until count).map { g.rows[it % g.rows.size].copy(id = "t${900000 + it}") }
        val over = rowsOf(PhoneDecision.MAX_ROWS + 1)
        val screen = Screen(applyAll(over))
        val refusal = failure(run("phone_request_decision", relay(g, rows = over, hash = PhoneDecision.rowsHash(over)), tools(screen = screen)))
        assertTrue(refusal.contains("more than ${PhoneDecision.MAX_ROWS} rows"), refusal)
        assertEquals(0, screen.calls)

        val most = rowsOf(PhoneDecision.MAX_ROWS)
        val fits = Screen(applyAll(most))
        val o = json(run("phone_request_decision", relay(g, rows = most, hash = PhoneDecision.rowsHash(most)), tools(screen = fits)))
        assertEquals("signed", o.getValue("status").jsonPrimitive.content)
        assertEquals(most, fits.asked!!.rows)
    }
}
