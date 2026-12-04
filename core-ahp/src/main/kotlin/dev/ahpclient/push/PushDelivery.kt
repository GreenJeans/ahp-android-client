package dev.ahpclient.push

/** The notification a push message ends in. [hostId] and [uri] are set only for a message that was opened with a host's key. */
data class PushPost(
    val needsInput: Boolean,
    val title: String,
    val body: String?,
    /** The tag it is posted under: the session's address, so a push and a background-monitoring alert for one session replace each other. */
    val tag: String,
    val hostId: String?,
    val uri: String?,
)

/**
 * Decides what an FCM data message is shown as. A message opened with a host's key and readable is shown as the host worded it, deep-linking
 * to the session only on that host. Anything else (no `wp`, no key that opens it, a body that is not a notice) is shown as the fixed
 * [PushNotice.PLACEHOLDER_TITLE] and nothing of the message, when it came at high priority or `urgency: high`: Android expects every
 * high-priority message to end in a notification, unless the phone holds no push keys at all (then it cannot be for this phone: dropped). A
 * normal-priority message that cannot be read is dropped (it would only have said that a session finished, and the placeholder says
 * something else).
 */
object PushDelivery {
    /** The tag placeholders share, so a run of unreadable messages is one notification, not many. */
    const val PLACEHOLDER_TAG = "hostline-push"

    /**
     * @param opened the host whose key opened the message and what it said (null notice: opened but not a notice), or null when none did.
     * @param highPriority FCM delivered it as a high-priority message.
     * @param urgency the relay's copy of the Web Push `Urgency` header, if it gave one.
     * @param hasKeys whether this phone holds push keys for any host (true when that could not be read). With none, nothing here can be for
     * this phone any more (Notifications are off everywhere, or the host kept a registration the app took back while it was offline), so a
     * message that does not open is dropped rather than shown as a placeholder with nothing behind it.
     */
    fun decide(opened: Opened?, highPriority: Boolean, urgency: String?, hasKeys: Boolean = true): PushPost? {
        val notice = opened?.notice
        if (opened != null && notice != null) {
            return PushPost(
                needsInput = notice.needsInput,
                title = notice.title,
                body = notice.body.ifEmpty { null },
                tag = notice.uri ?: PLACEHOLDER_TAG,
                hostId = opened.hostId,
                uri = notice.uri,
            )
        }
        if (!hasKeys) return null
        if (!highPriority && urgency?.trim()?.lowercase() != "high") return null
        return PushPost(needsInput = true, title = PushNotice.PLACEHOLDER_TITLE, body = null, tag = PLACEHOLDER_TAG, hostId = opened?.hostId, uri = null)
    }

    data class Opened(val hostId: String, val notice: PushNotice?)

    /**
     * Tries [open] with each host's keys in [hostIds] until one opens the message: the host whose key opens it is the one it came from (the relay
     * carries no host hint). [open] answers the opened bytes or null, and must not throw.
     */
    fun <K> trialOpen(keys: Map<String, K>, open: (K) -> ByteArray?): Opened? {
        for ((hostId, key) in keys) {
            val plain = open(key) ?: continue
            return Opened(hostId, PushNotice.parse(plain))
        }
        return null
    }
}
