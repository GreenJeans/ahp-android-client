package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.ActionEnvelope
import com.microsoft.agenthostprotocol.generated.Implementation
import com.microsoft.agenthostprotocol.generated.ListSessionsResult
import com.microsoft.agenthostprotocol.generated.SessionInputRequest
import com.microsoft.agenthostprotocol.generated.SessionStatus
import com.microsoft.agenthostprotocol.generated.SessionSummary
import com.microsoft.agenthostprotocol.generated.Snapshot
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

private val START: Instant = Instant.parse("2026-12-23T12:00:00Z")

/** How long a waiting row says it has waited: from the first sight of the request that stands, whatever else happens to the session. */
class WaitingEpisodesTest {
    private var now = START
    private val episodes = WaitingEpisodes { now }
    private val root = RootStore(episodes)
    private var seq = 0L

    private val base = Ahp.json.decodeFromString(ListSessionsResult.serializer(), fixture("live/list-sessions.json")).items
        .first { it.resource == SESSION_C }.copy(activity = null)

    private fun minutes(n: Long) {
        now = now.plusSeconds(n * 60)
    }

    /** Last changed a good while before the request: what the row used to count from. */
    private fun summary(status: SessionStatus = SessionStatus.INPUT_NEEDED, modifiedAt: Instant = START.minusSeconds(84 * 60)): SessionSummary =
        base.copy(status = status, modifiedAt = modifiedAt.toString())

    private fun tool(id: String, status: String = "pending-confirmation", kind: String = "toolConfirmation") =
        """{"kind":"$kind","id":"entry-$id-$status","chat":"ahp-chat:/c1","turnId":"t","clientId":"me","toolCall":{"status":"$status","toolCallId":"$id","toolName":"p",
            "displayName":"Run command","invocationMessage":"x","confirmed":"not-needed","success":true,"pastTenseMessage":"y"}}"""

    private fun question(id: String) = """{"kind":"chatInput","id":"entry-$id","chat":"ahp-chat:/c1","request":{"id":"$id","message":"Which season?"}}"""

    private fun subscribed(vararg requests: String) = SessionStore(SESSION_C, episodes).also { seed(it, *requests) }

    private fun seed(store: SessionStore, vararg requests: String) {
        val json = sessionSnapshot(SESSION_C, fromSeq = ++seq, status = if (requests.isEmpty()) 8 else 24, inputNeeded = requests.joinToString(",", "[", "]"))
        store.seed(Ahp.json.decodeFromString(Snapshot.serializer(), json))
    }

    private fun SessionStore.act(action: String) =
        apply(Ahp.json.decodeFromString(ActionEnvelope.serializer(), """{"channel":"$SESSION_C","action":$action,"serverSeq":${++seq}}"""))

    private fun SessionStore.raise(request: String) = act("""{"type":"session/inputNeededSet","request":$request}""")

    private fun SessionStore.clear(entry: String) = act("""{"type":"session/inputNeededRemoved","id":"$entry"}""")

    private fun summaryChanged(changes: String) =
        root.applyNotification("root/sessionSummaryChanged", Json.parseToJsonElement("""{"channel":"ahp-root://","session":"$SESSION_C","changes":$changes}""").jsonObject)

    private fun entries() = root.sessions.value.map { HostSessionEntry(summary = it, waitingSince = episodes.since.value[it.resource]) }

    /** The age both places show; they are one row, so they agree. */
    private fun age(): String {
        val inbox = Inbox.fromEntries(entries(), now).waiting.single().row.whenText
        val listed = SessionListModel.fromEntries(entries(), SessionFilter.DEFAULT, now).rows.single { it.resource == SESSION_C }.whenText
        assertEquals(inbox, listed)
        return inbox
    }

    @Test
    fun `a waiting row counts from the request's first appearance, not from modifiedAt`() {
        root.replaceCatalog(listOf(summary()))
        subscribed(tool("a"))
        minutes(3)

        assertEquals("3m", age())
    }

    @Test
    fun `an unrelated change while the same request stands does not reset the clock`() {
        root.replaceCatalog(listOf(summary()))
        val store = subscribed(tool("a"))
        minutes(5)

        summaryChanged("""{"title":"Renamed","modifiedAt":"$now"}""")
        store.act(titleChanged("Renamed"))
        store.raise(tool("a"))
        minutes(2)

        assertEquals("Renamed", root.sessions.value.single().title)
        assertEquals("7m", age())
    }

    @Test
    fun `a request replaced by a different one starts a new episode`() {
        root.replaceCatalog(listOf(summary()))
        val store = subscribed(tool("a"))
        minutes(30)

        // The list says "waiting" throughout, so only the request's identity tells the two apart.
        seed(store, tool("b"))
        minutes(4)

        assertEquals("4m", age())
    }

    @Test
    fun `a cleared request removes the stamp and a later one starts fresh`() {
        root.replaceCatalog(listOf(summary()))
        val store = subscribed(tool("a"))
        minutes(30)

        store.clear("entry-a-pending-confirmation")
        assertNull(episodes.since.value[SESSION_C])
        summaryChanged("""{"status":${SessionStatus.IN_PROGRESS.rawValue}}""")
        assertNull(episodes.since.value[SESSION_C])
        minutes(10)

        store.raise(tool("b"))
        summaryChanged("""{"status":${SessionStatus.INPUT_NEEDED.rawValue}}""")
        minutes(1)
        assertEquals("1m", age())
    }

    @Test
    fun `the oldest standing request is the one that counts`() {
        root.replaceCatalog(listOf(summary()))
        val store = subscribed(tool("a"))
        minutes(10)
        store.raise(question("q"))
        minutes(5)
        assertEquals("15m", age())

        store.clear("entry-a-pending-confirmation")

        assertEquals("5m", age(), "what is left counts from its own start")
    }

    @Test
    fun `a session known only from the list counts from when the list first said it waits`() {
        root.replaceCatalog(listOf(summary(SessionStatus.IN_PROGRESS)))
        minutes(10)
        summaryChanged("""{"status":${SessionStatus.INPUT_NEEDED.rawValue}}""")
        minutes(6)
        assertEquals("6m", age())

        // Reading what it waits for later names the request; it does not make it new.
        subscribed(tool("a"))
        assertEquals("6m", age())

        summaryChanged("""{"status":${SessionStatus.IN_PROGRESS.rawValue}}""")
        summaryChanged("""{"status":${SessionStatus.INPUT_NEEDED.rawValue}}""")
        assertEquals("now", age(), "it left and came back")
    }

    @Test
    fun `a host that names no request keeps the clock the list started`() {
        root.replaceCatalog(listOf(summary()))
        minutes(6)
        subscribed()

        assertEquals("6m", age())
    }

    @Test
    fun `with no stamp yet the row falls back to modifiedAt`() {
        assertEquals("1h", Inbox.from(listOf(summary()), now).waiting.single().row.whenText)
    }

    @Test
    fun `a saved list starts no clock`() {
        root.seedStale(listOf(summary()))
        summaryChanged("""{"title":"Still saved"}""")

        assertEquals(emptyMap(), episodes.since.value)
        minutes(1)
        root.replaceCatalog(listOf(summary()))
        assertEquals(mapOf(SESSION_C to now), episodes.since.value)
    }

    @Test
    fun `a session that is gone leaves nothing behind`() {
        root.replaceCatalog(listOf(summary()))
        root.applyNotification("root/sessionRemoved", Json.parseToJsonElement("""{"channel":"ahp-root://","session":"$SESSION_C"}""").jsonObject)

        assertEquals(emptyMap(), episodes.since.value)
    }

    @Test
    fun `only waiting rows use the stamp, and rows dated by creation keep their date`() {
        val since = now.minusSeconds(180)
        fun shown(session: SessionSummary, ordering: SessionOrdering) = SessionListModel.row(session, now, ordering, waitingSince = since).whenText

        assertEquals("3m", shown(summary(), SessionOrdering.UPDATED))
        assertEquals("1h", shown(summary(SessionStatus.IDLE), SessionOrdering.UPDATED))
        assertEquals("2h", shown(summary().copy(createdAt = now.minusSeconds(7200).toString()), SessionOrdering.CREATED))
    }

    @Test
    fun `the inbox stamp still follows modifiedAt, so what was read is read again when the session changes`() {
        root.replaceCatalog(listOf(summary()))

        assertEquals(summary().modifiedAt, Inbox.fromEntries(entries(), now).waiting.single().stamp)
    }

    private fun key(json: String) = WaitingEpisodes.keyOf(Ahp.json.decodeFromString(SessionInputRequest.serializer(), json))

    @Test
    fun `each kind of request is known by its own id`() {
        assertEquals("tool|ahp-chat:/c1|a", key(tool("a")))
        assertEquals("input|ahp-chat:/c1|q", key(question("q")))
        assertEquals("unknown|\"n\"", key("""{"kind":"new-kind","id":"n"}"""))
        assertNotEquals(key(tool("a")), key(tool("a", status = "pending-result-confirmation")), "approving the call and approving its result are two requests")
        assertNull(key(tool("a", status = "running", kind = "toolClientExecution")), "work for a client is not a prompt")
    }

    @Test
    fun `a host keeps its clocks when it is connected to again`() {
        val byHost = WaitingEpisodesByHost { now }

        assertSame(byHost.of("h1"), byHost.of("h1"))
        assertNotEquals(byHost.of("h1"), byHost.of("h2"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a dropped connection does not reset the clock`() = runTest {
        val list = """{"items":[${Ahp.json.encodeToString(SessionSummary.serializer(), summary())}]}"""
        val script = { HostScript(listJson = list, inputNeeded = "[${tool("a")}]") }
        val connector = ScriptedConnector(script(), script())
        val host = HostSession(connector, backgroundScope, Implementation(name = "test", version = "0"), Backoff(jitter = 0.0), "client-1", episodes = episodes)
        host.start()
        host.connection.first { it == ConnState.Online }
        host.openSession(SESSION_C).state.first { it != null }
        assertEquals(mapOf(SESSION_C to START), host.episodes.since.value)
        minutes(9)

        host.restart()
        host.connection.first { it != ConnState.Online }
        host.connection.first { it == ConnState.Online }

        assertEquals(2, connector.sockets.size)
        assertEquals(mapOf(SESSION_C to START), host.episodes.since.value)
    }
}
