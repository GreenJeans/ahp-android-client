package dev.ahpclient.security

import dev.ahpclient.auth.GitHubToken
import dev.ahpclient.auth.Secret
import dev.ahpclient.platform.DateTimeException
import dev.ahpclient.platform.parseInstant
import dev.ahpclient.tunnel.TunnelInfo
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * One GitHub account after the first, as it is kept: its [login] (the key: GitHub logins are unique) and its token pair. A null [token]
 * is an account that was signed out (or that GitHub stopped accepting) but is still remembered, so its hosts stay listed as signed out
 * until it is signed in again or removed.
 */
data class StoredAccount(val login: String, val token: GitHubToken?)

/**
 * A tunnel host as last discovered, with the account it belongs to. [owner] is that account's login; null is the first account (slot
 * #1) whose login has not been looked up yet, which is every host saved before a second account was added (see [AccountRecords]).
 */
data class SavedTunnelHost(val owner: String?, val tunnel: TunnelInfo)

/**
 * What the account store keeps besides the first account's token, which stays in the [TokenVault] it has always lived in (so an install
 * from before more than one account existed needs no token migration: its one sign-in simply is slot #1).
 *
 * [primaryLogin] is slot #1's login once it is known. It is not asked for at every start: a single-account user never makes the extra
 * GitHub call. It is looked up the first time it matters (a second account is added), and then every [SavedTunnelHost] with a null owner
 * adopts it, since the first account is the only one such a host could have come from.
 */
data class AccountRecords(
    val primaryLogin: String? = null,
    val extra: List<StoredAccount> = emptyList(),
    val hosts: List<SavedTunnelHost> = emptyList(),
) {
    companion object {
        val EMPTY = AccountRecords()
    }
}

/** Where the accounts after the first, and the owner of each tunnel host, are kept between runs. */
interface GitHubAccountStore {
    /** What is saved; [AccountRecords.EMPTY] when nothing is, or when what was saved could not be read (it is then removed). */
    suspend fun load(): AccountRecords

    /** Replaces what is saved. Throws [dev.ahpclient.platform.IOException] or [VaultCryptoException] when it cannot be. */
    suspend fun save(records: AccountRecords)

    /** Forgets everything. */
    suspend fun clear()
}

/** Keeps nothing past the process: the default where no platform store is given (tests, and a shell that has not wired one yet). */
class InMemoryGitHubAccountStore(private var records: AccountRecords = AccountRecords.EMPTY) : GitHubAccountStore {
    var saves = 0
        private set

    override suspend fun load(): AccountRecords = records

    override suspend fun save(records: AccountRecords) {
        this.records = records
        saves++
    }

    override suspend fun clear() {
        records = AccountRecords.EMPTY
    }
}

/**
 * The account records sealed by a [SecureBox] in a [BlobStore] of their own, under a purpose ([AAD]) no other blob uses. The box must
 * have a key of its own too: signing slot #1 out destroys the token vault's key, and the other accounts must outlive that.
 */
class SealedGitHubAccountStore(private val box: SecureBox, private val store: BlobStore) : GitHubAccountStore {
    private val lock = Mutex()

    override suspend fun load(): AccountRecords = lock.withLock {
        val blob = store.read() ?: return@withLock AccountRecords.EMPTY
        try {
            val plain = box.open(blob, AAD)
            try {
                AccountRecordsCodec.decode(plain)
            } finally {
                plain.fill(0)
            }
        } catch (_: VaultCryptoException) {
            discard()
        } catch (_: TokenCodecException) {
            discard()
        }
    }

    override suspend fun save(records: AccountRecords) = lock.withLock {
        val plain = AccountRecordsCodec.encode(records)
        try {
            val blob = try {
                box.seal(plain, AAD)
            } catch (_: VaultCryptoException) {
                box.destroyKey()
                box.seal(plain, AAD)
            }
            store.write(blob)
        } finally {
            plain.fill(0)
        }
    }

    override suspend fun clear() = lock.withLock {
        store.delete()
        box.destroyKey()
    }

    private suspend fun discard(): AccountRecords {
        store.delete()
        box.destroyKey()
        return AccountRecords.EMPTY
    }

    companion object {
        val AAD: ByteArray = "dev.ahpclient/github-accounts/v1".encodeToByteArray()
    }
}

/** The bytes [SealedGitHubAccountStore] seals. Versioned like [TokenCodec]; a version it does not know reads as unreadable. */
object AccountRecordsCodec {
    private const val VERSION = 1

    fun encode(records: AccountRecords): ByteArray {
        val json = buildJsonObject {
            put("v", VERSION)
            records.primaryLogin?.let { put("primaryLogin", it) }
            put(
                "accounts",
                buildJsonArray {
                    records.extra.forEach { account ->
                        add(
                            buildJsonObject {
                                put("login", account.login)
                                account.token?.let { token ->
                                    put("access", token.access.reveal())
                                    token.refresh?.let { put("refresh", it.reveal()) }
                                    token.expiresAt?.let { put("expiresAt", it.toString()) }
                                }
                            },
                        )
                    }
                },
            )
            put(
                "hosts",
                buildJsonArray {
                    records.hosts.forEach { host ->
                        add(
                            buildJsonObject {
                                if (host.owner != null) put("owner", host.owner) else put("owner", JsonNull)
                                put("tunnelId", host.tunnel.tunnelId)
                                put("clusterId", host.tunnel.clusterId)
                                put("name", host.tunnel.name)
                                put("protocolVersion", host.tunnel.protocolVersion)
                                put("ports", buildJsonArray { host.tunnel.ports.forEach { add(JsonPrimitive(it)) } })
                            },
                        )
                    }
                },
            )
        }
        return json.toString().encodeToByteArray()
    }

    fun decode(bytes: ByteArray): AccountRecords {
        try {
            val root = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            val version = (root["v"] as? JsonPrimitive)?.intOrNull
            if (version != VERSION) throw TokenCodecException("unsupported account format version ${version ?: "(none)"}")
            val accounts = (root["accounts"] as? JsonArray).orEmpty().mapNotNull { element ->
                val account = element as? JsonObject ?: return@mapNotNull null
                val login = account.string("login") ?: return@mapNotNull null
                val token = account.string("access")?.let { access ->
                    GitHubToken(Secret(access), account.string("refresh")?.let(::Secret), account.string("expiresAt")?.let(::parseInstant))
                }
                StoredAccount(login, token)
            }.distinctBy { it.login.lowercase() }
            val hosts = (root["hosts"] as? JsonArray).orEmpty().mapNotNull { element ->
                val host = element as? JsonObject ?: return@mapNotNull null
                val tunnelId = host.string("tunnelId") ?: return@mapNotNull null
                val clusterId = host.string("clusterId") ?: return@mapNotNull null
                val ports = (host["ports"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.intOrNull }
                SavedTunnelHost(
                    owner = host.string("owner"),
                    // Never shown as online: whether a remembered host is up is not known until its account lists it again.
                    tunnel = TunnelInfo(tunnelId, clusterId, host.string("name") ?: tunnelId, (host["protocolVersion"] as? JsonPrimitive)?.intOrNull ?: 0, 0, ports),
                )
            }.distinctBy { it.tunnel.tunnelId }
            return AccountRecords(root.string("primaryLogin"), accounts, hosts)
        } catch (e: TokenCodecException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw TokenCodecException("stored accounts are not valid JSON", e)
        } catch (e: DateTimeException) {
            throw TokenCodecException("a stored account has an invalid expiry", e)
        }
    }

    private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this ?: emptyList()

    private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
