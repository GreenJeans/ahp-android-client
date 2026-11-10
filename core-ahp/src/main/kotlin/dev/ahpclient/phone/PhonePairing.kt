package dev.ahpclient.phone

/** Whether the phone can sign a Nexus decision now. */
enum class DeviceKeyStatus {
    /** Before Android 11 the device check cannot be tied to a key, so the phone does not sign decisions at all. */
    UNSUPPORTED,

    /** No decision key yet: the phone is not paired. */
    MISSING,

    READY,

    /** The key is gone for good, because the screen lock was removed or a new fingerprint or face was added. Pair the phone again. */
    INVALIDATED,
}

/** What the person gives the pairing script (`tools/phone-pair.mjs` in the nexus repo): the key, and the fingerprint to compare. */
data class PairingInfo(val keyId: String, val fingerprint: String, val publicKeyBase64: String)

/** The key store could not make the decision key. The message says what to try, in words the settings screen can show. */
class DeviceKeyException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** What the settings screen needs of the phone's decision key: to look at it, and to make a new one. */
interface PhonePairing {
    fun status(): DeviceKeyStatus

    /** The key and the fingerprint to compare on the computer, or null when there is no key to pair. */
    fun pairingInfo(): PairingInfo?

    /**
     * Makes a new key, replacing any there was (the phone has to be paired again), and returns its public half as SPKI DER.
     *
     * @throws DeviceKeyException when the phone cannot make one.
     * @throws IllegalStateException on a phone that cannot tie the device check to a key at all.
     */
    fun createKey(): ByteArray
}
