package dev.ahpclient.app

import com.microsoft.agenthostprotocol.generated.Implementation
import dev.ahpclient.auth.GitHubDeviceAuth
import dev.ahpclient.auth.GitHubToken
import dev.ahpclient.auth.Secret
import dev.ahpclient.security.AccountRecords
import dev.ahpclient.security.FakeBox
import dev.ahpclient.security.FakeStore
import dev.ahpclient.security.InMemoryGitHubAccountStore
import dev.ahpclient.security.SavedTunnelHost
import dev.ahpclient.security.StoredAccount
import dev.ahpclient.security.TokenVault
import dev.ahpclient.security.VaultLoad
import dev.ahpclient.state.Backoff
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.HostConnector
import dev.ahpclient.state.HostScript
import dev.ahpclient.state.HostSession
import dev.ahpclient.state.ScriptedConnector
import dev.ahpclient.tunnel.DevTunnelsClient
import dev.ahpclient.tunnel.DevTunnelsException
import dev.ahpclient.tunnel.TunnelInfo
import java.time.Instant
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

/**
 * More than one GitHub account: the account store (slot #1 in the old vault, the others beside it), the merged discovery, the account each
 * tunnel host belongs to, and how one account's failure stays its own. The fake service answers by the token a request carries, so which
 * account's token reached which call is what the assertions read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppControllerAccountsTest {
    private val clientInfo = Implementation(name = "ahp-android-client-test", version = "0.0.1")
    private val alice = GitHubToken(Secret("ghu_alice"), Secret("ghr_alice"), null)
    private val bob = GitHubToken(Secret("ghu_bob"), Secret("ghr_bob"), null)
    private val logins = mapOf("ghu_alice" to "alice", "ghu_bob" to "bob", "ghu_bob2" to "bob", "ghu_carol" to "carol")

    /** The Dev Tunnels and GitHub endpoints, answering by the token sent. */
    private class FakeService : Dispatcher() {
        /** What each token's tunnel listing gets: a body, or an HTTP code. */
        val listings = ConcurrentHashMap<String, Pair<Int, String>>()

        /** The tokens the device flow hands out, one per approval. */
        val approvals = ConcurrentLinkedQueue<String>()

        /** Every token a tunnel listing was asked with, in order. */
        val listedWith: MutableList<String> = Collections.synchronizedList(mutableListOf())

        /** Every refresh token a renewal was asked with. */
        val refreshedWith: MutableList<String> = Collections.synchronizedList(mutableListOf())

        /** What a renewal of each refresh token gets. */
        val renewals = ConcurrentHashMap<String, String>()

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            return when {
                path.startsWith("/tunnels") -> {
                    val token = request.getHeader("Authorization").orEmpty().removePrefix("github ")
                    listedWith += token
                    val (code, body) = listings[token] ?: (401 to "{}")
                    json(body, code)
                }
                path.startsWith("/login/device/code") ->
                    json("""{"device_code":"dc","user_code":"ABCD-1234","verification_uri":"https://github.com/login/device","expires_in":900,"interval":5}""")
                path.startsWith("/login/oauth/access_token") -> {
                    val body = request.body.readUtf8()
                    if ("grant_type=refresh_token" in body) {
                        val refresh = body.substringAfter("refresh_token=").substringBefore("&")
                        refreshedWith += refresh
                        json(renewals[refresh] ?: """{"error":"bad_refresh_token"}""")
                    } else {
                        val access = approvals.poll() ?: return json("""{"error":"authorization_pending"}""")
                        json("""{"access_token":"$access","token_type":"bearer","expires_in":28800,"refresh_token":"ghr_${access.removePrefix("ghu_")}"}""")
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setBody(body).addHeader("Content-Type", "application/json")
    }

    private class Rig(
        val server: MockWebServer,
        val service: FakeService,
        val controller: AppController,
        val vault: TokenVault,
        val store: InMemoryGitHubAccountStore,
        /** For each connection made, the tunnel and the token provider it was given. */
        val providers: MutableList<Pair<TunnelInfo, suspend () -> Secret>>,
        val tokensSeenByHost: MutableList<Pair<String, String>>,
        /** Every token whose login was asked for. */
        val loginAsks: MutableList<String>,
    ) {
        val catalog get() = controller.hosts.value
    }

    private fun tunnelsJson(vararg tunnels: Pair<String, String>): String = buildString {
        append("""{"value":[{"clusterId":"usw2","value":[""")
        append(
            tunnels.joinToString(",") { (id, name) ->
                """{"tunnelId":"$id","clusterId":"usw2","labels":["$name","protocolv6","vscode-server-launcher"],"status":{"hostConnectionCount":1},"ports":[{"portNumber":31546}]}"""
            },
        )
        append("]}]}")
    }

    private suspend fun TestScope.withRig(
        vaultToken: GitHubToken? = null,
        records: AccountRecords = AccountRecords.EMPTY,
        store: InMemoryGitHubAccountStore = InMemoryGitHubAccountStore(records),
        vault: TokenVault = TokenVault(FakeBox(), FakeStore()),
        now: () -> Instant = { Instant.parse("2026-10-22T12:00:00Z") },
        maxAccounts: Int = 2,
        setUp: FakeService.() -> Unit = {},
        block: suspend Rig.() -> Unit,
    ) = MockWebServer().use { server ->
        val service = FakeService().apply(setUp)
        server.dispatcher = service
        server.start()
        if (vaultToken != null) vault.save(vaultToken)
        val providers = Collections.synchronizedList(mutableListOf<Pair<TunnelInfo, suspend () -> Secret>>())
        val seen = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val asks = Collections.synchronizedList(mutableListOf<String>())
        val factory = HostSessionFactory { tunnel, accessToken ->
            providers += tunnel to accessToken
            val scripted = ScriptedConnector(HostScript(), HostScript(), HostScript())
            val connector = HostConnector { clientId, seq, scope: CoroutineScope ->
                seen += tunnel.tunnelId to accessToken().reveal()
                scripted.connect(clientId, seq, scope)
            }
            HostSession(connector, backgroundScope, clientInfo, Backoff(), clientId = "client-${tunnel.tunnelId}")
        }
        val lastHost = object : LastHostStore {
            var id: String? = null
            override suspend fun get(): String? = id
            override suspend fun set(tunnelId: String) {
                id = tunnelId
            }
        }
        val controller = AppController(
            auth = GitHubDeviceAuth(baseUrl = server.url("/").toString(), now = now),
            vault = vault,
            devTunnels = DevTunnelsClient(serviceUrl = server.url("/").toString()),
            lastHost = lastHost,
            sessions = factory,
            scope = backgroundScope,
            now = now,
            accountLogin = { asks += it.reveal(); logins[it.reveal()] },
            accountStore = store,
            maxAccounts = maxAccounts,
        )
        Rig(server, service, controller, vault, store, providers, seen, asks).block()
    }

    private suspend fun Rig.awaitListed(): HostList {
        controller.state.first { it is AppState.Hosts }
        return controller.hosts.first { it.list !is HostList.Loading }.list
    }

    private fun Rig.listed(): List<HostEntry> = (catalog.list as HostList.Loaded).hosts

    private val twoAccounts = AccountRecords(primaryLogin = "alice", extra = listOf(StoredAccount("bob", bob)))

    // --- store migration ---

    @Test
    fun `an install from before accounts is slot one, with no login lookup and its hosts saved as slot one's`() = runTest {
        withRig(vaultToken = alice, setUp = { listings["ghu_alice"] = 200 to tunnelsJson("t1" to "desk", "t2" to "laptop") }) {
            controller.start()
            awaitListed()
            // Nothing differs for one account: no accounts section, the hosts listed as before.
            assertEquals(emptyList(), catalog.accounts)
            assertEquals(listOf("desk", "laptop"), listed().map { it.tunnel.name })
            assertEquals(listOf("ghu_alice"), service.listedWith)
            // The hosts are saved as slot #1's (owner not looked up yet: null is slot #1).
            val saved = store.load().hosts
            assertEquals(setOf("t1", "t2"), saved.map { it.tunnel.tunnelId }.toSet())
            assertTrue(saved.all { it.owner == null })
            assertEquals(emptyList(), loginAsks.toList())
        }
    }

    @Test
    fun `adding a second account names slot one by its login, and the hosts saved so far adopt it`() = runTest {
        withRig(vaultToken = alice, setUp = {
            listings["ghu_alice"] = 200 to tunnelsJson("t1" to "desk")
            listings["ghu_bob"] = 200 to tunnelsJson("t3" to "work-box")
        }) {
            controller.start()
            awaitListed()

            service.approvals += "ghu_bob"
            controller.addAccount()
            controller.hosts.first { it.accounts.size == 2 && it.list is HostList.Loaded && (it.list as HostList.Loaded).hosts.size == 2 }

            val records = store.load()
            assertEquals("alice", records.primaryLogin)
            assertEquals(listOf("bob"), records.extra.map { it.login })
            assertEquals("ghu_bob", records.extra.single().token?.access?.reveal())
            assertEquals(mapOf("t1" to "alice", "t3" to "bob"), records.hosts.associate { it.tunnel.tunnelId to it.owner })
            // Slot #1 stays in the vault it always lived in.
            assertEquals("ghu_alice", (vault.load() as VaultLoad.Present).token.access.reveal())
            assertEquals(listOf("alice", "bob"), catalog.accounts.map { it.login })
            assertEquals(SignInStep.Idle, catalog.addAccountStep)
        }
    }

    @Test
    fun `an account is not added past the cap, and the same account again adds nothing`() = runTest {
        withRig(vaultToken = alice, records = twoAccounts, setUp = {
            listings["ghu_alice"] = 200 to tunnelsJson("t1" to "desk")
            listings["ghu_bob"] = 200 to tunnelsJson("t3" to "work-box")
            listings["ghu_bob2"] = 200 to tunnelsJson("t3" to "work-box")
        }) {
            controller.start()
            awaitListed()

            service.approvals += "ghu_carol"
            controller.addAccount()
            val refused = controller.hosts.first { it.addAccountStep is SignInStep.Failed }.addAccountStep
            assertTrue((refused as SignInStep.Failed).message.contains("2 GitHub accounts"))
            assertEquals(listOf("alice", "bob"), catalog.accounts.map { it.login })

            // GitHub signing bob in again renews bob's slot in place and says nothing was added.
            controller.cancelAddAccount()
            service.approvals += "ghu_bob2"
            controller.addAccount()
            val again = controller.hosts.first { it.addAccountStep is SignInStep.Failed }.addAccountStep as SignInStep.Failed
            assertTrue(again.message.contains("bob again"))
            assertEquals(listOf("bob"), store.load().extra.map { it.login })
            assertEquals("ghu_bob2", store.load().extra.single().token?.access?.reveal())
        }
    }

    @Test
    fun `a controller left at its default of one account never files a second`() = runTest {
        withRig(vaultToken = alice, maxAccounts = 1, setUp = {
            listings["ghu_alice"] = 200 to tunnelsJson("t1" to "desk")
        }) {
            controller.start()
            awaitListed()
            service.approvals += "ghu_bob"
            controller.addAccount()
            val refused = controller.hosts.first { it.addAccountStep is SignInStep.Failed }.addAccountStep as SignInStep.Failed
            assertEquals("Only one GitHub account can be signed in here.", refused.message)
            assertEquals(emptyList(), catalog.accounts)
            assertEquals(emptyList(), store.load().extra)
        }
    }

    // --- merged discovery ---

    @Test
    fun `discovery lists every account with its own token, merged, deduped by tunnel id and tagged with its account`() = runTest {
        withRig(vaultToken = alice, records = twoAccounts, setUp = {
            listings["ghu_alice"] = 200 to tunnelsJson("t1" to "desk", "shared" to "shared-box")
            listings["ghu_bob"] = 200 to tunnelsJson("shared" to "shared-box", "t3" to "work-box")
        }) {
            controller.start()
            awaitListed()

            assertEquals(setOf("ghu_alice", "ghu_bob"), service.listedWith.toSet())
            assertEquals(2, service.listedWith.size)
            val byId = listed().associate { it.tunnel.tunnelId to it.account }
            assertEquals(mapOf("t1" to "alice", "shared" to "alice", "t3" to "bob"), byId)
            assertEquals(listOf(true, true), catalog.accounts.map { it.signedIn })
        }
    }

    @Test
    fun `merge keeps the first account's copy, unless another is already recorded as the owner`() {
        val shared = TunnelInfo("shared", "usw2", "shared-box", 6, 1, listOf(31546))
        val a = TunnelInfo("a", "usw2", "a", 6, 1, emptyList())
        val b = TunnelInfo("b", "usw2", "b", 6, 0, emptyList())
        val merged = TunnelMerge.merge(listOf("alice" to listOf(a, shared), "bob" to listOf(shared, b)))
        assertEquals(listOf("a" to "alice", "shared" to "alice", "b" to "bob"), merged.map { it.tunnel.tunnelId to it.owner })

        val sticky = TunnelMerge.merge(listOf("alice" to listOf(shared), "bob" to listOf(shared)), knownOwners = mapOf("shared" to "Bob"))
        assertEquals(listOf("shared" to "bob"), sticky.map { it.tunnel.tunnelId to it.owner })

        assertEquals(emptyList(), TunnelMerge.merge(emptyList()))
    }

    // --- per-host token source ---

    @Test
    fun `a tunnel host is connected with its own account's token, never another's, even after that account is signed out`() = runTest {
        withRig(vaultToken = alice, records = twoAccounts, setUp = {
            listings["ghu_alice"] = 200 to tunnelsJson("t1" to "desk")
            listings["ghu_bob"] = 200 to tunnelsJson("t3" to "work-box")
        }) {
            controller.start()
            awaitListed()
            val work = listed().first { it.tunnel.tunnelId == "t3" }.tunnel
            val desk = listed().first { it.tunnel.tunnelId == "t1" }.tunnel

            controller.connect(work)
            val connected = controller.state.first { it is AppState.Connected } as AppState.Connected
            connected.session.connection.first { it == ConnState.Online }
            assertEquals(listOf("t3" to "ghu_bob"), tokensSeenByHost.toList())

            controller.disconnect()
            controller.state.first { it is AppState.Hosts }
            controller.connect(desk)
            (controller.state.first { it is AppState.Connected } as AppState.Connected).session.connection.first { it == ConnState.Online }
            assertEquals("t1" to "ghu_alice", tokensSeenByHost.last())

            // Bob signs out: the provider bob's host was given fails as signed out, and never falls back to alice's token.
            val bobsProvider = providers.first { it.first.tunnelId == "t3" }.second
            controller.signOutAccount("bob")
            controller.hosts.first { view -> view.accounts.any { it.login == "bob" && !it.signedIn } }
            assertFailsWith<DevTunnelsException.AuthExpired> { bobsProvider() }
            assertEquals("ghu_alice", providers.first { it.first.tunnelId == "t1" }.second().reveal())
        }
    }

    @Test
    fun `a host of a signed-out account is listed apart and cannot be connected to`() = runTest {
        withRig(vaultToken = alice, records = twoAccounts, setUp = {
            listings["ghu_alice"] = 200 to tunnelsJson("t1" to "desk")
            listings["ghu_bob"] = 200 to tunnelsJson("t3" to "work-box")
        }) {
            controller.start()
            awaitListed()
            val work = listed().first { it.tunnel.tunnelId == "t3" }.tunnel

            controller.signOutAccount("bob")
            val after = controller.hosts.first { view -> view.accounts.any { it.login == "bob" && !it.signedIn } }
            assertEquals(listOf("t1"), (after.list as HostList.Loaded).hosts.map { it.tunnel.tunnelId })
            assertEquals(listOf("t3" to "bob"), after.signedOutHosts.map { it.tunnel.tunnelId to it.account })
            assertFalse(after.signedOutHosts.single().tunnel.isOnline)

            controller.connect(work)
            runCurrent()
            assertIs<AppState.Hosts>(controller.state.value)
            assertTrue(providers.none { it.first.tunnelId == "t3" })
            // Bob's token is gone at rest; his slot is remembered.
            assertEquals(listOf(StoredAccount("bob", null)), store.load().extra)
        }
    }

    @Test
    fun `a saved host keeps its account across a restart`() = runTest {
        val store = InMemoryGitHubAccountStore(twoAccounts)
        val vault = TokenVault(FakeBox(), FakeStore())
        withRig(vaultToken = alice, store = store, vault = vault, setUp = {
            listings["ghu_alice"] = 200 to tunnelsJson("t1" to "desk")
            listings["ghu_bob"] = 200 to tunnelsJson("t3" to "work-box")
        }) {
            controller.start()
            awaitListed()
        }
        // The next run: neither account's listing answers, yet bob's saved host is still bob's, and connects with bob's token alone.
        withRig(store = store, vault = vault, setUp = {
            listings["ghu_alice"] = 503 to "{}"
            listings["ghu_bob"] = 503 to "{}"
        }) {
            controller.start()
            assertIs<HostList.Failed>(awaitListed())
            val saved = store.load().hosts.first { it.tunnel.tunnelId == "t3" }
            assertEquals("bob", saved.owner)

            controller.connect(saved.tunnel)
            (controller.state.first { it is AppState.Connected } as AppState.Connected).session.connection.first { it == ConnState.Online }
            assertEquals(listOf("t3" to "ghu_bob"), tokensSeenByHost.toList())
        }
    }

    // --- failure isolation ---

    @Test
    fun `an account GitHub stops accepting is signed out alone, and the other account's hosts stay listed`() = runTest {
        withRig(vaultToken = alice, records = twoAccounts.copy(hosts = listOf(SavedTunnelHost("bob", TunnelInfo("t3", "usw2", "work-box", 6, 0, listOf(31546))))), setUp = {
            listings["ghu_alice"] = 200 to tunnelsJson("t1" to "desk")
            listings["ghu_bob"] = 401 to "{}"
        }) {
            controller.start()
            awaitListed()
            val view = controller.hosts.first { v -> v.accounts.any { it.login == "bob" && !it.signedIn } }

            assertIs<AppState.Hosts>(controller.state.value)
            assertEquals(listOf("t1"), (view.list as HostList.Loaded).hosts.map { it.tunnel.tunnelId })
            val bobView = view.accounts.first { it.login == "bob" }
            assertEquals("GitHub no longer accepts this sign-in. Sign in again.", bobView.problem)
            assertEquals(listOf("t3"), view.signedOutHosts.map { it.tunnel.tunnelId })
            assertTrue(view.accounts.first { it.login == "alice" }.signedIn)
            assertNull(store.load().extra.single().token)
            assertEquals("ghu_alice", (vault.load() as VaultLoad.Present).token.access.reveal())
        }
    }

    @Test
    fun `slot one refused while another account is signed in signs out slot one alone`() = runTest {
        withRig(vaultToken = alice, records = twoAccounts, setUp = {
            listings["ghu_alice"] = 401 to "{}"
            listings["ghu_bob"] = 200 to tunnelsJson("t3" to "work-box")
        }) {
            controller.start()
            awaitListed()
            val view = controller.hosts.first { v -> v.accounts.any { it.login == "alice" && !it.signedIn } }
            assertIs<AppState.Hosts>(controller.state.value)
            assertEquals(listOf("t3" to "bob"), (view.list as HostList.Loaded).hosts.map { it.tunnel.tunnelId to it.account })
            assertEquals(VaultLoad.Absent, vault.load())
            assertTrue(controller.isSignedIn)
        }
    }

    @Test
    fun `an account whose listing fails says so on its own, and the other account's hosts are listed`() = runTest {
        withRig(vaultToken = alice, records = twoAccounts, setUp = {
            listings["ghu_alice"] = 200 to tunnelsJson("t1" to "desk")
            listings["ghu_bob"] = 403 to "{}"
        }) {
            controller.start()
            awaitListed()
            assertEquals(listOf("t1"), listed().map { it.tunnel.tunnelId })
            val bobView = catalog.accounts.first { it.login == "bob" }
            assertTrue(bobView.signedIn)
            assertTrue(bobView.problem!!.contains("403"))
            assertNull(catalog.accounts.first { it.login == "alice" }.problem)
        }
    }

    @Test
    fun `two accounts renew on their own, and one refused renewal changes nothing for the other`() = runTest {
        val soon = Instant.parse("2026-10-22T12:01:00Z")
        withRig(
            vaultToken = GitHubToken(Secret("ghu_alice"), Secret("ghr_alice"), soon),
            records = AccountRecords("alice", listOf(StoredAccount("bob", GitHubToken(Secret("ghu_bob"), Secret("ghr_bob"), soon)))),
            setUp = {
                renewals["ghr_alice"] = """{"access_token":"ghu_alice2","expires_in":28800,"refresh_token":"ghr_alice2"}"""
                // bob's renewal is refused, but his token is still valid for a minute, so it is used meanwhile.
                listings["ghu_alice2"] = 200 to tunnelsJson("t1" to "desk")
                listings["ghu_bob"] = 200 to tunnelsJson("t3" to "work-box")
            },
        ) {
            controller.start()
            awaitListed()
            assertEquals(setOf("ghr_alice", "ghr_bob"), service.refreshedWith.toSet())
            assertEquals(setOf("ghu_alice2", "ghu_bob"), service.listedWith.toSet())
            assertEquals("ghu_alice2", (vault.load() as VaultLoad.Present).token.access.reveal())
            assertEquals("ghu_bob", store.load().extra.single().token?.access?.reveal())
            assertEquals(listOf("t1" to "alice", "t3" to "bob"), listed().map { it.tunnel.tunnelId to it.account }.sortedBy { it.first })
        }
    }

    // --- sign-out, removal ---

    @Test
    fun `signing out the last signed-in account is the plain sign-out, and forgets every account`() = runTest {
        withRig(vaultToken = alice, records = twoAccounts, setUp = {
            listings["ghu_alice"] = 200 to tunnelsJson("t1" to "desk")
            listings["ghu_bob"] = 200 to tunnelsJson("t3" to "work-box")
        }) {
            controller.start()
            awaitListed()
            controller.signOutAccount("bob")
            controller.hosts.first { view -> view.accounts.any { it.login == "bob" && !it.signedIn } }

            controller.signOutAccount("alice")
            assertIs<AppState.SignedOut>(controller.state.first { it is AppState.SignedOut })
            assertEquals(HostCatalog(HostList.NotSignedIn), catalog)
            assertEquals(AccountRecords.EMPTY, store.load())
            assertEquals(VaultLoad.Absent, vault.load())
        }
    }

    @Test
    fun `removing slot one moves the next account into slot one and the vault, back to the one-account screens`() = runTest {
        withRig(vaultToken = alice, records = twoAccounts, setUp = {
            listings["ghu_alice"] = 200 to tunnelsJson("t1" to "desk")
            listings["ghu_bob"] = 200 to tunnelsJson("t3" to "work-box")
        }) {
            controller.start()
            awaitListed()

            controller.removeAccount("alice")
            val view = controller.hosts.first { it.accounts.isEmpty() }
            assertEquals(listOf("t3"), (view.list as HostList.Loaded).hosts.map { it.tunnel.tunnelId })
            assertEquals(emptyList(), view.signedOutHosts)
            assertEquals("ghu_bob", (vault.load() as VaultLoad.Present).token.access.reveal())
            val records = store.load()
            assertEquals("bob", records.primaryLogin)
            assertEquals(emptyList(), records.extra)
            assertEquals(listOf("t3"), records.hosts.map { it.tunnel.tunnelId })
            assertTrue(controller.isSignedIn)
        }
    }

    @Test
    fun `a remembered slot one with no token and no login gives way to the next account at start`() = runTest {
        withRig(records = AccountRecords(primaryLogin = null, extra = listOf(StoredAccount("bob", bob))), setUp = {
            listings["ghu_bob"] = 200 to tunnelsJson("t3" to "work-box")
        }) {
            controller.start()
            awaitListed()
            assertEquals(emptyList(), catalog.accounts)
            assertEquals(listOf("t3"), listed().map { it.tunnel.tunnelId })
            assertEquals("ghu_bob", (vault.load() as VaultLoad.Present).token.access.reveal())
        }
    }

    @Test
    fun `slot one signed out at rest with another account signed in opens on that account's hosts`() = runTest {
        withRig(records = twoAccounts, setUp = { listings["ghu_bob"] = 200 to tunnelsJson("t3" to "work-box") }) {
            controller.start()
            awaitListed()
            assertEquals(listOf(false, true), catalog.accounts.map { it.signedIn })
            assertEquals(listOf("ghu_bob"), service.listedWith.toList())
        }
    }
}
