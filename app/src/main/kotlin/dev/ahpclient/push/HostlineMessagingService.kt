package dev.ahpclient.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.ahpclient.AhpApp
import dev.ahpclient.AppContainer
import dev.ahpclient.platform.instantNow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Receives what the Hostline relay forwards: an FCM data message whose `wp` is a host's Web Push message, sealed for this install (RFC 8291),
 * base64url, beside the relay's copies of its `ttl`, `urgency` and `topic`. It is tried with each host's keys; the host whose keys open it is
 * the one it came from, and only a session on that host is ever opened from it. Every high-priority message ends in a notification: one that
 * cannot be opened or read is the fixed placeholder, with nothing of the message in it, except when the phone holds no push keys at all
 * (Notifications are off everywhere), or the message is a finished session the person did not ask to hear of (that class is off until
 * chosen): then it is dropped. Nothing here throws out of the service.
 */
class HostlineMessagingService : FirebaseMessagingService() {
    private val container get() = (application as AhpApp).container

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        val high = message.priority == RemoteMessage.PRIORITY_HIGH || message.originalPriority == RemoteMessage.PRIORITY_HIGH
        val urgency = data["urgency"]
        var from: String? = null
        val post = try {
            // FCM gives a data message about ten seconds; the keys are read from the sealed store well inside that. Null: not read in time.
            val keys = runBlocking { withTimeoutOrNull(KEYS_TIMEOUT_MS) { container.pushKeyring.allKeys() } }
            val opened = data["wp"]?.let { wp -> keys?.let { PushDelivery.trialOpen(it) { key -> WebPushCrypto.openBase64(wp, key) } } }
            from = opened?.hostId
            // No keys at all: nothing can be for this phone any more, so nothing is shown. Keys that could not be read count as some.
            PushDelivery.decide(opened, high, urgency, hasKeys = keys == null || keys.isNotEmpty())
        } catch (_: Exception) {
            PushDelivery.decide(null, high, urgency)
        }
        try {
            if (post != null) {
                val notifier = PushNotifier(this, container.pushIntentSecret)
                val context = pushContext(post.hostId)
                if (PushDelivery.isWanted(post, context?.finished, container.sessionOnScreen())) notifier.post(post, context?.place, message.sentTime)
                notifier.settle(post, message.sentTime)
            }
        } catch (_: RuntimeException) {
            // A notification the system refused (blocked channel, a bad tag): nothing more can be shown from here.
        }
        from?.let(::recordArrival)
    }

    /** Null when it could not be read in time, or at all: a session that needs the person is still told of, without the place. */
    private fun pushContext(hostId: String?): AppContainer.PushContext? = try {
        runBlocking { withTimeoutOrNull(CONTEXT_TIMEOUT_MS) { container.pushContext(hostId) } }
    } catch (_: Exception) {
        null
    }

    /** The path from [hostId] works: said on its card. After the notification, which matters more, and never at its cost. */
    private fun recordArrival(hostId: String) {
        try {
            runBlocking { withTimeoutOrNull(RECORD_TIMEOUT_MS) { container.pushArrivals.record(hostId, instantNow()) } }
        } catch (_: Exception) {
            // The time is not saved: the card goes on showing the one before.
        }
    }

    /** A new token: the live hosts with Notifications on register it now; the others at their next connection (the relay has no update call). */
    override fun onNewToken(token: String) {
        container.pushTokenChanged()
    }

    private companion object {
        const val KEYS_TIMEOUT_MS = 5_000L
        const val CONTEXT_TIMEOUT_MS = 1_000L
        const val RECORD_TIMEOUT_MS = 1_000L
    }
}
