package dev.ahpclient.app

import dev.ahpclient.auth.GitHubAuthException
import dev.ahpclient.auth.GitHubDeviceAuth
import dev.ahpclient.auth.GitHubToken
import dev.ahpclient.auth.RefreshResult
import dev.ahpclient.auth.Secret
import dev.ahpclient.platform.Duration
import dev.ahpclient.platform.IOException
import dev.ahpclient.platform.Instant
import dev.ahpclient.platform.seconds
import dev.ahpclient.security.VaultCryptoException
import dev.ahpclient.tunnel.DevTunnelsException
import dev.ahpclient.tunnel.TunnelInfo
import kotlin.concurrent.Volatile
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One GitHub account the app holds: its token pair and its own renewal cycle. Every account renews on its own, with its own lock and its own
 * refused refresh token, so one account that GitHub stops renewing changes nothing for another. A token is only ever handed out by the
 * slot it belongs to ([fresh]); nothing reads one account's token on behalf of another.
 *
 * [login] is the account's GitHub login, the key the slots are told apart by. Slot #1's may be null until it is first needed (see
 * [dev.ahpclient.security.AccountRecords.primaryLogin]); every other slot's is known from the moment it is added.
 */
internal class AccountSlot(
    login: String?,
    token: GitHubToken?,
    private val auth: GitHubDeviceAuth,
    private val now: () -> Instant,
    private val renewBefore: Duration,
    private val note: (String) -> Unit,
    /** Keeps a renewed pair at rest. A storage error is the caller's to swallow: it loses only the saved copy, not the session. */
    private val persist: suspend (AccountSlot, GitHubToken) -> Unit,
    /** Told after a renewed pair is in use, for the catalog's expiry. */
    private val adopted: (AccountSlot, GitHubToken) -> Unit = { _, _ -> },
) {
    @Volatile
    var login: String? = login

    @Volatile
    var token: GitHubToken? = token
        private set

    /** The refresh token GitHub refused, so it is not offered again on every request until the account is signed in afresh. */
    @Volatile
    private var refusedRefresh: Secret? = null

    /** One renewal at a time: a refresh token can be used once, so a second caller must see the first one's result, not spend it again. */
    private val renewLock = Mutex()

    /** What this account's last tunnel listing found; null before the first one and after it failed. */
    @Volatile
    var tunnels: List<TunnelInfo>? = null

    /** Why this account's hosts are not listed now: the last listing failed, or the account was signed out. Null when they are. */
    @Volatile
    var problem: String? = null

    val signedIn: Boolean get() = token != null

    /** Holds [fresh] from now on, as a new sign-in does: any refusal of an older refresh token is forgotten. */
    fun signedIn(fresh: GitHubToken) {
        token = fresh
        refusedRefresh = null
        problem = null
    }

    /** Lets go of the token, for a sign-out or a sign-in GitHub no longer accepts; the slot itself (its login) may still be remembered. */
    fun drop(why: String?) {
        token = null
        refusedRefresh = null
        tunnels = null
        problem = why
    }

    /**
     * The token to use now. A GitHub user token lasts eight hours, so one that is about to run out (or has) is traded for a new one
     * first, when a refresh token is held; the new pair is saved before anything else uses it. When GitHub will not renew it the old
     * token is used for as long as it is valid, and when it is not valid any more the account has to be signed in again
     * ([DevTunnelsException.AuthExpired]).
     */
    suspend fun fresh(): GitHubToken {
        val held = token ?: throw DevTunnelsException.AuthExpired()
        val expiresAt = held.expiresAt
        val expired = expiresAt != null && !now().isBefore(expiresAt)
        val due = expired || (expiresAt != null && !now().plusSeconds(renewBefore.seconds).isBefore(expiresAt))
        if (!due) return held
        val usable = !expired
        val refresh = held.refresh
        if (refresh == null || refresh == refusedRefresh) return if (usable) held else throw DevTunnelsException.AuthExpired()
        return renewLock.withLock {
            val current = token ?: throw DevTunnelsException.AuthExpired()
            if (current !== held) return@withLock current
            // Not cancellable: once GitHub has been asked, the old refresh token is spent and the new pair must be saved.
            withContext(NonCancellable) {
                val result = try {
                    auth.refresh(refresh)
                } catch (e: IOException) {
                    note("renewal not attempted: ${(e::class.simpleName ?: "Exception")}")
                    return@withContext if (usable) held else throw e
                } catch (e: GitHubAuthException) {
                    return@withContext if (usable) held else throw IOException("Could not renew the GitHub sign-in", e)
                }
                when (result) {
                    is RefreshResult.Renewed -> {
                        note("sign-in renewed")
                        adopt(result.token)
                    }
                    is RefreshResult.Rejected -> {
                        note("renewal refused: ${result.error}")
                        refusedRefresh = refresh
                        if (usable) held else throw DevTunnelsException.AuthExpired()
                    }
                }
            }
        }
    }

    /** Makes a renewed pair the one in use, and keeps it at rest: a storage error loses only the saved copy, not this session. */
    private suspend fun adopt(renewed: GitHubToken): GitHubToken {
        token = renewed
        try {
            persist(this, renewed)
        } catch (_: IOException) {
            // The in-memory token still works; the next launch will find the old pair and sign in again if that was already spent.
        } catch (_: VaultCryptoException) {
            // As above.
        }
        adopted(this, renewed)
        return renewed
    }

    /** Whether [other] names this account. GitHub logins are case-insensitive. */
    fun isLogin(other: String?): Boolean = other != null && login?.equals(other, ignoreCase = true) == true
}
