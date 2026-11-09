package dev.ahpclient.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.util.Base64
import androidx.annotation.RequiresApi
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import dev.ahpclient.phone.DeviceSigner
import dev.ahpclient.phone.PhoneDecision
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.ProviderException
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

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

/** The Keystore could not make the decision key. The message says what to try, in words the settings screen can show. */
class DeviceKeyException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The phone's decision key (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5.1 and M10): an EC P-256 key that lives in
 * the Android Keystore, in StrongBox where the phone has it, and cannot be used without the device check for each signature. The key never
 * leaves the device, and nothing here can sign without the person passing a fingerprint, face or screen-lock prompt that names this
 * decision as the thing being unlocked (a `CryptoObject`, so the check is the Keystore's own and not a flag this app sets).
 *
 * A signature is ASN.1 DER ECDSA over SHA-256, the form the gate store verifies. Everything that goes wrong (no screen, a cancelled
 * prompt, no screen lock, a lost key) is a null, which [dev.ahpclient.phone.PhoneDecider] reports as the person declining: nothing is signed.
 * An approval check that arrives while the app is in the background is refused rather than queued, as for [BiometricApprovalGate].
 *
 * [screens] is the stack the activity attaches itself to; share the one in [BiometricApprovalGate] so a prompt is only ever shown over
 * an app that is on screen.
 */
class KeystoreDeviceSigner(
    private val screens: AttachedStack<FragmentActivity>,
    private val alias: String = DEFAULT_ALIAS,
) : DeviceSigner {
    private val keyStore: KeyStore by lazy { KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) } }

    override val publicKeySpki: ByteArray
        get() = (keyStore.getCertificate(alias) ?: throw IllegalStateException("the phone has no decision key")).publicKey.encoded

    fun status(): DeviceKeyStatus {
        if (!isSupported(Build.VERSION.SDK_INT)) return DeviceKeyStatus.UNSUPPORTED
        val entry = try {
            keyStore.getKey(alias, null)
        } catch (_: GeneralSecurityException) {
            return DeviceKeyStatus.INVALIDATED
        } ?: return DeviceKeyStatus.MISSING
        return try {
            newSignature(entry as PrivateKey)
            DeviceKeyStatus.READY
        } catch (_: GeneralSecurityException) {
            DeviceKeyStatus.INVALIDATED
        } catch (_: ProviderException) {
            DeviceKeyStatus.INVALIDATED
        }
    }

    /** The key and the fingerprint to compare on the computer, or null when there is no key to pair. */
    fun pairingInfo(): PairingInfo? {
        if (status() != DeviceKeyStatus.READY) return null
        val spki = publicKeySpki
        val keyId = PhoneDecision.keyId(spki)
        return PairingInfo(keyId, PhoneDecision.fingerprint(keyId), Base64.encodeToString(spki, Base64.NO_WRAP))
    }

    /** Makes a new key, replacing any there was (the phone has to be paired again), and returns its public half as SPKI DER. */
    @Synchronized
    fun createKey(): ByteArray {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { "the device check can only be tied to a key from Android 11" }
        destroyKey()
        try {
            generate()
        } catch (e: GeneralSecurityException) {
            // The usual cause is a phone with no screen lock: the Keystore will not make a key that needs the device check for it.
            throw DeviceKeyException("the phone could not make a decision key (${e.javaClass.simpleName}); is a screen lock set?", e)
        } catch (e: ProviderException) {
            throw DeviceKeyException("the phone could not make a decision key (${e.javaClass.simpleName})", e)
        }
        return publicKeySpki
    }

    @Synchronized
    fun destroyKey() {
        try {
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        } catch (_: GeneralSecurityException) {
            // An entry that cannot be deleted cannot be used to sign without the device check either.
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun generate() {
        fun spec(strongBox: Boolean): KeyGenParameterSpec =
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec(CURVE))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(true)
                // Zero seconds: the check is needed for every signature, not once in a while.
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                .setInvalidatedByBiometricEnrollment(true)
                .setIsStrongBoxBacked(strongBox)
                .build()
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        try {
            generator.initialize(spec(strongBox = true))
            generator.generateKeyPair()
        } catch (_: StrongBoxUnavailableException) {
            generator.initialize(spec(strongBox = false))
            generator.generateKeyPair()
        }
    }

    /** What the Keystore says about the key, for the settings screen and the tests; null when there is none. */
    internal fun keyInfo(): KeyInfo? {
        val key = (keyStore.getKey(alias, null) as? PrivateKey) ?: return null
        return KeyFactory.getInstance(key.algorithm, ANDROID_KEYSTORE).getKeySpec(key, KeyInfo::class.java)
    }

    private fun newSignature(key: PrivateKey): Signature = Signature.getInstance(SIGNATURE_ALGORITHM).apply { initSign(key) }

    override suspend fun sign(message: ByteArray): ByteArray? {
        if (!isSupported(Build.VERSION.SDK_INT)) return null
        val activity = screens.top() ?: return null
        val signature = try {
            newSignature((keyStore.getKey(alias, null) as? PrivateKey) ?: return null)
        } catch (_: GeneralSecurityException) {
            return null
        } catch (_: ProviderException) {
            return null
        }
        // Prompts belong to the main thread, and checking first means a phone with no screen lock is told no, not shown nothing.
        return withContext(Dispatchers.Main) {
            if (BiometricManager.from(activity).canAuthenticate(BiometricApprovalGate.AUTHENTICATORS) != BiometricManager.BIOMETRIC_SUCCESS) {
                null
            } else {
                prompt(activity, signature, message)
            }
        }
    }

    private suspend fun prompt(activity: FragmentActivity, signature: Signature, message: ByteArray): ByteArray? =
        suspendCancellableCoroutine { continuation ->
            val callback = object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    // The signature object the Keystore unlocked for this check; any other one would be refused by the Keystore.
                    val signed = try {
                        result.cryptoObject?.signature?.let {
                            it.update(message)
                            it.sign()
                        }
                    } catch (_: GeneralSecurityException) {
                        null
                    }
                    if (continuation.isActive) continuation.resume(signed)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (continuation.isActive) continuation.resume(null)
                }
            }
            val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), callback)
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle(TITLE)
                .setSubtitle(SUBTITLE)
                .setDescription(DESCRIPTION)
                .setAllowedAuthenticators(BiometricApprovalGate.AUTHENTICATORS)
                .setConfirmationRequired(true)
                .build()
            continuation.invokeOnCancellation { prompt.cancelAuthentication() }
            prompt.authenticate(info, BiometricPrompt.CryptoObject(signature))
        }

    companion object {
        const val DEFAULT_ALIAS = "ahp-android-client.nexus-decision-key.v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val CURVE = "secp256r1"
        private const val SIGNATURE_ALGORITHM = "SHA256withECDSA"
        private const val TITLE = "Confirm your decision"
        private const val SUBTITLE = "Nexus approval"
        private const val DESCRIPTION = "Your fingerprint, face or screen lock signs the decision on screen. Nothing is signed if you cancel."

        /** Android 11 is the first version where a key can be tied to strong biometrics or the screen lock together, as for [BiometricApprovalGate]. */
        fun isSupported(sdk: Int): Boolean = BiometricApprovalGate.isSupported(sdk)
    }
}
