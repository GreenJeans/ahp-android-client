package dev.ahpclient.state

import com.microsoft.agenthostprotocol.generated.SessionSummary

/**
 * The three kinds of notification about a session, each its own OS channel, so each can be set apart in the phone's settings. The
 * channels the app needs for itself (the monitoring service, and "monitoring stopped") are not about a session and are none of these.
 *
 * The ids of [NEEDS_YOU] and [FINISHED] are the ones those channels always had, so what a person set for them on the phone is kept.
 */
enum class NotificationClass(val channelId: String, val label: String, val description: String) {
    /** A session waits on the person. It alerts. */
    NEEDS_YOU("input_needed", "Needs you", "A session is waiting for your answer or approval."),

    /** A sitting's verdict has landed: one event, told once. */
    VERDICT("verdict", "Verdict", "A verdict you were waiting for has landed."),

    /** A routine session ended. Silent, grouped into one line, and off until chosen. */
    FINISHED("finished", "Finished", "A session you chose to hear about has stopped working. Silent, and off until you choose it on a host or a session."),
    ;

    /**
     * Whether what a notification of this class is about is over, as [session] is now in its host's list: the ask was answered or withdrawn,
     * the finished session works again, or the result was read or put away somewhere else.
     */
    fun isSettled(session: SessionSummary): Boolean = when (this) {
        NEEDS_YOU -> !NeedsYou.isWaiting(session)
        VERDICT -> session.status.isRead || session.status.isArchived
        FINISHED -> session.status.isRead || session.status.isArchived ||
            session.status.activityState.let { it == ActivityState.IN_PROGRESS || it == ActivityState.NEEDS_INPUT }
    }
}

/** The words of the notifications that do not come from a session, so they are tested without a phone. */
object NotificationText {
    const val MAX_PLACE = 40

    /** A host's name as a place: one short line, or null when there is nothing to show. */
    fun place(hostName: String?): String? {
        val oneLine = hostName?.replace(Regex("[\\s\\p{Cntrl}]+"), " ")?.trim()?.ifEmpty { null } ?: return null
        return if (oneLine.length <= MAX_PLACE) oneLine else oneLine.take(MAX_PLACE - 1).trimEnd() + "…"
    }

    /** All a locked phone shows: the class and the place. Never a title, a question, a result or a status. */
    fun lockScreen(cls: NotificationClass, hostName: String?): String = place(hostName)?.let { "${cls.label} on $it" } ?: cls.label

    /** "Needs you: approval on dev-box", with whatever of the shape and the place is not known left out. */
    fun needsYou(request: InputNeeded): String {
        val shape = request.shape ?: return lockScreen(NotificationClass.NEEDS_YOU, request.place)
        val what = "${NotificationClass.NEEDS_YOU.label}: $shape"
        return place(request.place)?.let { "$what on $it" } ?: what
    }

    /** The one line the finished sessions are grouped into. */
    fun finishedGroup(count: Int): String = if (count == 1) "1 session finished" else "$count sessions finished"
}

/**
 * One ask, one buzz. The same ask can reach the phone twice, as a push from the host and from the app's own monitoring, a few seconds
 * apart. The second is the same ask when the first is still showing and came by the other way less than [SAME_ASK_MS] ago; an older one
 * may be about an ask that was answered while the phone was away, so what comes then alerts.
 */
object OneBuzz {
    const val SAME_ASK_MS = 60_000L

    /** @param shownAt when the notification now showing for the session was posted by the other way, or null when none is. */
    fun sameAsk(shownAt: Long?, now: Long): Boolean = shownAt != null && now - shownAt in 0 until SAME_ASK_MS
}
