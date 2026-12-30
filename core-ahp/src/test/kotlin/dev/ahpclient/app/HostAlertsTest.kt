package dev.ahpclient.app

import dev.ahpclient.direct.DirectHost
import dev.ahpclient.platform.Instant
import dev.ahpclient.platform.parseInstant
import dev.ahpclient.state.FinishedChoices
import dev.ahpclient.state.FinishedWatch
import dev.ahpclient.state.HostChoices
import dev.ahpclient.tunnel.TunnelInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Settings grouped by task, and each host's own notification switches: the choices, the words, and the list that leads to them. */
class HostAlertsTest {
    private val now = parseInstant("2026-12-26T12:00:00Z")
    private val devBox = TunnelInfo("t-dev", "usw2", "dev-box", 6, 1, emptyList())
    private val buildBox = TunnelInfo("t-build", "usw2", "build-box", 6, 1, emptyList())
    private val laptop = DirectHost("direct:1", "Laptop", "ws://192.168.1.20:9187")
    private val catalog = HostCatalog(
        list = HostList.Loaded(listOf(HostEntry(devBox, isLastUsed = true), HostEntry(buildBox, isLastUsed = false))),
        direct = listOf(DirectEntry(laptop, isLastUsed = false)),
    )

    private fun rows(
        monitoring: HostChoices = HostChoices(),
        finished: FinishedChoices = FinishedChoices(),
        pushOn: Set<String> = emptySet(),
        arrivals: PushArrivals = PushArrivals.Recorded(),
        pro: Boolean = true,
        catalog: HostCatalog = this.catalog,
        connected: List<HostRef> = listOf(HostRef.Tunnel(buildBox)),
    ) = HostAlertRows.of(connected, catalog, monitoring, finished, pushOn, arrivals, pro, now)

    @Test
    fun `Settings is grouped by task, in the ruled order`() {
        assertEquals(listOf("Notifications", "Accounts", "Appearance", "Interaction", "About, legal and Pro"), SettingsGroup.entries.map { it.title })
    }

    @Test
    fun `a host's own choice wins over the one carried over from the whole app`() {
        val fresh = HostChoices()
        assertFalse(fresh.isOn("a"))
        assertFalse(fresh.any)

        val upgraded = HostChoices(carriedOver = true, byHost = mapOf("a" to false))
        assertFalse(upgraded.isOn("a"))
        assertTrue(upgraded.isOn("b"))
        assertTrue(upgraded.any)

        assertFalse(HostChoices(byHost = mapOf("a" to false)).any)
        assertTrue(HostChoices(byHost = mapOf("a" to false, "b" to true)).any)
    }

    @Test
    fun `picked sessions count on every host, every-session only on its own`() {
        val choices = FinishedChoices(HostChoices(byHost = mapOf("a" to true)), setOf("s"))

        assertEquals(FinishedWatch(all = true, sessions = setOf("s")), choices.forHost("a"))
        assertEquals(FinishedWatch(all = false, sessions = setOf("s")), choices.forHost("b"))
    }

    @Test
    fun `each host is listed once, the connected ones first`() {
        assertEquals(listOf("build-box", "Laptop", "dev-box"), rows().map { it.name })
        assertEquals(listOf("build-box", "Laptop"), rows(catalog = catalog.copy(list = HostList.Loading)).map { it.name })
        assertEquals(emptyList(), rows(catalog = HostCatalog(HostList.Empty), connected = emptyList()))
    }

    @Test
    fun `a row says what its own host is set to`() {
        val byId = rows(
            monitoring = HostChoices(byHost = mapOf("t-build" to true)),
            finished = FinishedChoices(HostChoices(byHost = mapOf("t-build" to true, "direct:1" to true))),
            pushOn = setOf("t-build", "t-dev"),
            arrivals = PushArrivals.Recorded(mapOf("t-build" to now.minusSeconds(3 * 3600))),
        ).associate { it.hostId to it.summary }

        assertEquals("Push on, last arrived 3h ago · Monitored · Finished alerts on", byId["t-build"])
        assertEquals("Push on, none recorded yet", byId["t-dev"])
        assertEquals("Finished alerts need monitoring or push", byId["direct:1"])
        assertEquals(
            "Push on · Finished alerts on",
            rows(finished = FinishedChoices(HostChoices(byHost = mapOf("t-build" to true))), pushOn = setOf("t-build"), arrivals = PushArrivals.NotRecorded).first().summary,
            "push alone is enough to hear of a finish",
        )
        assertEquals("All off", rows().first().summary)
        assertEquals("Push on", rows(pushOn = setOf("t-build"), arrivals = PushArrivals.NotRecorded).first().summary)
        assertEquals("Requires Pro", rows(pushOn = setOf("t-build"), pro = false).first().summary)
    }

    @Test
    fun `the push line says when one last arrived, that none has, or that it is not recorded`() {
        fun line(at: Instant?) = HostAlertText.lastPush(PushArrivals.Recorded(at?.let { mapOf("h" to it) } ?: emptyMap()), "h", now)

        assertEquals("Last push arrived just now.", line(now.minusSeconds(5)))
        assertEquals("Last push arrived 14m ago.", line(now.minusSeconds(14 * 60)))
        assertEquals("Last push arrived 2d ago.", line(now.minusSeconds(2 * 86_400)))
        assertTrue(line(now.minusSeconds(60L * 86_400)).startsWith("Last push arrived on "), "an old one is a date, not an age")
        assertEquals(HostAlertText.PUSH_NONE, line(null))
        assertEquals(HostAlertText.PUSH_NOT_RECORDED, HostAlertText.lastPush(PushArrivals.NotRecorded, "h", now))
    }

    @Test
    fun `the monitor words say why it would not be heard`() {
        fun words(on: Boolean = true, allowed: Boolean = true, pro: Boolean = true, shown: Boolean = true) = HostAlertText.monitor(on, allowed, pro, shown)

        assertEquals("Requires Pro.", words(pro = false))
        assertEquals("Off: updates only while open.", words(on = false, shown = false))
        assertTrue("blocked" in words(allowed = false))
        assertTrue("only the host shown is monitored" in words(shown = false))
        assertTrue("notifies you when a session needs you" in words())
    }

    @Test
    fun `the finished words say that it is off, on, or on with nothing to hear it by`() {
        assertEquals("Requires Pro.", HostAlertText.finishedAll(on = true, heard = true, proUnlocked = false))
        assertEquals("Off: per-session alerts only.", HostAlertText.finishedAll(on = false, heard = true, proUnlocked = true))
        assertEquals("On: you are told when a session stops.", HostAlertText.finishedAll(on = true, heard = true, proUnlocked = true))
        assertEquals("On, but needs Monitor in background or this host's notifications.", HostAlertText.finishedAll(on = true, heard = false, proUnlocked = true))
    }
}
