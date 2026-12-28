package dev.ahpclient.state

import com.microsoft.agenthostprotocol.generated.SessionSummary

/**
 * How many of the connected host's sessions wait on the user, from one place: the same list ([RootStore.sessions]) and the same
 * test ([isWaiting]) the [InputNeededNotifier] uses, so the sessions header and the notification shade count the same sessions.
 * A session counts once however many requests it has stacked up.
 */
object NeedsYou {
    /** The one test of "waiting on the user", shared with [InputNeededDetector] and [InputNeededNotifier]. */
    fun isWaiting(session: SessionSummary): Boolean = session.status.activityState == ActivityState.NEEDS_INPUT

    /** The addresses of the sessions in [sessions] that wait on the user, each once. */
    fun waiting(sessions: List<SessionSummary>): Set<String> = sessions.filter(::isWaiting).mapTo(LinkedHashSet()) { it.resource }

    fun count(sessions: List<SessionSummary>): Int = waiting(sessions).size

    /**
     * The header line, or null when nothing may be said (F-2): only while [connection] is [ConnState.Online] and the host's own list has
     * [seeded]. Before that a zero would be a guess, so there is no line at all rather than a false "No session gates".
     */
    fun line(hostName: String?, connection: ConnState?, seeded: Boolean, sessions: List<SessionSummary>): NeedsYouLine? {
        if (hostName == null || connection != ConnState.Online || !seeded) return null
        return NeedsYouLine(count(sessions), hostName)
    }
}

/** What the sessions header says about who waits on the user. Only a line with someone waiting can be tapped (it filters the list). */
data class NeedsYouLine(val waiting: Int, val hostName: String) {
    val text: String get() = NeedsYouCopy.line(waiting, hostName)
    val tappable: Boolean get() = waiting > 0
}

/**
 * The needs-you words, kept together so review can change them in one place. A label that counts sessions waiting on the person, or heads a
 * list of them, says "session gates": that is the set the app has. It never says "needs you" or "all caught up", which would claim to know
 * everything that waits on the person, on every host and outside the app too. One session is one gate, however many requests it has.
 */
object NeedsYouCopy {
    /** Heads a list of gates that has no count of its own: the time group and the filter chip. */
    const val GATES = "Session gates"
    const val FILTER_CHIP = GATES
    const val CLEAR_FILTER = "Clear session gates filter"
    const val FILTER_EMPTY = "No session gates on this host now."

    /** Said in place of a zero while a connected host's own list has not arrived, or the host cannot be reached. */
    const val GATES_UNKNOWN = "Session gates not known yet"

    fun gates(count: Int): String = when (count) {
        0 -> "No session gates"
        1 -> "1 session gate"
        else -> "$count session gates"
    }

    fun line(waiting: Int, hostName: String): String = "${gates(waiting)} on $hostName"

    /** What a screen reader says for the inbox button, whose badge shows only the number. */
    fun inboxButton(count: Int): String = if (count > 0) "Inbox, ${gates(count)}" else "Inbox"
}
