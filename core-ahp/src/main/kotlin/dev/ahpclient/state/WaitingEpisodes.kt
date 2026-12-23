package dev.ahpclient.state

import com.microsoft.agenthostprotocol.generated.SessionInputRequest
import com.microsoft.agenthostprotocol.generated.SessionInputRequestChatInput
import com.microsoft.agenthostprotocol.generated.SessionInputRequestToolAuthentication
import com.microsoft.agenthostprotocol.generated.SessionInputRequestToolClientExecution
import com.microsoft.agenthostprotocol.generated.SessionInputRequestToolConfirmation
import com.microsoft.agenthostprotocol.generated.SessionInputRequestUnknown
import com.microsoft.agenthostprotocol.generated.SessionSummary
import com.microsoft.agenthostprotocol.generated.ToolCallConfirmationStatePendingConfirmation
import com.microsoft.agenthostprotocol.generated.ToolCallConfirmationStatePendingResultConfirmation
import dev.ahpclient.platform.Instant
import dev.ahpclient.platform.instantNow
import dev.ahpclient.platform.platformSynchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Since when each of one host's sessions has been waiting on the person, as this client saw it. AHP puts no time on a pending request, and
 * a session's `modifiedAt` moves for other reasons, so the clock starts when a request first appears here. A request that was already
 * pending when the app first saw it counts from then. Memory only.
 *
 * Two things feed it, both already flowing: the session list ([RootStore]) says that a session waits, and a subscribed session's state
 * ([SessionStore]) says on what. The list names no request, so a wait known only from the list is one unidentified episode; the first state
 * to name its requests hands them that start. From then on each request has its own, and a request not seen before starts now.
 */
class WaitingEpisodes(private val now: () -> Instant = ::instantNow) {
    /** [unidentified] is the start of a wait whose requests are not known yet; once [requests] has any, it is null. */
    private class Episode(val unidentified: Instant?, val requests: Map<String, Instant>) {
        val since: Instant? get() = unidentified ?: requests.values.minOrNull()
    }

    private val lock = Any()
    private val episodes = HashMap<String, Episode>()

    private val _since = MutableStateFlow<Map<String, Instant>>(emptyMap())

    /** By session address, when the longest-standing of its pending requests first appeared. A session that is not waiting is absent. */
    val since: StateFlow<Map<String, Instant>> = _since.asStateFlow()

    /** The host's own list, whole: a session that no longer waits, or is gone, loses its episode, and one that has begun to wait gets one. */
    internal fun onSessions(sessions: Collection<SessionSummary>) = platformSynchronized(lock) {
        val waiting = sessions.filter(NeedsYou::isWaiting).mapTo(HashSet()) { it.resource }
        episodes.keys.retainAll(waiting)
        waiting.forEach { uri -> episodes.getOrPut(uri) { Episode(now(), emptyMap()) } }
        publish()
    }

    /** What the session at [uri] is blocked on, from its own state. */
    internal fun onRequests(uri: String, inputNeeded: List<SessionInputRequest>) = platformSynchronized(lock) {
        val keys = inputNeeded.mapNotNull(::keyOf)
        val current = episodes[uri]
        if (keys.isNotEmpty()) {
            val fresh = current?.unidentified ?: now()
            episodes[uri] = Episode(null, keys.associateWith { current?.requests?.get(it) ?: fresh })
        } else if (current != null && current.unidentified == null) {
            episodes.remove(uri)
        }
        // A wait nothing has named yet is left to the list: a host may say that a session waits without saying on what.
        publish()
    }

    private fun publish() {
        _since.value = episodes.entries.mapNotNull { (uri, episode) -> episode.since?.let { uri to it } }.toMap()
    }

    companion object {
        /**
         * What makes a pending request the same one from one state to the next, or null for one the person is not asked about. It is the
         * request's own id (a tool call's `toolCallId`, a question's request id) within its chat. Confirming a call and confirming its
         * result are two requests with one `toolCallId`, so the kind is part of the key.
         */
        internal fun keyOf(request: SessionInputRequest): String? = when (request) {
            is SessionInputRequestToolConfirmation -> when (val call = request.value.toolCall) {
                is ToolCallConfirmationStatePendingConfirmation -> "tool|${request.value.chat}|${call.value.toolCallId}"
                is ToolCallConfirmationStatePendingResultConfirmation -> "result|${request.value.chat}|${call.value.toolCallId}"
                else -> "entry|${request.value.id}"
            }
            is SessionInputRequestChatInput -> "input|${request.value.chat}|${request.value.request.id}"
            is SessionInputRequestToolAuthentication -> "auth|${request.value.chat}|${request.value.toolCall.toolCallId}"
            // Work handed to a client, not a prompt: the protocol does not count it as input needed.
            is SessionInputRequestToolClientExecution -> null
            is SessionInputRequestUnknown -> "unknown|${request.raw["id"] ?: request.raw}"
        }
    }
}

/** One [WaitingEpisodes] per host for as long as the app runs, so leaving a host and connecting to it again does not start the clocks over. */
class WaitingEpisodesByHost(private val now: () -> Instant = ::instantNow) {
    private val lock = Any()
    private val byHost = HashMap<String, WaitingEpisodes>()

    fun of(hostId: String): WaitingEpisodes = platformSynchronized(lock) { byHost.getOrPut(hostId) { WaitingEpisodes(now) } }
}
