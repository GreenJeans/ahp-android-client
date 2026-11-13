package dev.ahpclient.clienttools

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/*
 * Which sessions the person has turned Provide tools on for, and which channels the connection's policy lets the three provide actions use
 * (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, AC2 and M14).
 *
 * The two are kept apart on purpose. [wanted] is the person's choice and changes the moment they tap. [channels] is what the policy
 * reads at every send, and it only changes when the code that serves a session says so: a session that is switched off keeps its
 * channels until its tools have been withdrawn, so the withdrawal is not refused by the policy it is withdrawing under.
 */
class ProvidingSessions {
    private val _wanted = MutableStateFlow<Set<String>>(emptySet())

    /** The sessions the person wants to offer the phone's tools to. Memory only: after a restart nothing is wanted. */
    val wanted: StateFlow<Set<String>> = _wanted.asStateFlow()

    private class Permit(val owner: Any, val channels: Set<String>)

    private val permitted = MutableStateFlow<Map<String, Permit>>(emptyMap())

    fun want(sessionUri: String) = _wanted.update { it + sessionUri }

    fun unwant(sessionUri: String) = _wanted.update { it - sessionUri }

    fun unwantAll() {
        _wanted.value = emptySet()
    }

    /** Every channel the provide actions may go to now: the sessions being served and their chats. What [dev.ahpclient.ahp.CapabilityPolicy.withProviding] reads. */
    fun channels(): Set<String> = permitted.value.values.flatMapTo(HashSet()) { it.channels }

    /**
     * Lets the provide actions use [channels] for [sessionUri], on behalf of [owner]. A later call by the same owner replaces them.
     * A session that was switched off and on again is served by a new owner, so the old one finishing never takes the new one's channels away.
     */
    internal fun permit(sessionUri: String, owner: Any, channels: Set<String>) = permitted.update { it + (sessionUri to Permit(owner, channels)) }

    internal fun release(sessionUri: String, owner: Any) = permitted.update { if (it[sessionUri]?.owner === owner) it - sessionUri else it }

    /** Returns once no session is being served, so a caller about to drop the connection can let the withdrawals go out first. */
    suspend fun awaitIdle() {
        permitted.first { it.isEmpty() }
    }
}

/** What a [dev.ahpclient.state.HostSession] needs to offer the phone's tools: which sessions the person chose, who this client is to the model, and the tools for one session. */
class ProvidedTools(
    val sessions: ProvidingSessions,
    val displayName: String,
    /** Published with the tools of every session, and served to the host from [resources] for as long as the session's offer lasts. */
    val plugins: List<VirtualPlugin> = emptyList(),
    /** What the host's connection answers with when it asks for a plugin's files; one per host, shared by all of its sessions. */
    val resources: ClientPlugins = ClientPlugins(),
    /** A new set per session, so each has its own notification count (M13). */
    val toolsFor: (sessionUri: String) -> List<ClientTool>,
)
