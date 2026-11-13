package dev.ahpclient.state

import com.microsoft.agenthostprotocol.generated.StateAction
import dev.ahpclient.clienttools.ClientToolHost
import dev.ahpclient.clienttools.ProvidedTools
import dev.ahpclient.clienttools.ToolProvision
import dev.ahpclient.platform.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext

/*
 * Offering the phone's tools to the sessions the person turned Provide tools on for (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5.2).
 *
 * For each such session that this host lists: subscribe to it, offer the tools whenever the connection is up and the session's state is current,
 * answer the calls in every chat of the session, and on the way out (the switch turned off, or this host stopped) withdraw the offer. The channels
 * the connection's policy lets the provide actions use are the ones granted here, and they are given back only after the withdrawal. A session
 * switched off and on again gets a new owner of its channels, so the old job finishing cannot take the new one's away.
 */
internal class HostToolProviders(
    private val host: HostSession,
    private val provided: ProvidedTools,
) {
    /** Runs until cancelled. One session's trouble ends that session's offer only. */
    suspend fun run() = supervisorScope {
        val jobs = HashMap<String, Job>()
        combine(provided.sessions.wanted, host.root.sessions) { wanted, listed ->
            val here = listed.mapTo(HashSet()) { it.resource }
            wanted.filterTo(HashSet()) { it in here }
        }.distinctUntilChanged().collect { serve ->
            // A session switched off is cancelled here; its job withdraws the offer as it ends, before its channels are given back.
            for (uri in jobs.keys.filter { it !in serve }) jobs.remove(uri)?.cancel()
            for (uri in serve) {
                if (uri in jobs) continue
                jobs[uri] = launch {
                    try {
                        provide(uri)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // A session that cannot be served is left unserved; the person sees the switch on and no tools in the session.
                    }
                }
            }
        }
    }

    private suspend fun provide(sessionUri: String) {
        val owner = Any()
        val tools = ClientToolHost(host.clientId, provided.displayName, provided.toolsFor(sessionUri), provided.plugins)
        val provision = ToolProvision(tools, toSession = { action -> send(sessionUri, action) })
        // Served before the offer goes out: the host starts reading the plugin as soon as it has it.
        val serving = provided.resources.hold(provided.plugins)
        val store = host.openSession(sessionUri)
        provided.sessions.permit(sessionUri, owner, setOf(sessionUri))
        try {
            coroutineScope {
                launch { provision.offer(online(store)) }
                launch { serveChats(sessionUri, owner, store, provision) }
            }
        } finally {
            // The withdrawal has gone out by now (ToolProvision.offer does it as it ends); only then do the channels stop being allowed and the plugin stop being served.
            withContext(NonCancellable) {
                host.closeSession(sessionUri)
                provided.sessions.release(sessionUri, owner)
                serving.release()
            }
        }
    }

    /** True while the connection is up and the session's snapshot is current: a publish before that would get no echo. */
    private fun online(store: SessionStore): Flow<Boolean> =
        combine(host.connection, store.subscribeNeeded, store.state) { connection, needsSubscribe, state ->
            connection == ConnState.Online && !needsSubscribe && state != null
        }

    private suspend fun serveChats(sessionUri: String, owner: Any, store: SessionStore, provision: ToolProvision) = coroutineScope {
        val serving = HashMap<String, Job>()
        store.state.filterNotNull().map { session -> session.chats.mapTo(HashSet()) { it.resource } }.distinctUntilChanged().collect { chatUris ->
            // The chat's channel is allowed before anything is sent on it.
            provided.sessions.permit(sessionUri, owner, chatUris + sessionUri)
            for (chatUri in serving.keys.filter { it !in chatUris }) serving.remove(chatUri)?.cancel()
            for (chatUri in chatUris) {
                if (chatUri !in serving) serving[chatUri] = launch { serveChat(chatUri, provision) }
            }
        }
    }

    private suspend fun serveChat(chatUri: String, provision: ToolProvision) {
        // Opened in the background, so the chat stays subscribed while the app is out of sight: a call can arrive then.
        val chat = host.openChat(chatUri, background = true)
        try {
            val current = combine(chat.cached, chat.subscribeNeeded) { cached, needsSubscribe -> !cached && !needsSubscribe }
            provision.serve(chat.state, current) { action -> send(chatUri, action) }
        } finally {
            host.closeChat(chatUri, background = true)
        }
    }

    private suspend fun send(channel: String, action: StateAction) {
        val outcome = host.dispatch(channel, action)
        if (outcome != DispatchOutcome.Accepted) throw IOException("the host did not take the action: $outcome")
    }
}
