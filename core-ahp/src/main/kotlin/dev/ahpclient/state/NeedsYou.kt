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
     * [seeded]. Before that a zero would be a guess, so there is no line at all rather than a false "All caught up".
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

/** The needs-you words, kept together so review can change them in one place. */
object NeedsYouCopy {
    const val CAUGHT_UP = "All caught up"
    const val FILTER_CHIP = "Waiting on you"
    const val CLEAR_FILTER = "Clear waiting filter"
    const val FILTER_EMPTY = "Nothing is waiting on you now."

    fun line(waiting: Int, hostName: String): String = when (waiting) {
        0 -> CAUGHT_UP
        1 -> "1 session waiting on you on $hostName"
        else -> "$waiting sessions waiting on you on $hostName"
    }
}
