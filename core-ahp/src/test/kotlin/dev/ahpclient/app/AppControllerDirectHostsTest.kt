package dev.ahpclient.app

import dev.ahpclient.auth.GitHubDeviceAuth
import dev.ahpclient.auth.GitHubToken
import dev.ahpclient.auth.Secret
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.direct.ExportedHost
import dev.ahpclient.direct.HostExportCodec
import dev.ahpclient.direct.HostExportEntry
import dev.ahpclient.direct.HostExportRead
import dev.ahpclient.direct.InMemoryDirectHostStore
import dev.ahpclient.security.DirectHostVault
import dev.ahpclient.security.FakeBox
import dev.ahpclient.security.FakeStore
import dev.ahpclient.security.SessionListCache
import dev.ahpclient.security.TokenVault
import dev.ahpclient.security.VaultLoad
import dev.ahpclient.state.Backoff
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.HostConnector
import dev.ahpclient.state.HostScript
import dev.ahpclient.state.HostSession
import dev.ahpclient.state.ScriptedConnector
import dev.ahpclient.state.fixture
import dev.ahpclient.tunnel.DemoAhpHost
import dev.ahpclient.tunnel.DevTunnelsClient
import com.microsoft.agenthostprotocol.generated.Implementation
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

private class RecordingLastHost(var id: String? = null) : LastHostStore {
    override suspend fun get(): String? = id

    override suspend fun set(tunnelId: String) {
        id = tunnelId
    }
}

/** Hosts added by address: usable with no GitHub sign-in, each with a permission and a token of its own. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppControllerDirectHostsTest {
    private val clientInfo = Implementation(name = "ahp-android-client-test", version = "0.0.1")
    private val savedToken = GitHubToken(Secret("ghu_saved"), Secret("ghr_saved"), null)

    private class Rig(
        val server: MockWebServer,
        val controller: AppController,
        val github: TokenVault,
        val directStore: InMemoryDirectHostStore,
        val directVault: DirectHostVault,
        val directBlob: FakeStore,
        val lastHost: RecordingLastHost,
        val consents: MutableMap<String, InteractionConsent>,
        val consentSettings: MutableMap<String, Pair<dev.ahpclient.app.FakeInteractionSettings, dev.ahpclient.app.FakeInteractionSettings>>,
        val tokensSeen: MutableList<Pair<String, String?>>,
        val connectors: MutableList<ScriptedConnector>,
        val cache: SessionListCache,
        val cacheStore: FakeStore,
    ) {
        val state get() = controller.state.value
    }

    private val laptop = DirectHost("direct:11111111-aaaa", "Laptop", "ws://192.168.1.20:9187")
    private val other = DirectHost("direct:22222222-bbbb", "Server", "wss://agents.example.com")

    private suspend fun TestScope.withRig(
        saved: List<DirectHost> = emptyList(),
        tokens: Map<String, String> = emptyMap(),
        lastId: String? = null,
        allowed: Set<String> = emptySet(),
        managed: Set<String> = emptySet(),
        autoConnect: Boolean = false,
        signedIn: Boolean = false,
        afterSignOut: suspend () -> Unit = {},
        script: () -> HostScript = { HostScript() },
        block: suspend Rig.() -> Unit,
    ) = MockWebServer().use { server ->
        server.start()
        val githubStore = FakeStore()
        val github = TokenVault(FakeBox(), githubStore)
        if (signedIn) github.save(savedToken)
        val directBlob = FakeStore()
        val directVault = DirectHostVault(FakeBox(), directBlob)
        tokens.forEach { (id, token) -> directVault.put(id, Secret(token)) }
        val store = InMemoryDirectHostStore(saved)
        val last = RecordingLastHost(lastId)
        val connectors = mutableListOf<ScriptedConnector>()
        val seen = mutableListOf<Pair<String, String?>>()
        val consents = mutableMapOf<String, InteractionConsent>()
        val settings = mutableMapOf<String, Pair<FakeInteractionSettings, FakeInteractionSettings>>()
        val cacheStore = FakeStore()
        val cache = SessionListCache(FakeBox(), cacheStore)
        val tunnelFactory = HostSessionFactory { tunnel, accessToken ->
            val scripted = ScriptedConnector(script(), script(), script()).also { connectors += it }
            HostSession(HostConnector { id, seq, scope: CoroutineScope -> accessToken(); scripted.connect(id, seq, scope) }, backgroundScope, clientInfo, Backoff(), clientId = "client-${tunnel.tunnelId}")
        }
        val directFactory = DirectSessionFactory { host, token, consent ->
            val scripted = ScriptedConnector(script(), script(), script()).also { connectors += it }
            val connector = HostConnector { id, seq, scope: CoroutineScope ->
                seen += host.id to token()?.reveal()
                scripted.policy = consent.policy()
                scripted.connect(id, seq, scope)
            }
            HostSession(connector, backgroundScope, clientInfo, Backoff(), clientId = "client-${host.id}", cache = cache, cacheKey = host.id)
        }
        val controller = AppController(
            GitHubDeviceAuth(baseUrl = server.url("/").toString()), github, DevTunnelsClient(serviceUrl = server.url("/").toString()), last, tunnelFactory, backgroundScope,
            autoConnect = { autoConnect },
            afterSignOut = afterSignOut,
            sessionCache = cache,
            directStore = store,
            directVault = directVault,
            directSessions = directFactory,
            directConsent = { host ->
                val i = FakeInteractionSettings(saved = host.id in allowed)
                val m = FakeInteractionSettings(saved = host.id in managed)
                settings[host.id] = i to m
                InteractionConsent(i, true, m).also { consents[host.id] = it }
            },
        )
        Rig(server, controller, github, store, directVault, directBlob, last, consents, settings, seen, connectors, cache, cacheStore).block()
    }

    private suspend fun Rig.awaitHosts(): HostCatalog {
        controller.state.first { it is AppState.Hosts }
        return controller.hosts.first { it.list !is HostList.Loading }
    }

    @Test
    fun `with hosts added and no sign in the app opens on the host list, not the sign in screen`() = runTest {
        withRig(saved = listOf(laptop, other)) {
            controller.start()
            val hosts = awaitHosts()

            assertEquals(HostList.NotSignedIn, hosts.list)
            assertEquals(listOf("Laptop", "Server"), hosts.direct.map { it.host.name })
            assertFalse(controller.isSignedIn)
        }
    }

    @Test
    fun `a tapped push on a cold start connects to the host whose key opened it and opens the session it lists`() = runTest {
        withRig(saved = listOf(laptop, other)) {
            controller.start()
            controller.openFromPush(other.id, "ahp-session:/00000000-0000-4000-8000-000000000001")
            val open = controller.state.first { (it as? AppState.Connected)?.open != null } as AppState.Connected
            assertEquals(other.id, open.host.id)
            assertEquals("ahp-session:/00000000-0000-4000-8000-000000000001", open.open?.uri)
        }
    }

    @Test
    fun `a tapped push naming a session that host does not list shows that host's inbox`() = runTest {
        withRig(saved = listOf(laptop, other)) {
            controller.start()
            awaitHosts()
            controller.connect(laptop)
            controller.openFromPush(other.id, "ahp-session:/not-listed")
            val connected = controller.state.first { it is AppState.Connected && it.host.id == other.id } as AppState.Connected
            connected.session.connection.first { it == ConnState.Online }
            connected.session.root.stale.first { !it }
            runCurrent()
            val after = assertIs<AppState.Connected>(state)
            assertEquals(other.id, after.host.id)
            assertNull(after.open)
        }
    }

    @Test
    fun `a tapped push for a host this app does not know is ignored`() = runTest {
        withRig(saved = listOf(laptop)) {
            controller.start()
            awaitHosts()
            controller.openFromPush("direct:removed-since", "ahp-session:/00000000-0000-4000-8000-000000000001")
            runCurrent()
            assertIs<AppState.Hosts>(state)
            assertTrue(connectors.isEmpty())
        }
    }

    @Test
    fun `with nothing added and no sign in the sign in screen is shown, with the way to skip it`() = runTest {
        withRig {
            controller.start()
            runCurrent()
            assertEquals(AppState.SignedOut(SignInStep.Idle, null), state)

            controller.useDirectHosts()

            assertIs<AppState.Hosts>(state)
            val hosts = controller.hosts.value
            assertEquals(HostList.NotSignedIn, hosts.list)
            assertTrue(hosts.direct.isEmpty())
        }
    }

    @Test
    fun `a host is added, kept with its token in the vault, and connected to with no github token`() = runTest {
        withRig {
            controller.start()
            runCurrent()
            controller.useDirectHosts()

            val added = assertIs<AppController.AddHostResult.Added>(controller.addDirectHost("  Laptop ", "192.168.1.20", " tok-1 "))

            assertEquals("ws://192.168.1.20:9191", added.host.url, "a bare address gets ahpd's standard port")
            assertEquals("Laptop", added.host.name)
            assertEquals(listOf(added.host), directStore.load())
            assertEquals("tok-1", directVault.get(added.host.id)?.reveal())
            assertEquals(listOf(added.host), controller.hosts.value.direct.map { it.host })

            controller.connect(added.host)
            val connected = assertIs<AppState.Connected>(state)
            connected.session.connection.first { it == ConnState.Online }

            assertEquals(HostRef.Direct(added.host), connected.host)
            assertEquals(listOf<Pair<String, String?>>(added.host.id to "tok-1"), tokensSeen)
            assertEquals(0, server.requestCount, "no call to GitHub or the Dev Tunnels service")
            assertEquals(added.host.id, lastHost.id)
        }
    }

    @Test
    fun `the name defaults to the host and a host that takes no token keeps none`() = runTest {
        withRig {
            controller.start()
            runCurrent()
            controller.useDirectHosts()

            val added = assertIs<AppController.AddHostResult.Added>(controller.addDirectHost("", "localhost:9187", ""))

            assertEquals("localhost", added.host.name)
            assertNull(directVault.get(added.host.id))
            assertNull(directBlob.blob)
        }
    }

    @Test
    fun `an address that is refused, repeated or one too many is not added`() = runTest {
        withRig(saved = List(20) { DirectHost("direct:%08d-x".format(it), "h$it", "wss://h$it.example.com") }) {
            controller.start()
            runCurrent()
            assertTrue(assertIs<AppController.AddHostResult.Invalid>(controller.addDirectHost("x", "wss://new.example.com", "")).reason.contains("as many"))
        }
        withRig(saved = listOf(laptop)) {
            controller.start()
            runCurrent()
            assertTrue(assertIs<AppController.AddHostResult.Invalid>(controller.addDirectHost("x", "8.8.8.8:9187", "")).reason.contains("wss://"))
            assertTrue(assertIs<AppController.AddHostResult.Invalid>(controller.addDirectHost("again", "192.168.1.20:9187", "")).reason.contains("already added"))
            assertTrue(assertIs<AppController.AddHostResult.Invalid>(controller.addDirectHost("x", "ws://192.168.1.9:9187/?tkn=abc", "")).reason.contains("token"))
            assertEquals(listOf(laptop), directStore.load())
        }
    }

    @Test
    fun `a host that could not be saved is not added and leaves no token behind`() = runTest {
        withRig {
            controller.start()
            runCurrent()
            controller.useDirectHosts()
            val failing = object : dev.ahpclient.direct.DirectHostStore {
                override suspend fun load() = emptyList<DirectHost>()
                override suspend fun save(hosts: List<DirectHost>) = throw IOException("disk full")
            }
            val c = AppController(
                GitHubDeviceAuth(baseUrl = server.url("/").toString()), github, DevTunnelsClient(serviceUrl = server.url("/").toString()), lastHost,
                { _, _ -> error("unused") }, backgroundScope, directStore = failing, directVault = directVault,
                directSessions = DirectSessionFactory { _, _, _ -> error("unused") },
            )
            c.start()
            runCurrent()

            assertEquals(AppController.AddHostResult.NotSaved, c.addDirectHost("x", "192.168.1.9", "tok"))
            assertNull(directBlob.blob)
        }
    }

    @Test
    fun `a new direct host starts read only and its permission is its own`() = runTest {
        withRig(saved = listOf(laptop, other), allowed = setOf(laptop.id)) {
            controller.start()
            awaitHosts()

            controller.connect(other)
            val connected = assertIs<AppState.Connected>(state)
            connected.session.connection.first { it == ConnState.Online }
            assertFalse(controller.interactionAllowed.value)
            assertFalse(connected.session.canInteract.value)
            assertEquals("Server", controller.consentScope)

            // Allowing it here is allowed here only.
            assertTrue(controller.setInteraction(true))
            assertTrue(controller.interactionAllowed.value)
            assertTrue(consentSettings.getValue(other.id).first.saved)
            assertTrue(consentSettings.getValue(laptop.id).first.writes.isEmpty(), "the other host choice is untouched")
            connected.session.connection.first { it == ConnState.Online }
            runCurrent()
            assertTrue(connected.session.canInteract.value)

            controller.disconnect()
            awaitHosts()
            assertNull(controller.consentScope)
            assertFalse(controller.interactionAllowed.value, "back on the tunnel hosts' own permission")
        }
    }

    @Test
    fun `the write gate names the consent while the host is read only and clears once it may act`() = runTest {
        withRig(saved = listOf(laptop, other), allowed = setOf(laptop.id)) {
            controller.start()
            awaitHosts()

            controller.connect(other)
            val connected = assertIs<AppState.Connected>(state)
            connected.session.connection.first { it == ConnState.Online }
            assertEquals(WriteGate.CONSENT_OFF, controller.writeGate(connected.session).first())
            assertEquals(WriteGate.CONSENT_OFF, WriteGatePointer.shown(controller.writeGate(connected.session).first(), connected.session.canInteract.value))

            assertTrue(controller.setInteraction(true))
            assertNull(controller.writeGate(connected.session).first())
            connected.session.connection.first { it == ConnState.Online }
            runCurrent()
            assertNull(WriteGatePointer.shown(controller.writeGate(connected.session).first(), connected.session.canInteract.value))
        }
    }

    @Test
    fun `the write gate of a session that is not connected is null`() = runTest {
        withRig(saved = listOf(laptop)) {
            controller.start()
            awaitHosts()
            controller.connect(laptop)
            val connected = assertIs<AppState.Connected>(state)
            controller.disconnect()
            awaitHosts()
            assertNull(controller.writeGate(connected.session).first())
        }
    }

    @Test
    fun `a host that was allowed before connects under that tier`() = runTest {
        withRig(saved = listOf(laptop), allowed = setOf(laptop.id)) {
            controller.start()
            awaitHosts()

            controller.connect(laptop)
            val connected = assertIs<AppState.Connected>(state)
            connected.session.connection.first { it == ConnState.Online }
            runCurrent()

            assertTrue(controller.interactionAllowed.value)
            assertTrue(connected.session.canInteract.value)
            assertFalse(connected.session.canManage.value)
            assertFalse(controller.managementAllowed.value)
        }
    }

    @Test
    fun `permission flags follow the host switched to`() = runTest {
        withRig(saved = listOf(laptop, other), allowed = setOf(laptop.id)) {
            controller.start()
            awaitHosts()
            val seen = mutableListOf<Boolean>()
            val job = backgroundScope.launch { controller.interactionAllowed.collect { seen += it } }
            runCurrent()

            controller.connect(laptop)
            runCurrent()
            controller.disconnect()
            runCurrent()
            controller.connect(other)
            runCurrent()
            job.cancel()

            assertEquals(listOf(false, true, false), seen)
        }
    }

    @Test
    fun `removing a host removes its token, its permission and the saved list, and disconnects it`() = runTest {
        withRig(saved = listOf(laptop, other), tokens = mapOf(laptop.id to "tok-L", other.id to "tok-S"), allowed = setOf(laptop.id)) {
            controller.start()
            awaitHosts()
            controller.connect(laptop)
            (state as AppState.Connected).session.connection.first { it == ConnState.Online }
            cache.save(laptop.id, emptyList())

            controller.removeDirectHost(laptop.id)

            assertIs<AppState.Hosts>(state)
            assertEquals(listOf(other), directStore.load())
            assertNull(directVault.get(laptop.id))
            assertEquals("tok-S", directVault.get(other.id)?.reveal())
            assertNull(cacheStore.blob)
            assertFalse(consentSettings.getValue(laptop.id).first.saved)
            assertEquals(listOf(other), controller.hosts.value.direct.map { it.host })
        }
    }

    @Test
    fun `editing a host changes it in place - same id, tier, position and last used mark - and the next connect uses the new address and token`() = runTest {
        withRig(saved = listOf(laptop, other), tokens = mapOf(laptop.id to "tok-old"), lastId = laptop.id, allowed = setOf(laptop.id)) {
            controller.start()
            awaitHosts()

            val saved = assertIs<AppController.EditHostResult.Saved>(controller.editDirectHost(laptop.id, " Desk ", "192.168.1.20:9191", "tok-new"))

            assertEquals(DirectHost(laptop.id, "Desk", "ws://192.168.1.20:9191"), saved.host)
            assertEquals(listOf(saved.host, other), directStore.load(), "same entry, same place in the saved list")
            assertEquals("tok-new", directVault.get(laptop.id)?.reveal())
            val entry = controller.hosts.value.direct.single { it.host.id == laptop.id }
            assertEquals(saved.host, entry.host)
            assertTrue(entry.isLastUsed, "the last used mark is the id's, so it stays")
            assertTrue(consentSettings.getValue(laptop.id).first.writes.isEmpty(), "the saved tier is not touched")

            // The list item the screen held before the edit is stale: connecting through it still uses what was saved.
            controller.connect(laptop)
            val connected = assertIs<AppState.Connected>(state)
            connected.session.connection.first { it == ConnState.Online }
            runCurrent()
            assertEquals(HostRef.Direct(saved.host), connected.host)
            assertEquals(listOf<Pair<String, String?>>(laptop.id to "tok-new"), tokensSeen)
            assertTrue(controller.interactionAllowed.value, "connected under the tier it had before the edit")
        }
    }

    @Test
    fun `an edit that leaves the token untouched keeps the saved token for the next connect`() = runTest {
        withRig(saved = listOf(laptop), tokens = mapOf(laptop.id to "tok-keep")) {
            controller.start()
            awaitHosts()

            assertIs<AppController.EditHostResult.Saved>(controller.editDirectHost(laptop.id, "Laptop", "192.168.1.20:9191", null))
            assertIs<AppController.EditHostResult.Saved>(controller.editDirectHost(laptop.id, "Laptop", "192.168.1.20:9191", "   "))

            assertEquals("tok-keep", directVault.get(laptop.id)?.reveal())
            assertTrue(controller.directHostHasToken(laptop.id))
            controller.connect(laptop)
            (state as AppState.Connected).session.connection.first { it == ConnState.Online }
            assertEquals(listOf<Pair<String, String?>>(laptop.id to "tok-keep"), tokensSeen)
        }
    }

    @Test
    fun `an edit to a refused or already added address is rejected and the saved host is unchanged`() = runTest {
        withRig(saved = listOf(laptop, other), tokens = mapOf(laptop.id to "tok-old")) {
            controller.start()
            awaitHosts()

            val refused = assertIs<AppController.EditHostResult.Invalid>(controller.editDirectHost(laptop.id, "Desk", "8.8.8.8:9191", "tok-new"))
            assertTrue(refused.reason.contains("wss://"))
            val repeated = assertIs<AppController.EditHostResult.Invalid>(controller.editDirectHost(laptop.id, "Desk", "wss://agents.example.com", "tok-new"))
            assertTrue(repeated.reason.contains("Server"))
            assertIs<AppController.EditHostResult.Invalid>(controller.editDirectHost("direct:gone-0000", "Desk", "192.168.1.30", null))

            assertEquals(listOf(laptop, other), directStore.load())
            assertEquals("tok-old", directVault.get(laptop.id)?.reveal())
            assertEquals(listOf(laptop, other), controller.hosts.value.direct.map { it.host })
        }
    }

    @Test
    fun `an edit to the host's own address is not a duplicate, and an explicit old port is kept`() = runTest {
        withRig(saved = listOf(laptop)) {
            controller.start()
            awaitHosts()

            val saved = assertIs<AppController.EditHostResult.Saved>(controller.editDirectHost(laptop.id, "Renamed", laptop.url, null))
            assertEquals("ws://192.168.1.20:9187", saved.host.url)
            assertEquals("Renamed", saved.host.name)
        }
    }

    @Test
    fun `an edit that could not be saved changes neither the host nor its token`() = runTest {
        withRig(tokens = mapOf(laptop.id to "tok-old")) {
            val failing = object : dev.ahpclient.direct.DirectHostStore {
                override suspend fun load() = listOf(laptop)
                override suspend fun save(hosts: List<DirectHost>) = throw IOException("disk full")
            }
            val c = AppController(
                GitHubDeviceAuth(baseUrl = server.url("/").toString()), github, DevTunnelsClient(serviceUrl = server.url("/").toString()), lastHost,
                { _, _ -> error("unused") }, backgroundScope, directStore = failing, directVault = directVault,
                directSessions = DirectSessionFactory { _, _, _ -> error("unused") },
            )
            c.start()
            runCurrent()

            assertEquals(AppController.EditHostResult.NotSaved, c.editDirectHost(laptop.id, "Desk", "192.168.1.30", "tok-new"))
            assertEquals("tok-old", directVault.get(laptop.id)?.reveal(), "the old token is put back")
            assertEquals(listOf(laptop), c.hosts.value.direct.map { it.host })
        }
    }

    @Test
    fun `editing the address of the connected host ends that connection, and a rename alone is shown in place`() = runTest {
        withRig(saved = listOf(laptop)) {
            controller.start()
            awaitHosts()
            controller.connect(laptop)
            val first = assertIs<AppState.Connected>(state)
            first.session.connection.first { it == ConnState.Online }

            assertIs<AppController.EditHostResult.Saved>(controller.editDirectHost(laptop.id, "Desk", laptop.url, null))
            val renamed = assertIs<AppState.Connected>(state)
            assertSame(first.session, renamed.session, "a new name alone does not reconnect")
            assertEquals("Desk", renamed.host.name)
            assertEquals(listOf("Desk"), controller.connectedHosts.value.map { it.host.name })

            assertIs<AppController.EditHostResult.Saved>(controller.editDirectHost(laptop.id, "Desk", "192.168.1.20:9191", null))
            assertIs<AppState.Hosts>(state, "the connection to the old address is ended")
        }
    }

    @Test
    fun `signing out of github leaves hosts added by address and their tokens alone`() = runTest {
        withRig(saved = listOf(laptop), tokens = mapOf(laptop.id to "tok-L"), signedIn = true) {
            server.enqueue(MockResponse().setBody(fixture("list-tunnels.json")).addHeader("Content-Type", "application/json"))
            controller.start()
            awaitHosts()
            assertTrue(controller.isSignedIn)

            controller.signOut()
            controller.state.first { it is AppState.SignedOut }
            runCurrent()

            assertFalse(controller.isSignedIn)
            assertEquals(listOf(laptop), directStore.load())
            assertEquals("tok-L", directVault.get(laptop.id)?.reveal())
            controller.useDirectHosts()
            assertEquals(listOf(laptop), controller.hosts.value.direct.map { it.host })
        }
    }

    @Test
    fun `signing out of github while a direct host is connected leaves that connection and the screen alone`() = runTest {
        var afterSignOutRan = 0
        withRig(saved = listOf(laptop), tokens = mapOf(laptop.id to "tok-L"), signedIn = true, afterSignOut = { afterSignOutRan++ }) {
            server.enqueue(MockResponse().setBody(fixture("list-tunnels.json")).addHeader("Content-Type", "application/json"))
            controller.start()
            controller.hosts.first { it.list is HostList.Loaded }
            controller.connect(laptop)
            val connected = assertIs<AppState.Connected>(state)
            connected.session.connection.first { it == ConnState.Online }
            val seen = mutableListOf<AppState>()
            val watching = backgroundScope.launch { controller.state.collect { seen += it } }
            runCurrent()

            controller.signOut()
            runCurrent()

            assertFalse(controller.isSignedIn)
            assertEquals(VaultLoad.Absent, github.load(), "the GitHub sign-in is forgotten")
            assertEquals(HostList.NotSignedIn, controller.hosts.value.list, "tunnel discovery shows nothing once signed out")
            assertSame(connected, state, "the direct host never used the GitHub sign-in, so its screen stays")
            assertTrue(seen.none { it is AppState.SignedOut }, "the sign-in screen never took over: $seen")
            assertEquals(ConnState.Online, connected.session.connection.value)
            assertEquals(1, connectors.single().sockets.size, "the direct connection was never dropped and remade")
            assertEquals(listOf(laptop.id), controller.connectedHosts.value.map { it.host.id })
            assertEquals(listOf(laptop), controller.hosts.value.direct.map { it.host })
            assertEquals("tok-L", directVault.get(laptop.id)?.reveal())
            assertEquals(0, afterSignOutRan, "background monitoring still has the direct host to watch")
            watching.cancel()
        }
    }

    @Test
    fun `signing out of github with a tunnel host and a direct host connected ends only the tunnel connection`() = runTest {
        withRig(saved = listOf(laptop), signedIn = true) {
            val tunnelSession = connectedToTunnel().session
            controller.connectHost(HostRef.Direct(laptop))
            val directSession = controller.connectedHosts.value.first { it.host.id == laptop.id }.session
            directSession.connection.first { it == ConnState.Online }
            // The tunnel host in front: signing out must hand the screen to the direct host, not to the sign-in screen.
            controller.connectHost(HostRef.Tunnel(tunnel("test-tunnel-1")))
            assertEquals("test-tunnel-1", (state as AppState.Connected).host.id)

            controller.signOut()
            runCurrent()

            assertEquals(ConnState.Stopped, tunnelSession.connection.value, "the tunnel host was reached through the sign-in")
            assertEquals(ConnState.Online, directSession.connection.value)
            val now = assertIs<AppState.Connected>(state)
            assertSame(directSession, now.session)
            assertEquals(listOf(laptop.id), controller.connectedHosts.value.map { it.host.id })
            assertEquals(HostList.NotSignedIn, controller.hosts.value.list)
            assertFalse(controller.isSignedIn)
        }
    }

    @Test
    fun `signed in, the tunnel hosts and the added hosts are listed together, and a tunnel failure does not hide the added ones`() = runTest {
        withRig(saved = listOf(laptop), signedIn = true) {
            server.enqueue(MockResponse().setResponseCode(503))
            controller.start()
            val hosts = awaitHosts()

            assertIs<HostList.Failed>(hosts.list)
            assertEquals(listOf(laptop), hosts.direct.map { it.host })
        }
    }

    @Test
    fun `a direct host and a tunnel host are never live together`() = runTest {
        withRig(saved = listOf(laptop, other)) {
            controller.start()
            awaitHosts()
            controller.connect(laptop)
            val first = assertIs<AppState.Connected>(state)

            controller.connect(other)

            assertEquals(HostRef.Direct(laptop), first.host)
            assertEquals(HostRef.Direct(laptop), (state as AppState.Connected).host, "a second connect from a screen that is not the host list is ignored")
            assertEquals(1, connectors.size)
        }
    }

    private fun Rig.tunnel(id: String) = ((controller.hosts.value.list as HostList.Loaded).hosts).first { it.tunnel.tunnelId == id }.tunnel

    /** Signed in with the fixture's tunnel hosts and [saved] ones added by address, connected to the first tunnel host and online. */
    private suspend fun Rig.connectedToTunnel(): AppState.Connected {
        server.enqueue(MockResponse().setBody(fixture("list-tunnels.json")).addHeader("Content-Type", "application/json"))
        controller.start()
        awaitHosts()
        controller.connect(tunnel("test-tunnel-1"))
        return assertIs<AppState.Connected>(state).also { it.session.connection.first { c -> c == ConnState.Online } }
    }

    @Test
    fun `switching from a tunnel host to a direct one connects at that host's own tier, and back at the tunnel tier`() = runTest {
        withRig(saved = listOf(laptop), tokens = mapOf(laptop.id to "tok-L"), allowed = setOf(laptop.id), signedIn = true) {
            val tunnelSession = connectedToTunnel().session
            assertFalse(controller.interactionAllowed.value)
            assertNull(controller.consentScope)

            controller.switchHost(HostRef.Direct(laptop))
            val direct = assertIs<AppState.Connected>(state)
            direct.session.connection.first { it == ConnState.Online }
            runCurrent()

            assertEquals(HostRef.Direct(laptop), direct.host)
            assertEquals(ConnState.Stopped, tunnelSession.connection.value)
            assertEquals(listOf<Pair<String, String?>>(laptop.id to "tok-L"), tokensSeen)
            assertTrue(controller.interactionAllowed.value, "the laptop was allowed")
            assertTrue(direct.session.canInteract.value)
            assertEquals("Laptop", controller.consentScope)
            assertEquals(laptop.id, lastHost.id)

            controller.switchHost(HostRef.Tunnel(tunnel("test-tunnel-1")))
            val back = assertIs<AppState.Connected>(state)
            back.session.connection.first { it == ConnState.Online }
            runCurrent()

            assertEquals(ConnState.Stopped, direct.session.connection.value)
            assertFalse(controller.interactionAllowed.value, "back on the tunnel hosts' own permission, not the laptop's")
            assertFalse(back.session.canInteract.value)
            assertNull(controller.consentScope)
        }
    }

    @Test
    fun `switching between two direct hosts never carries one host's permission to the other`() = runTest {
        withRig(saved = listOf(laptop, other), allowed = setOf(laptop.id)) {
            controller.start()
            awaitHosts()
            controller.connect(laptop)
            (state as AppState.Connected).session.connection.first { it == ConnState.Online }
            runCurrent()
            assertTrue(controller.interactionAllowed.value)

            controller.switchHost(HostRef.Direct(other))
            val second = assertIs<AppState.Connected>(state)
            second.session.connection.first { it == ConnState.Online }
            runCurrent()

            assertFalse(controller.interactionAllowed.value, "the server was never allowed")
            assertFalse(second.session.canInteract.value)
            assertEquals("Server", controller.consentScope)
            // Allowing it now is allowed there only.
            assertTrue(controller.setInteraction(true))
            assertTrue(consentSettings.getValue(other.id).first.saved)
            assertTrue(consentSettings.getValue(laptop.id).first.writes.isEmpty())
        }
    }

    @Test
    fun `switching to a direct host that was removed is ignored and leaves the connected host alone`() = runTest {
        withRig(saved = listOf(laptop), signedIn = true) {
            val connected = connectedToTunnel()

            controller.switchHost(HostRef.Direct(other))
            runCurrent()

            assertSame(connected, state)
            assertEquals(ConnState.Online, connected.session.connection.value)
            assertEquals(1, connectors.size)
        }
    }

    @Test
    fun `removing a host that was switched to disconnects it, and the other hosts stay listed`() = runTest {
        withRig(saved = listOf(laptop, other), signedIn = true) {
            connectedToTunnel()
            controller.switchHost(HostRef.Direct(laptop))
            (state as AppState.Connected).session.connection.first { it == ConnState.Online }

            controller.removeDirectHost(laptop.id)

            assertIs<AppState.Hosts>(state)
            assertEquals(listOf(other), controller.hosts.value.direct.map { it.host })
        }
    }

    @Test
    fun `a host added or removed while another is connected shows in the catalog at once`() = runTest {
        withRig(saved = listOf(laptop), signedIn = true) {
            val connected = connectedToTunnel()

            val added = assertIs<AppController.AddHostResult.Added>(controller.addDirectHost("Box", "192.168.1.30", ""))
            assertEquals(setOf(laptop, added.host), controller.hosts.value.direct.map { it.host }.toSet())

            controller.removeDirectHost(laptop.id)
            assertEquals(listOf(added.host), controller.hosts.value.direct.map { it.host })
            assertSame(connected, state)
        }
    }

    @Test
    fun `a sign-in that GitHub refuses while a direct host is connected is dropped, and the direct connection stays up`() = runTest {
        withRig(saved = listOf(laptop), signedIn = true) {
            server.enqueue(MockResponse().setBody(fixture("list-tunnels.json")).addHeader("Content-Type", "application/json"))
            controller.start()
            awaitHosts()
            controller.connect(laptop)
            val connected = assertIs<AppState.Connected>(state)
            connected.session.connection.first { it == ConnState.Online }
            server.enqueue(MockResponse().setResponseCode(401).setBody("{}"))

            controller.refreshHosts()
            controller.hosts.first { it.list == HostList.NotSignedIn }
            runCurrent()

            assertSame(connected, state, "the direct host never used the GitHub sign-in")
            assertEquals(ConnState.Online, connected.session.connection.value)
            assertEquals(VaultLoad.Absent, github.load(), "the refused sign-in is forgotten")
            assertEquals(listOf(laptop), controller.hosts.value.direct.map { it.host })
        }
    }

    @Test
    fun `a permission saved after a switch to another host reconnects nothing on that host`() = runTest {
        withRig(saved = listOf(laptop, other)) {
            controller.start()
            awaitHosts()
            controller.connect(laptop)
            (state as AppState.Connected).session.connection.first { it == ConnState.Online }
            runCurrent()
            val hold = CompletableDeferred<Unit>()
            consentSettings.getValue(laptop.id).first.hold = hold
            val saving = backgroundScope.async { controller.setInteraction(true) }
            runCurrent()

            controller.switchHost(HostRef.Direct(other))
            val second = assertIs<AppState.Connected>(state)
            second.session.connection.first { it == ConnState.Online }
            runCurrent()
            hold.complete(Unit)
            assertTrue(saving.await())
            runCurrent()

            assertTrue(consentSettings.getValue(laptop.id).first.saved, "the laptop's choice was kept")
            assertEquals(1, connectors[1].sockets.size, "the server's connection was not dropped for the laptop's change")
            assertEquals(ConnState.Online, second.session.connection.value)
        }
    }

    @Test
    fun `a switch made while connected moves the last used mark and order in the catalog`() = runTest {
        withRig(saved = listOf(laptop), signedIn = true) {
            connectedToTunnel()
            fun tunnels() = (controller.hosts.value.list as HostList.Loaded).hosts.map { it.tunnel.tunnelId to it.isLastUsed }
            assertEquals(listOf("test-tunnel-1" to true, "test-tunnel-2" to false), tunnels())

            controller.switchHost(HostRef.Tunnel(tunnel("test-tunnel-2")))
            assertEquals(listOf("test-tunnel-2" to true, "test-tunnel-1" to false), tunnels(), "the offline host that is now last used goes first")

            controller.switchHost(HostRef.Direct(laptop))
            assertEquals(listOf(false, false), tunnels().map { it.second })
            assertEquals(listOf(true), controller.hosts.value.direct.map { it.isLastUsed })
        }
    }

    @Test
    fun `a host that is no longer on the list cannot be connected to`() = runTest {
        withRig(saved = listOf(laptop)) {
            controller.start()
            awaitHosts()

            controller.connect(other)

            assertIs<AppState.Hosts>(state)
            assertTrue(connectors.isEmpty())
        }
    }

    @Test
    fun `the last host, when it is a direct one, is connected to by itself with no sign in, only when allowed`() = runTest {
        withRig(saved = listOf(laptop, other), lastId = other.id, autoConnect = false) {
            controller.start()
            awaitHosts()
            runCurrent()
            assertIs<AppState.Hosts>(state)
            assertEquals(other.id, controller.hosts.value.direct.first().host.id, "the last used one is listed first")
            assertTrue(controller.hosts.value.direct.first().isLastUsed)
        }
        withRig(saved = listOf(laptop, other), lastId = other.id, autoConnect = true, tokens = mapOf(other.id to "tok-S")) {
            controller.start()
            val connected = controller.state.first { it is AppState.Connected } as AppState.Connected
            connected.session.connection.first { it == ConnState.Online }

            assertEquals(HostRef.Direct(other), connected.host)
            assertEquals(listOf<Pair<String, String?>>(other.id to "tok-S"), tokensSeen)
        }
    }

    @Test
    fun `ensureConnected makes the connection for a notification button when the last host is a direct one`() = runTest {
        withRig(saved = listOf(laptop), lastId = laptop.id, autoConnect = true) {
            controller.start()

            assertTrue(controller.ensureConnected(10_000))
            assertEquals(HostRef.Direct(laptop), (state as AppState.Connected).host)
        }
    }

    @Test
    fun `from the host list of a person who is not signed in, signing in starts the sign in`() = runTest {
        withRig(saved = listOf(laptop)) {
            server.enqueue(MockResponse().setBody("""{"device_code":"dc","user_code":"ABCD-1234","verification_uri":"https://github.com/login/device","expires_in":900,"interval":5}""").addHeader("Content-Type", "application/json"))
            controller.start()
            awaitHosts()

            controller.signIn()
            val signedOut = controller.state.first { it is AppState.SignedOut && it.step is SignInStep.AwaitingApproval }

            assertIs<AppState.SignedOut>(signedOut)
        }
    }

    @Test
    fun `signing in with GitHub while connected to a direct host keeps the direct connection up and loads the tunnel hosts`() = runTest {
        withRig(saved = listOf(laptop)) {
            val deviceCode = """{"device_code":"dc","user_code":"ABCD-1234","verification_uri":"https://github.com/login/device","expires_in":900,"interval":0}"""
            val approved = """{"access_token":"ghu_secret","token_type":"bearer","expires_in":28800,"refresh_token":"ghr_secret"}"""
            server.enqueue(MockResponse().setBody(deviceCode).addHeader("Content-Type", "application/json"))
            server.enqueue(MockResponse().setBody(approved).addHeader("Content-Type", "application/json"))
            server.enqueue(MockResponse().setBody(fixture("list-tunnels.json")).addHeader("Content-Type", "application/json"))
            controller.start()
            awaitHosts()
            controller.connect(laptop)
            val connected = assertIs<AppState.Connected>(state)
            connected.session.connection.first { it == ConnState.Online }

            controller.signIn()
            val hosts = controller.hosts.first { it.list is HostList.Loaded }

            assertSame(connected, state, "the direct host connection was never dropped")
            assertEquals(ConnState.Online, connected.session.connection.value)
            assertTrue(controller.isSignedIn)
            assertEquals(SignInStep.Idle, hosts.signInStep)
            assertEquals(listOf("test-tunnel-1", "test-tunnel-2"), (hosts.list as HostList.Loaded).hosts.map { it.tunnel.tunnelId })
            assertEquals(listOf(laptop), hosts.direct.map { it.host })
        }
    }

    @Test
    fun `cancelling or failing a sign-in while connected to a direct host leaves the direct connection untouched`() = runTest {
        withRig(saved = listOf(laptop)) {
            val deviceCode = """{"device_code":"dc","user_code":"ABCD-1234","verification_uri":"https://github.com/login/device","expires_in":900,"interval":60}"""
            server.enqueue(MockResponse().setBody(deviceCode).addHeader("Content-Type", "application/json"))
            controller.start()
            awaitHosts()
            controller.connect(laptop)
            val connected = assertIs<AppState.Connected>(state)
            connected.session.connection.first { it == ConnState.Online }

            controller.signIn()
            val awaiting = controller.hosts.first { it.signInStep is SignInStep.AwaitingApproval }
            assertEquals("ABCD-1234", (awaiting.signInStep as SignInStep.AwaitingApproval).userCode)
            // A second call while awaiting approval is ignored.
            controller.signIn()
            assertEquals(1, server.requestCount)

            controller.cancelSignIn()
            assertEquals(SignInStep.Idle, controller.hosts.value.signInStep)
            assertSame(connected, state)

            // A failed device-code request records the error on HostCatalog.signInStep without disturbing the direct host.
            server.enqueue(MockResponse().setResponseCode(503))
            controller.signIn()
            val failed = controller.hosts.first { it.signInStep is SignInStep.Failed }
            assertTrue((failed.signInStep as SignInStep.Failed).message.isNotBlank())
            assertSame(connected, state)
        }
    }

    @Test
    fun `without a way to build direct sessions nothing can be added`() = runTest {
        withRig {
            val bare = AppController(
                GitHubDeviceAuth(baseUrl = server.url("/").toString()), github, DevTunnelsClient(serviceUrl = server.url("/").toString()), lastHost,
                { _, _ -> error("unused") }, backgroundScope,
            )
            bare.start()
            runCurrent()
            assertIs<AppController.AddHostResult.Invalid>(bare.addDirectHost("x", "192.168.1.9", ""))
        }
    }

    // ---- the automations master switch (root config) -------------------------------------------------------------

    private fun masterSwitchScript(hostId: String) = HostScript(
        automations = "{}",
        rootConfig = dev.ahpclient.state.rootConfigJson(value = false),
        onDispatch = { params -> dev.ahpclient.state.echoOf(params, dev.ahpclient.state.SNAPSHOT_SEQ + 1, clientId = "client-$hostId") },
    )

    @Test
    fun `on a direct host with the manage tier a confirmed flip writes merge-only to that host`() = runTest {
        withRig(saved = listOf(laptop), allowed = setOf(laptop.id), managed = setOf(laptop.id), script = { masterSwitchScript(laptop.id) }) {
            controller.start()
            awaitHosts()
            controller.connect(laptop)
            val connected = assertIs<AppState.Connected>(state)
            connected.session.connection.first { it == ConnState.Online }
            connected.session.canManage.first { it }

            val view = controller.masterSwitch(laptop.id)!!.second
            assertEquals(dev.ahpclient.state.MasterSwitchView.Shown(on = false, writable = true, block = null), view)
            // The only way to a write: the host-wide confirm, naming this host, and a yes to it.
            val prompt = dev.ahpclient.state.MasterSwitch.prompt(view, laptop.id, laptop.name, true)!!
            assertEquals("Turn on automations on Laptop?", prompt.title)
            assertTrue(sentDispatches().isEmpty(), "asking sends nothing")

            assertEquals(dev.ahpclient.state.RootWriteResult.Done, controller.setAutomationsEnabled(prompt.confirm()))
            val sent = sentDispatches().single()
            assertEquals("ahp-root://", sent["channel"]!!.jsonPrimitive.content)
            assertEquals("""{"type":"root/configChanged","config":{"automationsEnabled":true}}""", sent["action"].toString())
            assertEquals(true, (controller.masterSwitch(laptop.id)!!.second as dev.ahpclient.state.MasterSwitchView.Shown).on)
            // Now on: asking to turn it on again has nothing to confirm.
            assertEquals(null, dev.ahpclient.state.MasterSwitch.prompt(controller.masterSwitch(laptop.id)!!.second, laptop.id, laptop.name, true))
        }
    }

    @Test
    fun `a confirmation is bound to its host and re-checked - another host's id, or a host no longer writable, sends nothing`() = runTest {
        withRig(saved = listOf(laptop), allowed = setOf(laptop.id), script = { masterSwitchScript(laptop.id) }) {
            controller.start()
            awaitHosts()
            controller.connect(laptop)
            val connected = assertIs<AppState.Connected>(state)
            connected.session.connection.first { it == ConnState.Online }

            // Not on the manage tier: the screen offers no prompt at all...
            val view = controller.masterSwitch(laptop.id)!!.second
            assertEquals(dev.ahpclient.state.MasterSwitchBlock.NEEDS_MANAGE, (view as dev.ahpclient.state.MasterSwitchView.Shown).block)
            assertEquals(null, dev.ahpclient.state.MasterSwitch.prompt(view, laptop.id, laptop.name, true))
            // ...and a stale yes (given while it was writable) is refused when it arrives, as is one for a host that is not connected.
            assertEquals(dev.ahpclient.state.RootWriteResult.NotAllowed, controller.setAutomationsEnabled(dev.ahpclient.state.HostWideConfirmation(laptop.id, true)))
            assertEquals(dev.ahpclient.state.RootWriteResult.NotAllowed, controller.setAutomationsEnabled(dev.ahpclient.state.HostWideConfirmation(other.id, true)))
            assertTrue(sentDispatches().isEmpty())
        }
    }

    @Test
    fun `a host that types the key as non-boolean offers no prompt, and a confirmation for it sends nothing`() = runTest {
        val stringTyped = """{"schema":{"type":"object","properties":{"automationsEnabled":{"type":"string","title":"A"}}},"values":{}}"""
        withRig(saved = listOf(laptop), allowed = setOf(laptop.id), managed = setOf(laptop.id), script = { HostScript(automations = "{}", rootConfig = stringTyped) }) {
            controller.start()
            awaitHosts()
            controller.connect(laptop)
            val connected = assertIs<AppState.Connected>(state)
            connected.session.connection.first { it == ConnState.Online }
            connected.session.canManage.first { it }

            val view = controller.masterSwitch(laptop.id)!!.second
            assertEquals(dev.ahpclient.state.MasterSwitchBlock.UNSUPPORTED_TYPE, (view as dev.ahpclient.state.MasterSwitchView.Shown).block)
            assertEquals(null, dev.ahpclient.state.MasterSwitch.prompt(view, laptop.id, laptop.name, true))
            assertEquals(dev.ahpclient.state.RootWriteResult.NotAllowed, controller.setAutomationsEnabled(dev.ahpclient.state.HostWideConfirmation(laptop.id, true)))
            assertTrue(sentDispatches().isEmpty())
        }
    }

    private fun hostsFile(vararg entries: String) = """{"format":"hostline-hosts","version":1,"hosts":[${entries.joinToString(",")}]}"""

    @Test
    fun `an export holds each host with its token and neither the demo host nor any id`() = runTest {
        val demo = DirectHost("direct:33333333-cccc", DemoAhpHost.NAME, DemoAhpHost.URL)
        withRig(saved = listOf(laptop, demo, other), tokens = mapOf(laptop.id to "tok-1")) {
            controller.start()
            awaitHosts()

            val text = controller.exportHosts()

            val read = assertIs<HostExportRead.Entries>(HostExportCodec.decode(text))
            assertEquals(
                listOf(ExportedHost(laptop.name, laptop.url, Secret("tok-1")), ExportedHost(other.name, other.url, null)),
                read.entries.map { assertIs<HostExportEntry.Valid>(it).host },
            )
            assertFalse(text.contains(DirectHost.ID_PREFIX))
        }
    }

    @Test
    fun `tokens that cannot be read fail the export instead of leaving them out`() = runTest {
        withRig(saved = listOf(laptop), tokens = mapOf(laptop.id to "tok-1")) {
            controller.start()
            awaitHosts()
            directBlob.readFailure = IOException("disk")
            assertFailsWith<IOException> { controller.exportHosts() }
        }
    }

    @Test
    fun `an export restores the hosts on a new install, under new ids, and they connect with their tokens`() = runTest {
        var text = ""
        withRig(saved = listOf(laptop, other), tokens = mapOf(laptop.id to "tok-1")) {
            controller.start()
            awaitHosts()
            text = controller.exportHosts()
        }
        withRig {
            controller.start()
            runCurrent()
            controller.useDirectHosts()

            assertEquals(ImportSummary.Done(2, 0, emptyList(), 0, 0), controller.importHosts(text))

            val hosts = directStore.load()
            assertEquals(listOf(laptop.name to laptop.url, other.name to other.url), hosts.map { it.name to it.url })
            assertTrue(hosts.none { it.id == laptop.id || it.id == other.id })
            assertEquals(hosts.toSet(), controller.hosts.value.direct.map { it.host }.toSet())
            assertNull(directVault.get(hosts[1].id))
            controller.connect(hosts[0])
            assertIs<AppState.Connected>(state).session.connection.first { it == ConnState.Online }
            assertEquals(listOf<Pair<String, String?>>(hosts[0].id to "tok-1"), tokensSeen)
        }
    }

    @Test
    fun `an imported host may not act, whatever the file says`() = runTest {
        withRig {
            controller.start()
            runCurrent()
            controller.useDirectHosts()
            val claims = """"interaction":true,"management":true,"allowed":true,"consent":{"interact":true,"manage":true}"""

            controller.importHosts(hostsFile("""{"id":"${laptop.id}","name":"Laptop","url":"${laptop.url}",$claims}"""))

            val host = directStore.load().single()
            assertTrue(host.id != laptop.id)
            controller.connect(host)
            assertIs<AppState.Connected>(state)
            runCurrent()
            assertFalse(controller.interactionAllowed.first())
            assertFalse(controller.managementAllowed.first())
            val (interact, manage) = consentSettings.getValue(host.id)
            assertFalse(interact.saved || manage.saved)
        }
    }

    @Test
    fun `an import adds what it can and counts what it cannot, leaving a host already there as it was`() = runTest {
        withRig(saved = listOf(laptop), tokens = mapOf(laptop.id to "mine")) {
            controller.start()
            awaitHosts()

            val summary = controller.importHosts(
                hostsFile(
                    """{"name":"Other name","url":"192.168.1.20:9187","token":"theirs"}""",
                    """{"name":"Public","url":"ws://8.8.8.8:9187"}""",
                    """{"name":"New","url":"wss://new.example.com","token":"n"}""",
                    """{"name":"New again","url":"wss://new.example.com"}""",
                ),
            )

            val done = assertIs<ImportSummary.Done>(summary)
            assertEquals(listOf(1, 2, 0, 0), listOf(done.added, done.alreadyPresent, done.overLimit, done.notSaved))
            assertEquals("“Public”", done.invalid.single().label)
            assertEquals(listOf("Laptop", "New"), directStore.load().map { it.name })
            assertEquals("mine", directVault.get(laptop.id)?.reveal())
        }
    }

    @Test
    fun `an import stops at the limit and says how many were left out`() = runTest {
        val full = List(19) { DirectHost("direct:%08d-x".format(it), "h$it", "wss://h$it.example.com") }
        withRig(saved = full) {
            controller.start()
            awaitHosts()

            val summary = controller.importHosts(
                hostsFile("""{"url":"wss://a.example.com"}""", """{"url":"wss://b.example.com","token":"b"}""", """{"url":"wss://h1.example.com"}""", """{"url":"nope nope"}""", """{"url":"wss://c.example.com"}"""),
            )

            val done = assertIs<ImportSummary.Done>(summary)
            assertEquals(listOf(1, 1, 1, 2, 0), listOf(done.added, done.alreadyPresent, done.invalid.size, done.overLimit, done.notSaved))
            assertEquals("a.example.com", directStore.load().last().name)
            assertNull(directBlob.blob, "no token is kept for a host left out")
        }
    }

    @Test
    fun `a file that is refused changes nothing`() = runTest {
        withRig(saved = listOf(laptop)) {
            controller.start()
            awaitHosts()
            assertIs<ImportSummary.Refused>(controller.importHosts("""{"format":"hostline-hosts","version":2,"hosts":[{"url":"wss://a.example.com"}]}"""))
            assertIs<ImportSummary.Refused>(controller.importHosts("""{"format":"other","version":1,"hosts":[{"url":"wss://a.example.com"}]}"""))
            assertEquals(listOf(laptop), directStore.load())
        }
    }

    @Test
    fun `an import is saved once, and one that cannot be saved adds nothing and leaves no token behind`() = runTest {
        withRig {
            var saves = 0
            var fail = false
            val store = object : dev.ahpclient.direct.DirectHostStore {
                override suspend fun load() = emptyList<DirectHost>()
                override suspend fun save(hosts: List<DirectHost>) {
                    saves++
                    if (fail) throw IOException("disk full")
                }
            }
            val c = AppController(
                GitHubDeviceAuth(baseUrl = server.url("/").toString()), github, DevTunnelsClient(serviceUrl = server.url("/").toString()), lastHost,
                { _, _ -> error("unused") }, backgroundScope, directStore = store, directVault = directVault,
                directSessions = DirectSessionFactory { _, _, _ -> error("unused") },
            )
            c.start()
            runCurrent()
            val file = hostsFile("""{"url":"wss://a.example.com","token":"a"}""", """{"url":"wss://b.example.com","token":"b"}""")

            fail = true
            assertEquals(ImportSummary.Done(0, 0, emptyList(), 0, 2), c.importHosts(file))
            assertNull(directBlob.blob)
            assertTrue(c.hosts.value.direct.isEmpty())

            fail = false
            saves = 0
            assertEquals(ImportSummary.Done(2, 0, emptyList(), 0, 0), c.importHosts(file))
            assertEquals(1, saves)
        }
    }

    @Test
    fun `a host whose token cannot be kept is not added, and the others are`() = runTest {
        withRig {
            controller.start()
            runCurrent()
            controller.useDirectHosts()
            directBlob.readFailure = IOException("disk")

            val summary = controller.importHosts(hostsFile("""{"url":"wss://a.example.com","token":"a"}""", """{"url":"wss://b.example.com"}"""))

            assertEquals(ImportSummary.Done(1, 0, emptyList(), 0, 1), summary)
            assertEquals(listOf("wss://b.example.com"), directStore.load().map { it.url })
        }
    }

    private fun Rig.sentDispatches() =
        connectors.flatMap { it.sockets }.flatMap { it.sent }.filter { it["method"]?.jsonPrimitive?.content == "dispatchAction" }.map { it["params"]!!.jsonObject }
}
