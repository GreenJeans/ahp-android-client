package dev.ahpclient.security

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ahpclient.AhpApp
import dev.ahpclient.MainActivity
import dev.ahpclient.clienttools.ClientTool
import dev.ahpclient.clienttools.ClientToolResult
import dev.ahpclient.clienttools.Notifier
import dev.ahpclient.clienttools.PhonePresence
import dev.ahpclient.clienttools.PhoneTools
import dev.ahpclient.phone.DeviceKeyStatus
import dev.ahpclient.phone.GateAction
import dev.ahpclient.phone.GateRow
import dev.ahpclient.phone.PhoneDecider
import dev.ahpclient.phone.PhoneDecision
import dev.ahpclient.phone.RowDecision
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The whole chain on one phone (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5.1, AC3, AC7): a gate arrives at the phone's
 * `phone_request_decision` tool, the real decision card in the real activity shows it, the person decides each row, the real Keystore key signs after
 * the device check, and the signature verifies over the text the gate store rebuilds.
 *
 * The device check needs a person: the two tests that reach it run only when the instrumentation is given `-e driven pin` or `-e driven back`, by a script
 * that waits for the marker in logcat (tag [TAG], text [MARKER]) and then types the PIN (`adb shell input text <pin>`, then Enter) or presses Back from
 * outside, as on a phone. They need a device with a screen lock (an emulator with a PIN) and are skipped on any other. Never run them on a phone that holds a
 * real sign-in: `tools/run-device-tests.ps1` refuses physical devices, and this one is to be run with `am instrument` on an emulator by serial.
 */
@RunWith(AndroidJUnit4::class)
class PhoneDecisionChainInstrumentedTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val alias = "test.nexus-chain-key.${UUID.randomUUID()}"
    private val container get() = (rule.activity.application as AhpApp).container
    private val signer by lazy { KeystoreDeviceSigner(container.approvalGate.screens, alias) }
    private val driven: String? = InstrumentationRegistry.getArguments().getString("driven")

    private val rows = listOf(
        GateRow("1", "Guard null user", detail = "Adds a null check in UserService.cs", source = "bot"),
        GateRow("2", "Rename helper"),
        GateRow("3", "Drop the legacy flag"),
    )

    @After
    fun removeTheKey() {
        signer.destroyKey()
    }

    private fun deviceIsSecure(): Boolean =
        ApplicationProvider.getApplicationContext<Context>().getSystemService(KeyguardManager::class.java).isDeviceSecure

    private fun needsAScreenLockAndAPerson(mode: String) {
        assumeTrue("needs Android 11 or later", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        assumeTrue("needs a device with a screen lock", deviceIsSecure())
        assumeTrue("needs a script that types the PIN or presses Back (-e driven $mode)", driven == mode)
    }

    private fun tool(canSign: () -> Boolean = { signer.status() == DeviceKeyStatus.READY }): ClientTool = PhoneTools(
        presence = PhonePresence(),
        notifier = object : Notifier {
            override suspend fun show(title: String, body: String, sessionLink: String?) = true
        },
        prompter = container.phoneTools.inbox,
        decider = PhoneDecider(signer),
        canSign = canSign,
    ).tools().first { it.name == "phone_request_decision" }

    private fun gate(gateId: String, challenge: String, rows: List<GateRow> = this.rows, rowsHash: String = PhoneDecision.rowsHash(rows)): JsonObject = buildJsonObject {
        put("gateId", gateId)
        put("title", "Cycle 1 of 1")
        put(
            "rows",
            JsonArray(
                rows.map { r ->
                    buildJsonObject {
                        put("id", r.id)
                        put("summary", r.summary)
                        if (r.detail != null) put("detail", r.detail)
                        if (r.source != null) put("source", r.source)
                    }
                },
            ),
        )
        put("rowsHash", rowsHash)
        put("challenge", challenge)
        put("expiresAt", PhoneDecision.timestamp(System.currentTimeMillis() + 300_000))
    }

    private fun call(tool: ClientTool, input: JsonObject): Deferred<ClientToolResult> = CoroutineScope(Dispatchers.Default).async { tool.run(input) }

    private fun cardShown(): Boolean = rule.onAllNodes(hasTestTag("decision_card")).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun waitForTheCard() = rule.waitUntil(15_000) { cardShown() }

    private fun choose(row: String, action: GateAction) {
        rule.onNodeWithTag("decision_${row}_${action.wire}").performScrollTo().performClick()
    }

    private fun publicKey(spki: ByteArray) = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))

    private fun verifies(spki: ByteArray, message: ByteArray, signature: ByteArray): Boolean =
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey(spki))
            update(message)
            verify(signature)
        }

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    // --- the chain with a person -----------------------------------------------------------------------------------------

    @Test
    fun aGateDecidedOnTheCardIsSignedAndVerifiesOverTheTextTheStoreRebuilds() {
        needsAScreenLockAndAPerson("pin")
        val spki = signer.createKey()
        val gateId = "g-chain-0123456789"
        val challenge = "cd".repeat(32)
        val result = call(tool(), gate(gateId, challenge))

        waitForTheCard()
        choose("1", GateAction.APPLY)
        choose("2", GateAction.EDIT)
        rule.onNodeWithTag("decision_2_note").performScrollTo().performTextInput("use optional chaining")
        choose("3", GateAction.SKIP)
        // The script reads this, waits for the prompt, and types the PIN.
        Log.i(TAG, MARKER)
        rule.onNodeWithTag("decision_submit").performClick()

        val outcome = runBlocking { withTimeout(120_000) { result.await() } }

        val success = outcome as ClientToolResult.Success
        val answer = kotlinx.serialization.json.Json.parseToJsonElement(success.text).jsonObject
        assertEquals("signed", answer.text("status"))
        assertEquals(gateId, answer.text("gateId"))
        assertEquals(PhoneDecision.keyId(spki), answer.text("keyId"))
        val decisions = answer["decisions"]!!.jsonArray.map {
            val d = it.jsonObject
            RowDecision(d.text("rowId")!!, GateAction.entries.first { a -> a.wire == d.text("action") }, d.text("note"))
        }
        assertEquals(
            listOf(RowDecision("1", GateAction.APPLY), RowDecision("2", GateAction.EDIT, "use optional chaining"), RowDecision("3", GateAction.SKIP)),
            decisions,
        )
        val decidedAt = answer.text("decidedAt")!!
        val skew = System.currentTimeMillis() - PhoneDecision.parseTimestamp(decidedAt)!!
        assertTrue("signed just now, not at some other time: $skew ms", skew in 0..120_000)
        val signature = Base64.decode(answer.text("signature"), Base64.DEFAULT)
        val rowsHash = PhoneDecision.rowsHash(rows)
        val signedText = PhoneDecision.signedText(gateId, challenge, rowsHash, decidedAt, decisions)
        assertTrue("the signature verifies over the text the store rebuilds from the gate it opened", verifies(spki, signedText.encodeToByteArray(), signature))

        val flipped = decisions.map { if (it.rowId == "1") it.copy(action = GateAction.SKIP) else it }
        assertFalse("a changed decision does not", verifies(spki, PhoneDecision.signedText(gateId, challenge, rowsHash, decidedAt, flipped).encodeToByteArray(), signature))
        assertFalse("another gate's challenge does not", verifies(spki, PhoneDecision.signedText(gateId, "ef".repeat(32), rowsHash, decidedAt, decisions).encodeToByteArray(), signature))
        assertFalse("another gate does not", verifies(spki, PhoneDecision.signedText("g-other", challenge, rowsHash, decidedAt, decisions).encodeToByteArray(), signature))
        assertNull("the card is gone", container.phoneTools.inbox.pending.value)
    }

    @Test
    fun aCancelledDeviceCheckSignsNothingAndTheCardIsGone() {
        needsAScreenLockAndAPerson("back")
        signer.createKey()
        val result = call(tool(), gate("g-chain-cancel-01", "cd".repeat(32)))

        waitForTheCard()
        rows.forEach { choose(it.id, GateAction.APPLY) }
        Log.i(TAG, MARKER)
        rule.onNodeWithTag("decision_submit").performClick()

        val outcome = runBlocking { withTimeout(120_000) { result.await() } }

        val answer = kotlinx.serialization.json.Json.parseToJsonElement((outcome as ClientToolResult.Success).text).jsonObject
        assertEquals("declined", answer.text("status"))
        assertNull("nothing was signed", answer["signature"])
        assertNull(container.phoneTools.inbox.pending.value)
    }

    // --- refusals that need nobody at the keyboard -----------------------------------------------------------------------

    @Test
    fun aPhoneWithNoKeyIsNeverShownTheGate() {
        val result = call(tool(canSign = { signer.status() == DeviceKeyStatus.READY }), gate("g-chain-nokey-01", "cd".repeat(32)))

        val outcome = runBlocking { withTimeout(10_000) { result.await() } }

        assertTrue(outcome is ClientToolResult.Failure)
        assertTrue((outcome as ClientToolResult.Failure).message.contains("no_key"))
        assertFalse("no card was shown for a gate that could not be signed", cardShown())
    }

    @Test
    fun rowsThatDoNotMatchTheirHashAreNeverShown() {
        val changed = rows.map { if (it.id == "2") it.copy(summary = "Delete everything") else it }
        val result = call(tool(canSign = { true }), gate("g-chain-changed-01", "cd".repeat(32), rows = changed, rowsHash = PhoneDecision.rowsHash(rows)))

        val outcome = runBlocking { withTimeout(10_000) { result.await() } }

        assertTrue(outcome is ClientToolResult.Failure)
        assertTrue((outcome as ClientToolResult.Failure).message.contains("rows_changed"))
        assertFalse(cardShown())
    }

    companion object {
        const val TAG = "PhoneChain"
        const val MARKER = "PROMPT_EXPECTED"
    }
}
