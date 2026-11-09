package dev.ahpclient.ahp

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What offering tools adds to a tier, and that no tier the app already uses gets it (Nexus integration spec, M14). */
class ProvidePolicyTest {
    private val provide = CapabilityPolicy.PROVIDE_ACTIONS

    @Test
    fun `the three actions that offer tools are exactly these`() {
        assertTrue(provide == setOf("session/activeClientSet", "session/activeClientRemoved", "chat/toolCallComplete"))
    }

    @Test
    fun `READ, INTERACT and MANAGE still refuse every one of them`() {
        for (tier in listOf(CapabilityPolicy.READ, CapabilityPolicy.INTERACT, CapabilityPolicy.MANAGE)) {
            for (type in provide) assertFailsWith<CapabilityDeniedException>("${tier.name} $type") { tier.check("dispatchAction", type) }
        }
    }

    @Test
    fun `INTERACT with providing allows its own actions anywhere, and the three only on the channels it was given`() {
        val on = mutableSetOf("ahp-session:/a", "ahp-chat:/a")
        val tier = CapabilityPolicy.INTERACT.withProviding { on }
        assertTrue(tier.name == "INTERACT+PROVIDE")
        for (type in setOf("chat/turnStarted", "chat/toolCallConfirmed", "chat/inputCompleted")) tier.check("dispatchAction", type, "ahp-chat:/anything")
        for (type in provide) for (channel in on) tier.check("dispatchAction", type, channel)
        for (type in listOf("terminal/input", "session/isArchivedChanged", "session/customizationToggled", "chat/toolCallStart", "chat/toolCallResultConfirmed2", "session/chatAdded")) {
            assertFailsWith<CapabilityDeniedException>(type) { tier.check("dispatchAction", type, "ahp-chat:/a") }
        }
        for (method in listOf("createSession", "disposeSession", "authenticate", "resourceWrite", "createTerminal")) {
            assertFailsWith<CapabilityDeniedException>(method) { tier.check(method) }
        }
    }

    @Test
    fun `the three are refused on any other channel, with no channel, and the moment a channel is taken out`() {
        val on = mutableSetOf("ahp-session:/a", "ahp-chat:/a")
        val tier = CapabilityPolicy.INTERACT.withProviding { on }
        for (type in provide) {
            assertFailsWith<CapabilityDeniedException>("$type elsewhere") { tier.check("dispatchAction", type, "ahp-session:/b") }
            assertFailsWith<CapabilityDeniedException>("$type with no channel") { tier.check("dispatchAction", type) }
            assertFailsWith<CapabilityDeniedException>("$type root") { tier.check("dispatchAction", type, "ahp:/root") }
        }
        tier.check("dispatchAction", "chat/toolCallComplete", "ahp-chat:/a")
        on.remove("ahp-chat:/a")
        assertFailsWith<CapabilityDeniedException> { tier.check("dispatchAction", "chat/toolCallComplete", "ahp-chat:/a") }
        tier.check("dispatchAction", "session/activeClientRemoved", "ahp-session:/a")
        on.clear()
        assertFailsWith<CapabilityDeniedException> { tier.check("dispatchAction", "session/activeClientRemoved", "ahp-session:/a") }
    }

    @Test
    fun `MANAGE with providing keeps the management actions and commands`() {
        val tier = CapabilityPolicy.MANAGE.withProviding { setOf("c") }
        assertTrue(tier.canManage && tier.canDispatch)
        for (type in provide) tier.check("dispatchAction", type, "c")
        for (type in setOf("session/isArchivedChanged", "chat/turnStarted")) tier.check("dispatchAction", type, "other")
        tier.check("createSession")
        assertFailsWith<CapabilityDeniedException> { tier.check("dispatchAction", "terminal/input", "c") }
    }

    @Test
    fun `a tier that cannot dispatch cannot provide tools`() {
        assertFailsWith<IllegalStateException> { CapabilityPolicy.READ.withProviding { setOf("c") } }
    }

    @Test
    fun `providing does not loosen what a chat's settings may be set to`() {
        val tier = CapabilityPolicy.INTERACT.withProviding { setOf("c") }
        assertFailsWith<CapabilityDeniedException> {
            tier.checkContent(CapabilityPolicy.CHAT_CONFIG_CHANGED, kotlinx.serialization.json.buildJsonObject {
                put("type", kotlinx.serialization.json.JsonPrimitive("chat/configChanged"))
                put("config", kotlinx.serialization.json.buildJsonObject { put("sandbox", kotlinx.serialization.json.JsonPrimitive("off")) })
            })
        }
    }
}
