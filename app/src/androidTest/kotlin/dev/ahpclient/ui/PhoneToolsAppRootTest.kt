package dev.ahpclient.ui

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.microsoft.agenthostprotocol.generated.Implementation
import dev.ahpclient.app.AppController
import dev.ahpclient.app.AppState
import dev.ahpclient.app.DirectSessionFactory
import dev.ahpclient.app.HostSessionFactory
import dev.ahpclient.app.LastHostStore
import dev.ahpclient.app.ProEntitlement
import dev.ahpclient.auth.GitHubDeviceAuth
import dev.ahpclient.clienttools.DecisionInbox
import dev.ahpclient.clienttools.PhonePresence
import dev.ahpclient.clienttools.PhoneToolsController
import dev.ahpclient.clienttools.Presence
import dev.ahpclient.data.UiSettings
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.direct.InMemoryDirectHostStore
import dev.ahpclient.phone.DeviceKeyStatus
import dev.ahpclient.phone.GateAction
import dev.ahpclient.phone.GateRow
import dev.ahpclient.phone.PairingInfo
import dev.ahpclient.phone.PhoneDecision
import dev.ahpclient.phone.PhoneDecisionRequest
import dev.ahpclient.phone.PhonePairing
import dev.ahpclient.phone.RowDecision
import dev.ahpclient.security.BlobStore
import dev.ahpclient.security.SecureBox
import dev.ahpclient.security.TokenVault
import dev.ahpclient.state.HostConnector
import dev.ahpclient.state.HostSession
import dev.ahpclient.tunnel.DevTunnelsClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The phone's tools as `AppRoot` wires them, against the real controller: Settings shows the tile only to an app that was given them, the switch
 * sits on top of "Act for me", presence and the decision key are the person's to set, and a gate waiting on the phone puts its card over any screen.
 */
@RunWith(AndroidJUnit4::class)
class PhoneToolsAppRootTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val direct = DirectHost("direct:11111111-aaaa", "Laptop", "ws://192.168.1.20:9187")
    private var appScope: CoroutineScope? = null

    @After
    fun tearDownScope() {
        appScope?.cancel()
        appScope = null
    }

    private class FakePairing : PhonePairing {
        var status = DeviceKeyStatus.MISSING
        val info = PairingInfo("0123456789abcdef0123456789abcdef", "0123 4567 89AB CDEF 0123 4567 89AB CDEF", "QUJDREVGRw==")
        var made = 0

        override fun status() = status

        override fun pairingInfo(): PairingInfo? = if (status == DeviceKeyStatus.READY) info else null

        override fun createKey(): ByteArray {
            made++
            status = DeviceKeyStatus.READY
            return byteArrayOf(1)
        }
    }

    private val pairing = FakePairing()
    private val inbox = DecisionInbox()
    private val phoneTools by lazy { PhoneToolsController(PhonePresence(), inbox, pairing) }

    private fun connectedController(): AppController {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        appScope = scope
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"value":[]}""".toResponseBody("application/json".toMediaType())).build()
            }
            .build()
        val box = object : SecureBox {
            override fun seal(plain: ByteArray, aad: ByteArray): ByteArray = plain.copyOf()
            override fun open(blob: ByteArray, aad: ByteArray): ByteArray = blob.copyOf()
            override fun destroyKey() {}
        }
        val blobStore = object : BlobStore {
            var data: ByteArray? = null
            override suspend fun read(): ByteArray? = data
            override suspend fun write(blob: ByteArray) { data = blob }
            override suspend fun delete() { data = null }
        }
        val lastHost = object : LastHostStore {
            var saved: String? = null
            override suspend fun get(): String? = saved
            override suspend fun set(tunnelId: String) { saved = tunnelId }
        }
        val clientInfo = Implementation(name = "ahp-android-client-test", version = "0.1")
        val directStore = InMemoryDirectHostStore()
        runBlocking { directStore.save(listOf(direct)) }
        val controller = AppController(
            auth = GitHubDeviceAuth(http = http),
            vault = TokenVault(box, blobStore),
            devTunnels = DevTunnelsClient(http = http),
            lastHost = lastHost,
            sessions = HostSessionFactory { info, _ ->
                HostSession(HostConnector { _, _, _ -> awaitCancellation() }, scope, clientInfo, clientId = "client-${info.tunnelId}")
            },
            scope = scope,
            directStore = directStore,
            directSessions = DirectSessionFactory { host, _, _ ->
                HostSession(HostConnector { _, _, _ -> awaitCancellation() }, scope, clientInfo, clientId = "client-${host.id}")
            },
            pro = ProEntitlement(alwaysUnlocked = true),
        )
        controller.start()
        rule.waitUntil(5_000) { controller.state.value is AppState.Hosts }
        controller.connect(direct)
        rule.waitUntil(5_000) { controller.state.value is AppState.Connected }
        return controller
    }

    private fun show(controller: AppController, tools: PhoneToolsController?) {
        val ui = UiSettings(rule.activity.getSharedPreferences("test_ui_phone_tools", Context.MODE_PRIVATE))
        rule.setContent { AppRoot(controller = controller, ui = ui, onOpenGitHub = {}, onCopyCode = {}, phoneTools = tools) }
        rule.waitForIdle()
    }

    private fun openSettings() {
        rule.onNodeWithTag("settings").performClick()
        rule.onNodeWithTag("settings_title").assertIsDisplayed()
    }

    private fun click(tag: String) {
        val node = rule.onNodeWithTag(tag)
        // A dialog's button is not in the scrolling screen: it is already where it can be tapped.
        try {
            node.performScrollTo()
        } catch (_: AssertionError) {
        }
        node.performClick()
    }

    private val request: PhoneDecisionRequest
        get() {
            val rows = listOf(GateRow("1", "Guard null user"), GateRow("2", "Rename helper"))
            return PhoneDecisionRequest("g-0123456789abcdef", "Cycle 1 of 2", rows, PhoneDecision.rowsHash(rows), "ab".repeat(32))
        }

    @Test
    fun anAppGivenNoPhoneToolsShowsNoneOfThem() {
        show(connectedController(), tools = null)

        openSettings()

        rule.onNodeWithTag("interaction_toggle").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("phone_tools_section").assertDoesNotExist()
    }

    @Test
    fun theTileSitsOnTopOfActForMeAndIsOffUntilTheyAreBothTurnedOn() {
        val controller = connectedController()
        show(controller, phoneTools)
        openSettings()

        rule.onNodeWithTag("phone_tools_toggle").performScrollTo().assertIsOff().assertIsNotEnabled()
        rule.onNodeWithTag("phone_tools_hint").assertTextContains("Act for me", substring = true)

        click("interaction_toggle")
        click("interaction_confirm")
        rule.waitUntil(5_000) { controller.interactionAllowed.value }
        rule.onNodeWithTag("phone_tools_toggle").performScrollTo().assertIsEnabled().assertIsOff()
        assertFalse(controller.providingAllowed.value)

        click("phone_tools_toggle")
        rule.onNodeWithTag("phone_tools_dialog_text").assertTextContains("Nothing is offered to a session until you switch it on", substring = true)
        assertFalse("nothing changes until it is confirmed", controller.providingAllowed.value)
        click("phone_tools_confirm")
        rule.waitUntil(5_000) { controller.providingAllowed.value }

        rule.onNodeWithTag("phone_tools_toggle").performScrollTo().assertIsOn()
        rule.onNodeWithTag("phone_presence_section").assertExists()
        rule.onNodeWithTag("phone_sessions_empty").performScrollTo().assertTextContains("no sessions", substring = true)

        click("phone_tools_toggle")
        rule.waitUntil(5_000) { !controller.providingAllowed.value }
        rule.onNodeWithTag("phone_presence_section").assertDoesNotExist()
    }

    @Test
    fun turningActForMeOffTakesThePhoneToolsOffToo() {
        val controller = connectedController()
        show(controller, phoneTools)
        openSettings()
        click("interaction_toggle")
        click("interaction_confirm")
        rule.waitUntil(5_000) { controller.interactionAllowed.value }
        click("phone_tools_toggle")
        click("phone_tools_confirm")
        rule.waitUntil(5_000) { controller.providingAllowed.value }

        click("interaction_toggle")
        rule.waitUntil(5_000) { !controller.interactionAllowed.value }

        assertFalse(controller.providingAllowed.value)
        rule.onNodeWithTag("phone_tools_toggle").performScrollTo().assertIsOff().assertIsNotEnabled()
        rule.onNodeWithTag("phone_presence_section").assertDoesNotExist()
    }

    @Test
    fun whereThePersonIsAndTheirKeyAreSetFromTheTile() {
        val controller = connectedController()
        show(controller, phoneTools)
        openSettings()
        click("interaction_toggle")
        click("interaction_confirm")
        rule.waitUntil(5_000) { controller.interactionAllowed.value }
        click("phone_tools_toggle")
        click("phone_tools_confirm")
        rule.waitUntil(5_000) { controller.providingAllowed.value }

        click("phone_presence_away")
        rule.waitUntil(5_000) { phoneTools.presence.reading.value.state == Presence.AWAY }

        rule.onNodeWithTag("phone_pair_status").performScrollTo().assertTextContains("Not paired", substring = true)
        click("phone_pair_make")
        rule.waitUntil(5_000) { pairing.status == DeviceKeyStatus.READY && phoneTools.pairingView.value?.status == DeviceKeyStatus.READY }
        rule.onNodeWithTag("phone_pair_fingerprint").performScrollTo().assertTextContains("0123 4567 89AB CDEF 0123 4567 89AB CDEF")
        assertEquals(1, pairing.made)
    }

    @Test
    fun aGateWaitingOnThePhonePutsItsCardOverSettingsAndTheAnswerGoesBackToTheInbox() {
        val controller = connectedController()
        show(controller, phoneTools)
        openSettings()

        val answer = CoroutineScope(Dispatchers.Default).async { inbox.ask(request) }
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("decision_card") == 1 }
        rule.onNodeWithTag("decision_text_1").assertIsDisplayed()
        click("decision_1_apply")
        click("decision_2_skip")
        rule.onNodeWithTag("decision_submit").performClick()

        val choices = runBlocking { withTimeout(5_000) { answer.await() } }
        assertEquals(listOf(RowDecision("1", GateAction.APPLY), RowDecision("2", GateAction.SKIP)), choices)
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("decision_card") == 0 }
        rule.onNodeWithTag("settings_title").assertIsDisplayed()
    }

    @Test
    fun anAppGivenNoPhoneToolsNeverShowsACard() {
        show(connectedController(), tools = null)

        CoroutineScope(Dispatchers.Default).async { inbox.ask(request) }.also {
            Thread.sleep(300)
            rule.waitForIdle()
            assertTrue(rule.onAllNodesWithTagCount("decision_card") == 0)
            it.cancel()
        }
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagCount(tag: String): Int =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes(atLeastOneRootRequired = false).size
}
