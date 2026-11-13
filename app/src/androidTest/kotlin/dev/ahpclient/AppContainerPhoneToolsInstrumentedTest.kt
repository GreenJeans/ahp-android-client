package dev.ahpclient

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ahpclient.ahp.ClientResourceReply
import dev.ahpclient.app.InteractionConsent
import dev.ahpclient.clienttools.ClientTool
import dev.ahpclient.clienttools.ClientToolResult
import dev.ahpclient.clienttools.MobileContextPlugin
import dev.ahpclient.clienttools.Presence
import dev.ahpclient.monitor.NotificationPhoneNotifier
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The tools as the container hands them to a host's sessions (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 6.2): the three of Phase A, offered
 * under the host's own switch, one set per session so each has its own notification count, and sharing the presence the Settings screen sets.
 */
@RunWith(AndroidJUnit4::class)
class AppContainerPhoneToolsInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container = (context.applicationContext as AhpApp).container
    private val manager = context.getSystemService(NotificationManager::class.java)

    @Before
    fun allowNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    @After
    fun clearNotifications() {
        manager.activeNotifications.filter { it.tag == NotificationPhoneNotifier.TAG }.forEach { manager.cancel(it.tag, it.id) }
    }

    private fun run(tool: ClientTool, input: JsonObject = JsonObject(emptyMap())): JsonObject =
        kotlinx.serialization.json.Json.parseToJsonElement((runBlocking { tool.run(input) } as ClientToolResult.Success).text).jsonObject

    private fun List<ClientTool>.named(name: String) = first { it.name == name }

    @Test
    fun theHostsSessionsAreOfferedThePhaseATools() {
        val consent = InteractionConsent()

        val provided = container.providedTools(consent)

        assertEquals("Hostline", provided.displayName)
        assertSame("the hosts own choice of sessions, so one host's picks are never another's", consent.providingSessions, provided.sessions)
        assertEquals(listOf("phone_presence", "phone_notify", "phone_request_decision"), provided.toolsFor("ahp-session:/a").map { it.name })
        assertEquals("only tools the person agreed to by turning the feature on confirm themselves", true, provided.toolsFor("ahp-session:/a").all { it.confirmsItself })
    }

    @Test
    fun twoHostsDoNotShareTheirChoices() {
        val a = InteractionConsent()
        val b = InteractionConsent()

        assertNotSame(container.providedTools(a).sessions, container.providedTools(b).sessions)
    }

    @Test
    fun everyHostOffersThePresencePluginAndServesItFromItsOwnRegistry() {
        val a = container.providedTools(InteractionConsent())
        val b = container.providedTools(InteractionConsent())
        val skill = buildJsonObject { put("uri", "${MobileContextPlugin.URI}/skills/mobile-context/SKILL.md") }

        assertEquals(listOf(MobileContextPlugin.URI), a.plugins.map { it.uri })
        assertNotSame("one registry per host", a.resources, b.resources)
        val lease = a.resources.hold(a.plugins)
        try {
            assertTrue("what the host asks for is answered", a.resources.answer("resourceRead", skill) is ClientResourceReply.Result)
            assertNull("serving it on one host serves it on no other", b.resources.answer("resourceRead", skill))
        } finally {
            lease.release()
        }
        assertNull("and nothing is served once it is let go", a.resources.answer("resourceRead", skill))
    }

    @Test
    fun eachSessionHasItsOwnNotificationCount() {
        val provided = container.providedTools(InteractionConsent())
        val a = provided.toolsFor("ahp-session:/a").named("phone_notify")
        val b = provided.toolsFor("ahp-session:/b").named("phone_notify")
        val message = buildJsonObject { put("title", "Hi"); put("body", "there") }

        val fromA = (1..6).map { run(a, message) }
        val fromB = run(b, message)

        assertEquals(List(5) { "true" }, fromA.take(5).map { it["delivered"]!!.jsonPrimitive.content })
        assertEquals("false", fromA[5]["delivered"]!!.jsonPrimitive.content)
        assertEquals("rate_limited", fromA[5]["reason"]!!.jsonPrimitive.content)
        assertEquals("another session's count is its own", "true", fromB["delivered"]!!.jsonPrimitive.content)
    }

    @Test
    fun thePresenceTheSettingsScreenSetsIsTheOneAnAgentReads() {
        val tool = container.providedTools(InteractionConsent()).toolsFor("ahp-session:/a").named("phone_presence")
        runBlocking { container.phoneTools.setPresence(Presence.AT_DESK) }
        assertEquals("at_desk", run(tool)["state"]!!.jsonPrimitive.content)

        runBlocking { container.phoneTools.setPresence(Presence.AWAY) }

        val reading = run(tool)
        assertEquals("away", reading["state"]!!.jsonPrimitive.content)
        assertEquals("true", reading["attached"]!!.jsonPrimitive.content)

        runBlocking { container.phoneTools.setPresence(Presence.AT_DESK) }
    }
}
