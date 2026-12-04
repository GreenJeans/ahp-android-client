package dev.ahpclient.push

import dev.ahpclient.ahp.AhpException
import dev.ahpclient.ahp.CapabilityDeniedException
import dev.ahpclient.ahp.PushGrant
import dev.ahpclient.ahp.PushProtocol
import dev.ahpclient.platform.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The push calls on one host's live connection (see `HostSession.push`). Each is checked by the connection's policy before it is sent. */
interface PushHostLink {
    /** Whether the host's last `initialize` said it registers phones by Web Push (`@ahpd/push` 0.16+). */
    val offersWebPush: Boolean

    /** What the live connection may register, or null when it was made with Notifications off (or there is no connection). */
    val grant: PushGrant?

    /** The host's VAPID public key, base64url. */
    suspend fun vapidKey(): String

    /** Subscribes to this person's devices on the host and answers their ids. */
    suspend fun devices(): Set<String>

    suspend fun put(id: String, record: JsonObject)

    suspend fun remove(id: String)
}

/** This install's Web Push keys for one host, as the record carries them: the P-256 public point and the auth secret, base64url. */
data class PushPublicKeys(val p256dh: String, val auth: String)

/** What a registration was last made with: the relay's endpoint, the push token it was made for, and the host key it is bound to. */
data class PushBinding(val endpoint: String, val token: String, val vapidKey: String)

/**
 * Where each host's push keys live, sealed at rest. The private key never leaves the platform implementation; only the public halves come
 * back here. A host's keys are made the first time they are asked for and kept until [wipe].
 */
interface PushKeyring {
    suspend fun publicKeys(hostId: String): PushPublicKeys

    suspend fun binding(hostId: String): PushBinding?

    suspend fun setBinding(hostId: String, binding: PushBinding)

    /** Forgets everything kept for [hostId]: its keys and its binding. Safe when there is nothing. */
    suspend fun wipe(hostId: String)

    /** The hosts that have keys kept. */
    suspend fun hostIds(): Set<String>
}

/** The phone's push token (FCM on Android), or null when the phone has no push service (no Google Play services). */
fun interface PushTokens {
    suspend fun current(): String?
}

/** Thrown by a [PushRelay] that could not give an endpoint: [message] is said to the person. */
class PushRelayException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The relay this app ships with (see [PushProtocol.RELAY_ORIGIN]): it turns a push token and a host's VAPID key into a Web Push endpoint. */
fun interface PushRelay {
    /** @throws PushRelayException when it gives none. */
    suspend fun subscribe(platform: String, token: String, hostVapidPublicKey: String): String
}

/** Where Notifications stand for one host, as Settings shows it. */
sealed interface PushStatus {
    /** Turned off, or never turned on. */
    data object Off : PushStatus

    /** On, and registering now. */
    data object Working : PushStatus

    /** On, and this phone is registered on the host. */
    data object Registered : PushStatus

    /** The host is older than `@ahpd/push` 0.16, or has no push plugin: it cannot register this phone. Not an error. */
    data object HostTooOld : PushStatus

    /** The host refused (`-32009`): its operator does not let this person get notifications. Not an error. */
    data object NotAllowedByHost : PushStatus

    /** The host refused this app's relay (`-32602`): its operator has to add [PushProtocol.RELAY_HOSTS_SNIPPET] to the plugin's options. */
    data object RelayNotAllowed : PushStatus

    /** The phone has no push service (no Google Play services). Background monitoring is the way to be told. */
    data object NoPushService : PushStatus

    /** On, but the last try failed; it is tried again at the next connection. [message] is said to the person. */
    data class Failed(val message: String) : PushStatus
}

/**
 * Registers this install on one host, and takes it off again: the app side of `@ahpd/push` 0.16's relay path.
 *
 * [ensure] runs on every connection made with Notifications on: it checks the host's manifest, subscribes to this person's devices, reads the
 * host's VAPID key, asks the relay for an endpoint when the push token or the host key has changed since the last one (or there is none), and
 * puts the device again when the host does not list this install's id or the endpoint is new. The put is unconditional and idempotent: no
 * `ifMatch`, since neither put nor subscribe has an etag. A record says `audience: person` (every session of the signed-in person).
 */
class PushRegistrar(
    private val keyring: PushKeyring,
    private val relay: PushRelay,
    private val tokens: PushTokens,
    /** The language the host words this phone's notifications in, as a BCP 47 tag, or null to leave it to the host. */
    private val lang: () -> String? = { null },
) {
    suspend fun ensure(hostId: String, link: PushHostLink): PushStatus {
        val grant = link.grant ?: return PushStatus.Off
        if (!link.offersWebPush) return PushStatus.HostTooOld
        return try {
            val token = tokens.current() ?: return PushStatus.NoPushService
            val listed = grant.installId in link.devices()
            val vapid = link.vapidKey()
            val keys = keyring.publicKeys(hostId)
            val kept = keyring.binding(hostId)
            val binding = if (kept != null && kept.token == token && kept.vapidKey == vapid) {
                kept
            } else {
                PushBinding(relay.subscribe(grant.platform, token, vapid), token, vapid)
            }
            if (!listed || binding !== kept) {
                link.put(grant.installId, record(grant, binding.endpoint, keys))
                // Kept only once the host has it: a put that failed leaves the old binding, so the next try puts the new endpoint again
                // rather than taking "listed, same binding" for registered while the host still holds the old one.
                if (binding !== kept) keyring.setBinding(hostId, binding)
            }
            PushStatus.Registered
        } catch (e: CancellationException) {
            throw e
        } catch (e: AhpException.Rpc) {
            refusal(e)
        } catch (e: PushRelayException) {
            PushStatus.Failed(e.message ?: "The push relay did not answer.")
        } catch (e: CapabilityDeniedException) {
            PushStatus.Failed("This app refused to send that registration.")
        } catch (e: AhpException) {
            PushStatus.Failed("The host did not answer as expected.")
        } catch (e: IOException) {
            PushStatus.Failed("The registration could not be saved or sent.")
        } catch (e: Exception) {
            // A keyring that could not seal (a Keystore failure, say) must not end the caller's work.
            PushStatus.Failed("The registration could not be made on this phone.")
        }
    }

    /**
     * Takes this install off [hostId], best effort: `x-ahpd/push/remove` on [link] when it is live and was made with Notifications on, then the
     * keys and binding kept for the host are wiped whatever the host said. Never throws for a host that is gone or refuses.
     */
    suspend fun unregister(hostId: String, link: PushHostLink?) {
        removeOnly(link)
        try {
            keyring.wipe(hostId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A key that cannot be wiped cannot be read either once its sealing key is gone; nothing more to do.
        }
    }

    /** `x-ahpd/push/remove` for this install on [link], best effort, keeping the keys (for Pro lapsing: they are used again when it is back). */
    suspend fun removeOnly(link: PushHostLink?) {
        val grant = link?.grant ?: return
        try {
            link.remove(grant.installId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best effort: a device the host already dropped (-32008), a refusal, or no connection.
        }
    }

    private fun refusal(e: AhpException.Rpc): PushStatus = when {
        e.code == PERMISSION_DENIED -> PushStatus.NotAllowedByHost
        e.code == INVALID_PARAMS && RELAY_REFUSAL in (e.message ?: "") -> PushStatus.RelayNotAllowed
        e.code == NOT_FOUND -> PushStatus.Failed("The host has no push key yet. Restart its push plugin and try again.")
        else -> PushStatus.Failed("The host refused the registration (${e.code}).")
    }

    companion object {
        /** `@ahpd/push`: a write another person's, or a role without `push:write`. */
        const val PERMISSION_DENIED = -32009

        const val INVALID_PARAMS = -32602

        /** `push://vapid` on a host with no key pair. */
        const val NOT_FOUND = -32008

        /** The words of `@ahpd/push` 0.16 for an endpoint whose host is neither in `webPushHosts` nor `relayHosts`. */
        const val RELAY_REFUSAL = "which is not a push service this host allows"

        /** The record this app writes, and the only one [dev.ahpclient.ahp.CapabilityPolicy.checkParams] admits. */
        fun record(grant: PushGrant, endpoint: String, keys: PushPublicKeys, lang: String? = null): JsonObject = buildJsonObject {
            put("transport", PushProtocol.TRANSPORT_WEBPUSH)
            put("platform", grant.platform)
            put("endpoint", endpoint)
            put("keys", buildJsonObject {
                put("p256dh", keys.p256dh)
                put("auth", keys.auth)
            })
            if (lang != null) put("lang", lang)
            put("audience", PushProtocol.AUDIENCE_PERSON)
        }
    }

    private fun record(grant: PushGrant, endpoint: String, keys: PushPublicKeys): JsonObject =
        record(grant, endpoint, keys, lang()?.takeIf { LANG.matches(it) })

    private val LANG = Regex("^[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8}){0,4}$")
}
