package dev.ahpclient.ahp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * What a connection may register for push on one host, once the person turned Notifications on for it: this install's own id for that host,
 * this app's platform, and the relay this app ships with. Folded into a tier with [CapabilityPolicy.withPush]; without one, nothing push-related
 * is sent at all. See `@ahpd/push` 0.16 and the design pinned in shared-knowledge `platforms/HOSTLINE-PUSH-DESIGN.md` (b86e36a).
 */
data class PushGrant(
    val installId: String,
    val platform: String,
    val relayOrigin: String = PushProtocol.RELAY_ORIGIN,
)

/** The names `@ahpd/push` 0.16 answers to, and the facts about them this app relies on. */
object PushProtocol {
    /** The one relay this app registers endpoints at. Its host is what an operator adds to the plugin's `relayHosts`. */
    const val RELAY_ORIGIN = "https://hostline-push-relay.greenjeans.workers.dev"

    /** The host part of [RELAY_ORIGIN], as an operator writes it in `relayHosts`. */
    const val RELAY_HOST = "hostline-push-relay.greenjeans.workers.dev"

    /** The configuration line a host operator adds so this app's relay is allowed (shown copyable when the host refuses it). */
    const val RELAY_HOSTS_SNIPPET = "\"relayHosts\": [\"$RELAY_HOST\"]"

    /** Registers (or registers again) one device. A plugin method, not an action. */
    const val PUT = "x-ahpd/push/put"

    /** Takes one device out. */
    const val REMOVE = "x-ahpd/push/remove"

    /** The caller's own devices, as a records channel. */
    const val DEVICES_CHANNEL = "x-ahpd-push://"

    /** The prefix of the channel's own actions: `added`, `changed`, `removed`. */
    const val DEVICES_ACTION_PREFIX = "x-ahpd-push/"

    /** The one `push:` address this app reads: the host's VAPID public key. */
    const val VAPID_URI = "push://vapid"

    /** The resource scheme the plugin serves. */
    const val SCHEME = "push"

    const val TRANSPORT_WEBPUSH = "webpush"

    /** `audience` this app registers with unless told otherwise: every session of the signed-in person. */
    const val AUDIENCE_PERSON = "person"
    val AUDIENCES = setOf(AUDIENCE_PERSON, "device")

    /** A device id `push://devices/<id>` can name: no `/` or `?` (the plugin's own rule), and kept short and plain here. */
    private val INSTALL_ID = Regex("^[A-Za-z0-9._-]{1,128}$")

    fun isInstallId(id: String): Boolean = INSTALL_ID.matches(id)

    /**
     * Whether a host's `initialize` metadata says it can register a phone by `webpush`: its `push` resource provider's manifest names
     * `transport`. A host before 0.16 ignores `transport` and refuses a phone with an endpoint, so without it nothing is registered.
     * ahpd 0.16 sends the providers under the flat key `ahpd.resourceProviders`; a nested `ahpd` → `resourceProviders` is read too.
     */
    fun hostOffersWebPush(meta: Map<String, JsonElement>?): Boolean {
        if (meta == null) return false
        val providers = (meta["ahpd.resourceProviders"] as? JsonObject)
            ?: ((meta["ahpd"] as? JsonObject)?.get("resourceProviders") as? JsonObject)
            ?: return false
        val push = providers[SCHEME] as? JsonObject ?: return false
        return namesTransport(push, depth = 0)
    }

    private fun namesTransport(element: JsonElement, depth: Int): Boolean {
        if (depth > 12) return false
        return when (element) {
            is JsonObject -> element.containsKey("transport") || element.values.any { namesTransport(it, depth + 1) }
            is JsonArray -> element.any { namesTransport(it, depth + 1) }
            else -> false
        }
    }
}
