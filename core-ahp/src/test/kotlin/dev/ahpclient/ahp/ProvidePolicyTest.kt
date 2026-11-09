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
    fun `INTERACT with providing allows its own actions and the three, and nothing else`() {
        val tier = CapabilityPolicy.INTERACT.withProviding()
        assertTrue(tier.name == "INTERACT+PROVIDE")
        for (type in provide + setOf("chat/turnStarted", "chat/toolCallConfirmed", "chat/inputCompleted")) tier.check("dispatchAction", type)
        for (type in listOf("terminal/input", "session/isArchivedChanged", "session/customizationToggled", "chat/toolCallStart", "chat/toolCallResultConfirmed2", "session/chatAdded")) {
            assertFailsWith<CapabilityDeniedException>(type) { tier.check("dispatchAction", type) }
        }
        for (method in listOf("createSession", "disposeSession", "authenticate", "resourceWrite", "createTerminal")) {
            assertFailsWith<CapabilityDeniedException>(method) { tier.check(method) }
        }
    }

    @Test
    fun `MANAGE with providing keeps the management actions and commands`() {
        val tier = CapabilityPolicy.MANAGE.withProviding()
        assertTrue(tier.canManage && tier.canDispatch)
        for (type in provide + setOf("session/isArchivedChanged", "chat/turnStarted")) tier.check("dispatchAction", type)
        tier.check("createSession")
        assertFailsWith<CapabilityDeniedException> { tier.check("dispatchAction", "terminal/input") }
    }

    @Test
    fun `a tier that cannot dispatch cannot provide tools`() {
        assertFailsWith<IllegalStateException> { CapabilityPolicy.READ.withProviding() }
    }

    @Test
    fun `providing does not loosen what a chat's settings may be set to`() {
        val tier = CapabilityPolicy.INTERACT.withProviding()
        assertFailsWith<CapabilityDeniedException> {
            tier.checkContent(CapabilityPolicy.CHAT_CONFIG_CHANGED, kotlinx.serialization.json.buildJsonObject {
                put("type", kotlinx.serialization.json.JsonPrimitive("chat/configChanged"))
                put("config", kotlinx.serialization.json.buildJsonObject { put("sandbox", kotlinx.serialization.json.JsonPrimitive("off")) })
            })
        }
    }
}
