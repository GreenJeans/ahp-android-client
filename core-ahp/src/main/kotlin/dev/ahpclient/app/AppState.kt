package dev.ahpclient.app

import dev.ahpclient.platform.*
import dev.ahpclient.auth.Secret
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.state.ChannelStore
import dev.ahpclient.state.CanvasStore
import dev.ahpclient.state.AnnotationsStore
import dev.ahpclient.state.ChatInteractor
import dev.ahpclient.state.ChatStore
import dev.ahpclient.state.DiffResult
import dev.ahpclient.state.ExpansionState
import dev.ahpclient.state.HostSession
import dev.ahpclient.state.HostTransport
import dev.ahpclient.state.SessionStore
import dev.ahpclient.tunnel.TunnelInfo
import com.microsoft.agenthostprotocol.generated.ChangesetState
import com.microsoft.agenthostprotocol.generated.TerminalState
import dev.ahpclient.platform.INSTANT_EPOCH
import dev.ahpclient.platform.Instant
import dev.ahpclient.platform.instantNow
import dev.ahpclient.platform.parseInstant
import kotlinx.coroutines.flow.StateFlow

/** The small, non-secret preference the app remembers between launches. */
interface LastHostStore {
    suspend fun get(): String?

    suspend fun set(tunnelId: String)
}

/** Builds the live connection for a chosen host. [accessToken] is asked for on every (re)connect, so a new sign-in is picked up. */
fun interface HostSessionFactory {
    fun create(tunnel: TunnelInfo, accessToken: suspend () -> Secret): HostSession
}

/**
 * Builds the live connection for a host the person added by address. [token] is asked for on every (re)connect and is null for a host that
 * takes none; [consent] is this host's own permission, whose tier the connection is made under. Nothing about the GitHub sign-in is involved.
 */
fun interface DirectSessionFactory {
    fun create(host: DirectHost, token: suspend () -> Secret?, consent: InteractionConsent): HostSession
}

/** A host the app can be connected to: one of the user's Remote Tunnel Access hosts, or one added by its address. [id] is unique across both kinds. */
sealed interface HostRef {
    val id: String
    val name: String

    data class Tunnel(val info: TunnelInfo) : HostRef {
        override val id: String get() = info.tunnelId
        override val name: String get() = info.name
    }

    data class Direct(val host: DirectHost) : HostRef {
        override val id: String get() = host.id
        override val name: String get() = host.name
    }
}

/**
 * How this host is reached, by connector and never by address: a [HostRef.Tunnel] is connected through `TunnelHostConnector` (a relay);
 * a [HostRef.Direct] through `DirectHostConnector` (local, including a LAN or Tailscale address).
 */
val HostRef.transport: HostTransport
    get() = when (this) {
        is HostRef.Tunnel -> HostTransport.RELAY
        is HostRef.Direct -> HostTransport.DIRECT
    }

/** One live host connection held by [AppController.connectedHosts] when one or more hosts are connected concurrently. */
data class ConnectedHost(
    val host: HostRef,
    val session: HostSession,
)

sealed interface SignInStep {
    data object Idle : SignInStep

    data object RequestingCode : SignInStep

    /** The user types [userCode] at [verificationUri] on any device; this phone just waits for GitHub to say yes. */
    data class AwaitingApproval(val userCode: String, val verificationUri: String, val expiresAt: Instant) : SignInStep

    data class Failed(val message: String) : SignInStep
}

/**
 * One tunnel host in the list. [account] is the login of the GitHub account it belongs to, whose token alone connects to it; null for the
 * first account before its login has been looked up (a single-account install never looks it up).
 */
data class HostEntry(val tunnel: TunnelInfo, val isLastUsed: Boolean, val account: String? = null)

/**
 * One GitHub account as Settings and the host list show it, listed in [HostCatalog.accounts] only once more than one is held. [login] is
 * null only for the first account before its login is known. [signedIn] false is an account remembered after it was signed out or after
 * GitHub stopped accepting it: its hosts are in [HostCatalog.signedOutHosts], listed but not connectable, until it is signed in again or
 * removed. [problem] says why it is signed out, or why its hosts could not be listed just now; it never stops another account's hosts.
 */
data class GitHubAccountView(
    val login: String?,
    val signedIn: Boolean,
    val problem: String? = null,
    val tokenExpiresAt: Instant? = null,
    val renews: Boolean = false,
)

/** A host added by address, as the host list shows it. Whether it answers is not known until it is tried. */
data class DirectEntry(val host: DirectHost, val isLastUsed: Boolean)

sealed interface HostList {
    data object Loading : HostList

    /** Never empty: an empty result is [Empty]. */
    data class Loaded(val hosts: List<HostEntry>) : HostList

    data object Empty : HostList

    data class Failed(val message: String) : HostList

    /** Not signed in to GitHub, so Remote Tunnel Access hosts are not listed. Hosts added by address still are (see [HostCatalog.direct]). */
    data object NotSignedIn : HostList
}

/**
 * The hosts that can be connected to, kept apart from [AppState] so that they can be listed while a host is connected too.
 * [list] is the tunnel hosts of the signed-in account; [direct] the hosts added by address, which are listed whether or not anyone is
 * signed in and whether or not [list] loaded. [tokenExpiresAt] is when the current access token runs out; with [renews] the app trades
 * it for a new one on its own before then. [autoConnectPending] is true while the cold start is still trying to connect to the last host
 * by itself (while [list] loads or is retried after a failure).
 */
data class HostCatalog(
    val list: HostList,
    val direct: List<DirectEntry> = emptyList(),
    val tokenExpiresAt: Instant? = null,
    val renews: Boolean = false,
    val autoConnectPending: Boolean = false,
    val signInStep: SignInStep = SignInStep.Idle,
    /** The GitHub login of the sign-in, once known; asked for only when [list] is [HostList.Empty], so that state can say which account it searched. */
    val signedInAs: String? = null,
    /** Every GitHub account held, in slot order, once there is more than one; empty with one (or none), where the single-account screens apply. */
    val accounts: List<GitHubAccountView> = emptyList(),
    /** The remembered hosts of accounts that are signed out (see [GitHubAccountView.signedIn]): shown, honestly unavailable, never connected to. */
    val signedOutHosts: List<HostEntry> = emptyList(),
    /** Where adding (or signing in again) another GitHub account is, while a sign-in is already held. */
    val addAccountStep: SignInStep = SignInStep.Idle,
)

/** What the app is showing, as one value. Screens are a pure function of this. */
sealed interface AppState {
    /** Reading the saved sign-in. */
    data object Restoring : AppState

    /** [notice] explains why the user is back here, for example an expired sign-in. [offerRevoke] is set only after the user signed out on purpose. */
    data class SignedOut(val step: SignInStep, val notice: String?, val offerRevoke: Boolean = false) : AppState

    /** Signed in, or holding hosts added by address, with no host connected. The hosts to choose from are [AppController.hosts]. */
    data object Hosts : AppState

    /**
     * [open] is the session whose detail is on screen; its [OpenSession.store] stays subscribed until the user goes back. [terminal] is
     * one of the host's own terminals (from its root state), on screen over whatever else is: it belongs to the host, not to a session,
     * so it can be open with no session at all.
     */
    data class Connected(val host: HostRef, val session: HostSession, val open: OpenSession? = null, val terminal: OpenTerminal? = null) : AppState {
        constructor(tunnel: TunnelInfo, session: HostSession, open: OpenSession? = null) : this(HostRef.Tunnel(tunnel), session, open)
    }
}

/**
 * [chat] is the chat on screen. [warm] holds the session's other chats that were looked at, which stay subscribed so that going back
 * to one is instant instead of a reload; they are released with the session.
 */
data class OpenSession(
    val uri: String,
    val store: SessionStore,
    val chat: OpenChat? = null,
    val changeset: OpenChangeset? = null,
    val terminal: OpenTerminal? = null,
    val canvas: OpenCanvas? = null,
    val annotations: OpenAnnotations? = null,
    val warm: List<OpenChat> = emptyList(),
)

/** The live output of one terminal on screen, over the chat or the host it was opened from. Its [store] stays subscribed until the user goes back. */
data class OpenTerminal(val uri: String, val store: ChannelStore<TerminalState>)

/** Live canvas channel opened from a canvas reference in the active chat. */
data class OpenCanvas(val uri: String, val store: CanvasStore)

/** Live session annotations channel opened from its summary. */
data class OpenAnnotations(val uri: String, val store: AnnotationsStore)

/**
 * A changeset on screen: the files that changed. Its [store] stays subscribed until the user goes back. [reviewable] is the
 * host's own statement that files in it can be marked reviewed.
 */
data class OpenChangeset(val uri: String, val store: ChannelStore<ChangesetState>, val reviewable: Boolean = false, val diff: OpenDiff? = null)

/** What loading one file's changes is doing: still going, or how it ended. */
sealed interface DiffLoad {
    data object Loading : DiffLoad

    data class Loaded(val result: DiffResult) : DiffLoad
}

/** One file's line-by-line changes on screen, over its changeset. [path] is how the file is named; [load] follows the loading. */
data class OpenDiff(val fileId: String, val path: String, val load: StateFlow<DiffLoad>)

/**
 * The chat whose transcript is on screen; its [store] stays subscribed until the user goes back. [expansion] outlives the
 * screen. [interactor] is what the person can do in it; it checks the connection's tier on every call, so a screen may
 * keep one while consent changes underneath it. [parent] is the chat this one was opened from when it is a subagent's
 * transcript: going back returns there, and the parent stays subscribed meanwhile.
 */
data class OpenChat(val uri: String, val store: ChatStore, val expansion: ExpansionState, val interactor: ChatInteractor, val parent: OpenChat? = null)

/** Where a GitHub user removes an authorized app. Signing out here only forgets the token; this removes the grant itself. */
const val GITHUB_AUTHORIZED_APPS_URL = "https://github.com/settings/applications"

/** Only https pages on GitHub are opened from the sign-in screen; anything else is shown as text, never launched. */
object SafeLinks {
    private val ALLOWED_HOSTS = setOf("github.com")

    fun isSafeVerificationUri(uri: String): Boolean {
        val parsed = parseUri(uri) ?: return false
        return parsed.scheme == "https" && parsed.host in ALLOWED_HOSTS && parsed.userInfo == null && parsed.port == -1
    }

    /**
     * Links inside an agent's output are untrusted text, so the only ones ever launched are plain https pages with a real
     * host name and no embedded credentials. A host that java.net.URI cannot parse as a server name (for example one written
     * with look-alike Unicode letters) is refused rather than shown, so a lookalike cannot pass for a familiar site.
     */
    fun isSafeWebLink(uri: String): Boolean {
        if (uri.length > MAX_LINK_LENGTH) return false
        val parsed = parseUri(uri) ?: return false
        val host = parsed.host ?: return false
        return parsed.scheme == "https" && host.isNotBlank() && parsed.userInfo == null && host.all { it.code in ASCII_PRINTABLE }
    }

    private const val MAX_LINK_LENGTH = 2_048
    private val ASCII_PRINTABLE = 0x21..0x7e
}
