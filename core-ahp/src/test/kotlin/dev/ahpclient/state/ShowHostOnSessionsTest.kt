package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.ListSessionsResult
import com.microsoft.agenthostprotocol.generated.SessionStatus
import com.microsoft.agenthostprotocol.generated.SessionSummary
import dev.ahpclient.app.HostRef
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.tunnel.TunnelInfo
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Show host on sessions" in the sessions list. Off, the list is exactly what it was before the setting existed: a row names its host
 * only when several hosts are listed and the rows are not under host headings. On, every row names its host, apart from rows under their
 * host's heading. The setting is display only: it never changes which sessions are listed.
 */
class ShowHostOnSessionsTest {
    private val base: SessionSummary =
        Ahp.json.decodeFromString(ListSessionsResult.serializer(), fixture("live/list-sessions.json")).items.first { it.title == "Session B" }
    private val now = Instant.parse("2026-04-20T12:00:00Z")

    private val rig = HostRef.Tunnel(TunnelInfo("tunnel-rig", "usw2", "rig", 6, 1, emptyList()))
    private val mac = HostRef.Direct(DirectHost("direct:11111111-aaaa", "Mac", "ws://192.168.1.20:9191"))
    private val unnamed = HostRef.Direct(DirectHost("direct:22222222-bbbb", "", "ws://192.168.1.30:9191"))

    private fun session(resource: String, title: String, status: SessionStatus = SessionStatus.IDLE or SessionStatus.IS_READ) =
        base.copy(resource = resource, title = title, status = status, modifiedAt = "2026-04-20T11:00:00Z", createdAt = "2026-04-19T10:00:00Z", project = null)

    private val single = listOf(
        HostSessionEntry(host = mac, summary = session("ahp-session:/1", "Fix login")),
        HostSessionEntry(host = mac, summary = session("ahp-session:/2", "Needs approval", SessionStatus.INPUT_NEEDED)),
    )
    private val multi = single + listOf(
        HostSessionEntry(host = rig, summary = session("ahp-session:/3", "Bench run")),
        HostSessionEntry(host = unnamed, summary = session("ahp-session:/4", "Docs pass")),
    )

    private val filters = listOf(
        SessionFilter.DEFAULT,
        SessionFilter.DEFAULT.copy(condensed = true),
        SessionFilter.DEFAULT.copy(grouping = SessionGrouping.HOST),
        SessionFilter.DEFAULT.copy(grouping = SessionGrouping.WORKSPACE, ordering = SessionOrdering.CREATED),
        SessionFilter.DEFAULT.copy(grouping = SessionGrouping.TIME, showScope = SessionShowScope.ALL),
    )
    private val queries = listOf("", "Mac", "rig", "192.168", "Fix", "nothing matches")

    private fun model(entries: List<HostSessionEntry>, filter: SessionFilter, query: String = "", showHost: Boolean? = null) =
        if (showHost == null) {
            SessionListModel.fromEntries(entries, filter, now, query, ZoneOffset.UTC)
        } else {
            SessionListModel.fromEntries(entries, filter, now, query, ZoneOffset.UTC, showHost = showHost)
        }

    @Test
    fun `off, the list is the same as before the setting existed, for every layout and search`() {
        for (entries in listOf(single, multi)) for (filter in filters) for (query in queries) {
            val off = model(entries, filter, query, showHost = false)
            assertEquals(model(entries, filter, query), off, "filter=$filter query=$query")
            val multiHost = entries === multi
            for (row in off.groups.flatMap { it.rows }) {
                val expected = if (multiHost && filter.grouping != SessionGrouping.HOST) entries.first { it.summary.resource == row.resource }.hostName else null
                assertEquals(expected, row.hostName, "filter=$filter query=$query row=${row.title}")
            }
        }
    }

    @Test
    fun `off, a single host's list made without host entries is unchanged by passing the host's label`() {
        val sessions = single.map { it.summary }
        for (filter in filters) for (query in queries) {
            val before = SessionListModel.from(sessions, false, now, query, filter = filter, zone = ZoneOffset.UTC)
            val off = SessionListModel.from(sessions, false, now, query, filter = filter, zone = ZoneOffset.UTC, hostName = "Mac", showHost = false)
            // Includes the host-grouping heading, which stays "This host".
            assertEquals(before, off, "filter=$filter query=$query")
        }
    }

    @Test
    fun `on, every row names its host, even when only one host is listed`() {
        val one = model(single, SessionFilter.DEFAULT, showHost = true)
        assertTrue(one.showHost)
        assertEquals(listOf("Mac", "Mac"), one.rows.map { it.hostName })

        val several = model(multi, SessionFilter.DEFAULT.copy(condensed = true), showHost = true)
        assertTrue(several.showHost)
        assertEquals(mapOf("Fix login" to "Mac", "Needs approval" to "Mac", "Bench run" to "rig", "Docs pass" to "192.168.1.30"), several.rows.associate { it.title to it.hostName })
    }

    @Test
    fun `on, a single host's list made without host entries names the host passed in`() {
        val on = SessionListModel.from(single.map { it.summary }, false, now, filter = SessionFilter.DEFAULT, zone = ZoneOffset.UTC, hostName = "Mac", showHost = true)
        assertEquals(listOf("Mac", "Mac"), on.rows.map { it.hostName })
    }

    @Test
    fun `on, rows under their host's heading do not repeat it`() {
        val grouped = model(multi, SessionFilter.DEFAULT.copy(grouping = SessionGrouping.HOST), showHost = true)
        assertTrue(grouped.groups.flatMap { it.rows }.all { it.hostName == null })
        assertEquals(setOf("Mac", "rig", "192.168.1.30"), grouped.groups.mapNotNull { it.title }.toSet())
    }

    @Test
    fun `on or off, the same sessions are listed in the same order and groups`() {
        for (entries in listOf(single, multi)) for (filter in filters) for (query in queries) {
            val off = model(entries, filter, query, showHost = false)
            val on = model(entries, filter, query, showHost = true)
            assertEquals(off.rows.map { it.key }, on.rows.map { it.key }, "filter=$filter query=$query")
            assertEquals(off.groups.map { it.key to it.rows.map { r -> r.key } }, on.groups.map { it.key to it.rows.map { r -> r.key } }, "filter=$filter query=$query")
            assertEquals(off.copy(rows = emptyList(), groups = emptyList()), on.copy(rows = emptyList(), groups = emptyList(), showHost = false))
        }
    }

    @Test
    fun `on, searching a single host's name does not suddenly list every session`() {
        val on = model(single, SessionFilter.DEFAULT, query = "Mac", showHost = true)
        assertTrue(on.rows.isEmpty())
    }

    @Test
    fun `the inbox carries each session's host label across hosts, for the screen to show when the setting is on`() {
        val waitingOnRig = HostSessionEntry(host = rig, summary = session("ahp-session:/w", "Approve deploy", SessionStatus.INPUT_NEEDED))
        val finishedOnUnnamed = HostSessionEntry(host = unnamed, summary = session("ahp-session:/f", "Done", SessionStatus.IDLE))
        val inbox = Inbox.fromEntries(listOf(waitingOnRig, finishedOnUnnamed), now)
        assertEquals("rig", inbox.waiting.single().row.hostName)
        assertEquals("192.168.1.30", inbox.finished.single().row.hostName)
        assertNull(Inbox.from(listOf(waitingOnRig.summary), now).waiting.single().row.hostName)
    }
}
