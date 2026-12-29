package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.ListSessionsResult
import com.microsoft.agenthostprotocol.generated.SessionStatus
import com.microsoft.agenthostprotocol.generated.SessionSummary
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A search covers every session the hosts listed: what the filters hide is found too, and kept apart from the rows. */
class SessionFindTest {
    private val now = Instant.parse("2026-10-24T12:00:00Z")
    private val read = SessionStatus.IDLE or SessionStatus.IS_READ
    private val base: SessionSummary =
        Ahp.json.decodeFromString(ListSessionsResult.serializer(), fixture("live/list-sessions.json")).items.first { it.title == "Session B" }

    private fun session(id: String, title: String, provider: String = "claude", modifiedAt: String = "2026-10-24T10:00:00Z", createdAt: String = modifiedAt, status: SessionStatus = read) =
        base.copy(resource = "ahp-session:/$id", title = title, provider = provider, modifiedAt = modifiedAt, createdAt = createdAt, status = status)

    private fun find(entries: List<HostSessionEntry>, query: String, filter: SessionFilter = SessionFilter.DEFAULT) =
        SessionListModel.fromEntries(SessionCatalog.sortedEntries(entries), filter, now, query, ZoneOffset.UTC)

    private fun entries(vararg sessions: SessionSummary) = sessions.map { HostSessionEntry(summary = it) }

    private val recent = session("recent", "Fix login")
    private val old = session("old", "Fix logout", modifiedAt = "2026-01-05T10:00:00Z")
    private val other = session("other", "Fix login copy", provider = "copilotcli")

    @Test
    fun `a session older than the recent window is found`() {
        val m = find(entries(recent, old), "fix log")

        assertEquals(listOf("Fix login"), m.rows.map { it.title })
        assertEquals(listOf("Fix logout"), m.foundOutsideFilter.map { it.title })
    }

    @Test
    fun `a session on a facet that is not chosen is found`() {
        val m = find(entries(recent, other), "login", SessionFilter(providers = setOf("claude")))

        assertEquals(listOf("Fix login"), m.rows.map { it.title })
        assertEquals(listOf("Fix login copy"), m.foundOutsideFilter.map { it.title })
    }

    @Test
    fun `without a search nothing outside the filters is listed`() {
        assertTrue(find(entries(recent, old), "  ").foundOutsideFilter.isEmpty())
    }

    @Test
    fun `a session outside the filters that does not match is not found`() {
        assertTrue(find(entries(recent, old), "login").foundOutsideFilter.isEmpty())
    }

    @Test
    fun `finding outside the filters changes neither the counts nor the filter`() {
        val searched = find(entries(recent, old), "logout")
        val plain = find(entries(recent, old), "")

        assertEquals(plain.summary, searched.summary)
        assertEquals(plain.hiddenByFilter, searched.hiddenByFilter)
        assertEquals(plain.filter, searched.filter)
        assertTrue(searched.rows.isEmpty())
        assertEquals(1, searched.foundOutsideFilter.size)
    }

    @Test
    fun `the same address on two hosts is two sessions, one in the list and one outside it`() {
        val here = HostSessionEntry(hostId = "h1", hostName = "Mac", session = recent)
        val there = HostSessionEntry(hostId = "h2", hostName = "Desk", session = recent)

        val m = find(listOf(here, there), "login", SessionFilter(hostIds = setOf("h1")))

        assertEquals(listOf("h1"), m.rows.map { it.hostId })
        assertEquals(listOf("h2"), m.foundOutsideFilter.map { it.hostId })
    }

    @Test
    fun `what is found outside follows the list's order`() {
        val a = session("a", "Old a", modifiedAt = "2026-02-02T10:00:00Z", createdAt = "2026-01-01T10:00:00Z")
        val b = session("b", "Old b", modifiedAt = "2026-02-01T10:00:00Z", createdAt = "2026-01-02T10:00:00Z")

        assertEquals(listOf("Old a", "Old b"), find(entries(b, a), "old").foundOutsideFilter.map { it.title })
        assertEquals(listOf("Old b", "Old a"), find(entries(a, b), "old", SessionFilter(ordering = SessionOrdering.CREATED)).foundOutsideFilter.map { it.title })
    }
}
