package dev.ahpclient.app

import com.microsoft.agenthostprotocol.generated.SessionSummary
import dev.ahpclient.platform.currentTimeMillis
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.NotificationClass
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** The session notifications showing on the phone, whichever way they came. */
interface ShownNotices {
    /** The sessions with a notification of [cls] showing, by address, each with when it was posted (milliseconds since 1970). */
    fun showing(cls: NotificationClass): Map<String, Long>

    fun clear(cls: NotificationClass, resource: String)
}

/**
 * Takes a notification away when its subject is resolved somewhere else ([NotificationClass.isSettled]), on every connected host and
 * whether or not monitoring is on. The monitor clears only what it posted itself; a push is posted with nothing watching, so this is
 * what clears it. It listens to the lists the connections already keep and asks a host for nothing.
 *
 * Two things count as resolved. A change this saw happen: the session was not settled and now is, or has left the list. And, when a
 * host comes online, whose list is then fresh: a notification from well before that for a session that is settled now. One posted
 * within [marginMs] of coming online is left alone, since a push can be faster than the list, and an ask must not be lost to a late list.
 */
class ResolvedNotices(
    private val shown: ShownNotices,
    private val marginMs: Long = 10_000,
    private val now: () -> Long = ::currentTimeMillis,
) {
    /** Runs until cancelled. */
    suspend fun run(hosts: Flow<List<ConnectedHost>>) {
        hosts.collectLatest { list -> coroutineScope { list.forEach { entry -> launch { watch(entry.session.connection, entry.session.root.sessions) } } } }
    }

    internal suspend fun watch(connection: StateFlow<ConnState>, sessions: StateFlow<List<SessionSummary>>) {
        connection.collectLatest { state ->
            if (state != ConnState.Online) return@collectLatest
            var before: Map<String, SessionSummary>? = null
            sessions.collect { list ->
                val current = list.associateBy { it.resource }
                before?.let { changed(it, current) } ?: online(current)
                before = current
            }
        }
    }

    private fun online(current: Map<String, SessionSummary>) {
        val limit = now() - marginMs
        NotificationClass.entries.forEach { cls ->
            shown.showing(cls).forEach { (resource, postedAt) ->
                // A session that is not in this list may be another host's.
                if (postedAt < limit && current[resource]?.let(cls::isSettled) == true) shown.clear(cls, resource)
            }
        }
    }

    private fun changed(before: Map<String, SessionSummary>, current: Map<String, SessionSummary>) {
        before.forEach { (resource, old) ->
            val new = current[resource]
            if (new === old) return@forEach
            NotificationClass.entries.forEach { cls ->
                if (new == null || (!cls.isSettled(old) && cls.isSettled(new))) shown.clear(cls, resource)
            }
        }
    }
}
