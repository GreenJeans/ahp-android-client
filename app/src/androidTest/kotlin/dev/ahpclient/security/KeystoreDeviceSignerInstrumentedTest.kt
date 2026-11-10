package dev.ahpclient.security

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.biometric.BiometricManager
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ahpclient.MainActivity
import dev.ahpclient.phone.DecisionOutcome
import dev.ahpclient.phone.DeviceKeyException
import dev.ahpclient.phone.DeviceKeyStatus
import dev.ahpclient.phone.GateAction
import dev.ahpclient.phone.GateRow
import dev.ahpclient.phone.PhoneDecider
import dev.ahpclient.phone.PhoneDecision
import dev.ahpclient.phone.PhoneDecisionRequest
import dev.ahpclient.phone.RowDecision
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The phone's decision key on a real Android (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5.1 and M10). The
 * key's own properties and the refusals that need nobody at the keyboard run on any device with a screen lock from Android 11. The two
 * that need a person to type the PIN or press Back run only on a device that has a screen lock, and are driven from outside
 * (`adb shell input`) on an emulator; they are skipped everywhere else. The Keystore refuses to make a key that needs the device check
 * on a phone with no screen lock, which is the one case here that needs an unlocked-by-default device. Never run these on a phone that
 * holds a real sign-in: `tools/run-device-tests.ps1` refuses physical devices.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreDeviceSignerInstrumentedTest {
    private val alias = "test.nexus-decision-key.${UUID.randomUUID()}"
    private val screens = AttachedStack<FragmentActivity>()
    private val signer = KeystoreDeviceSigner(screens, alias)

    @After
    fun removeTheKey() = signer.destroyKey()

    private fun deviceIsSecure(): Boolean =
        ApplicationProvider.getApplicationContext<Context>().getSystemService(KeyguardManager::class.java).isDeviceSecure

    private fun needsAndroid11() = assumeTrue("needs Android 11 or later", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)

    private fun needsScreenLock() {
        needsAndroid11()
        assumeTrue("the Keystore makes a key that needs the device check only on a phone with a screen lock", deviceIsSecure())
    }

    private fun publicKey(spki: ByteArray) = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))

    private fun verifies(spki: ByteArray, message: ByteArray, signature: ByteArray): Boolean =
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey(spki))
            update(message)
            verify(signature)
        }

    private fun <T> withAttached(block: () -> T): T {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { screens.attach(it) }
            return block()
        }
    }

    // --- support and the lock -----------------------------------------------------------------------------------

    @Test
    fun theKeyOnlyExistsFromAndroid11() {
        assertFalse(KeystoreDeviceSigner.isSupported(26))
        assertFalse(KeystoreDeviceSigner.isSupported(29))
        assertTrue(KeystoreDeviceSigner.isSupported(30))
        assertTrue(KeystoreDeviceSigner.isSupported(36))
    }

    @Test
    fun beforeAndroid11NothingIsMadeAndNothingIsSigned() {
        assumeTrue("needs a device older than Android 11", Build.VERSION.SDK_INT < Build.VERSION_CODES.R)

        assertEquals(DeviceKeyStatus.UNSUPPORTED, signer.status())
        assertNull(signer.pairingInfo())
        assertNull(runBlocking { signer.sign(byteArrayOf(1)) })
        try {
            signer.createKey()
            throw AssertionError("a key was made before Android 11")
        } catch (_: IllegalStateException) {
            // Expected.
        }
    }

    @Test
    fun noKeyCanBeMadeOnAPhoneWithNoScreenLock() {
        needsAndroid11()
        assumeFalse("needs a device with no screen lock", deviceIsSecure())

        try {
            signer.createKey()
            throw AssertionError("a key that needs the device check was made on a phone with no screen lock")
        } catch (_: DeviceKeyException) {
            // Expected: the person is told to set a screen lock first.
        }
        assertEquals(DeviceKeyStatus.MISSING, signer.status())
    }

    // --- the key ------------------------------------------------------------------------------------------------

    @Test
    fun withNoKeyThereIsNothingToPairAndNothingToSign() {
        needsAndroid11()

        assertEquals(DeviceKeyStatus.MISSING, signer.status())
        assertNull(signer.pairingInfo())
        assertNull(runBlocking { signer.sign(byteArrayOf(1)) })
    }

    @Test
    fun theKeyIsAP256KeyThatNeedsTheDeviceCheckForEverySignature() {
        needsScreenLock()

        val spki = signer.createKey()
        val key = publicKey(spki) as ECPublicKey
        assertEquals("a P-256 curve has a 256-bit order", 256, key.params.order.bitLength())
        val info = signer.keyInfo()
        assertNotNull(info)
        assertEquals("signing only", KeyProperties.PURPOSE_SIGN, info!!.purposes)
        assertEquals(listOf(KeyProperties.DIGEST_SHA256), info.digests.toList())
        assertTrue("the Keystore itself asks for the check", info.isUserAuthenticationRequired)
        assertEquals("every signature, not once in a while", 0, info.userAuthenticationValidityDurationSeconds)
        assertEquals(KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL, info.userAuthenticationType)
        // Android binds the key to enrollment changes only when a strong biometric is enrolled to bind it to; on a PIN-only phone (an emulator) there is nothing to invalidate it.
        val hasStrongBiometric = BiometricManager.from(ApplicationProvider.getApplicationContext<Context>()).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
        if (hasStrongBiometric) assertTrue("a new fingerprint or face makes the key useless", info.isInvalidatedByBiometricEnrollment)
        assertEquals(DeviceKeyStatus.READY, signer.status())
        assertArrayEquals(spki, signer.publicKeySpki)
    }

    @Test
    fun theFingerprintTheScriptShowsIsTheOneThePhoneShows() {
        needsScreenLock()

        val spki = signer.createKey()
        val pairing = signer.pairingInfo()!!
        assertEquals(PhoneDecision.keyId(spki), pairing.keyId)
        assertEquals(PhoneDecision.fingerprint(pairing.keyId), pairing.fingerprint)
        assertTrue(pairing.fingerprint, Regex("^([0-9A-F]{4} ){7}[0-9A-F]{4}$").matches(pairing.fingerprint))
        assertArrayEquals("standard base64 of the SPKI, one line, as the script reads it", spki, Base64.decode(pairing.publicKeyBase64, Base64.DEFAULT))
        assertFalse(pairing.publicKeyBase64.contains('\n'))
    }

    @Test
    fun makingAKeyAgainReplacesTheOldOneAndDestroyingItLeavesNone() {
        needsScreenLock()

        val first = signer.createKey()
        val second = signer.createKey()
        assertFalse("the phone has to be paired again", first.contentEquals(second))
        assertArrayEquals(second, signer.publicKeySpki)

        signer.destroyKey()
        assertEquals(DeviceKeyStatus.MISSING, signer.status())
        assertNull(signer.pairingInfo())
    }

    // --- refusals that need nobody at the keyboard --------------------------------------------------------------

    @Test
    fun refusesWhenNoActivityIsAttached() {
        needsScreenLock()
        signer.createKey()

        assertNull(runBlocking { signer.sign(byteArrayOf(1)) })
    }

    @Test
    fun refusesOnceTheActivityIsDetached() {
        needsScreenLock()
        signer.createKey()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                screens.attach(it)
                screens.detach(it)
            }
            assertNull(runBlocking { signer.sign(byteArrayOf(1)) })
        }
    }

    // --- the ones that need someone to enter the screen lock, or press Back -------------------------------------

    @Test
    fun signsWhenTheScreenLockIsPassedAndTheSignatureVerifies() {
        needsScreenLock()
        val spki = signer.createKey()
        val message = "nexus-phone-decision/v1\ngate g-1\n".encodeToByteArray()

        val signature = withAttached { runBlocking { withTimeout(60_000) { signer.sign(message) } } }

        assertNotNull("the screen lock was passed, so there is a signature", signature)
        assertEquals("a DER ECDSA signature starts with a SEQUENCE", 0x30, signature!![0].toInt())
        assertTrue(verifies(spki, message, signature))
        assertFalse(verifies(spki, "nexus-phone-decision/v1\ngate g-2\n".encodeToByteArray(), signature))
    }

    @Test
    fun aWholeDecisionIsSignedForTheStoreAndVerifiesOverTheTextTheStoreRebuilds() {
        needsScreenLock()
        val spki = signer.createKey()
        val rows = listOf(GateRow("1", "Guard null user", source = "bot"), GateRow("2", "Rename helper", detail = "line one\nline two"))
        val challenge = "ab".repeat(32)
        val request = PhoneDecisionRequest("g-0123456789abcdef", "Cycle 1", rows, PhoneDecision.rowsHash(rows), challenge)
        val chosen = listOf(RowDecision("1", GateAction.APPLY), RowDecision("2", GateAction.EDIT, "use optional chaining"))

        val outcome = withAttached { runBlocking { withTimeout(60_000) { PhoneDecider(signer).decide(request, chosen) } } }

        val answer = (outcome as DecisionOutcome.Signed).answer
        assertEquals(PhoneDecision.keyId(spki), answer.keyId)
        val text = PhoneDecision.signedText(request.gateId, challenge, request.rowsHash, answer.decidedAt, chosen)
        assertTrue(verifies(spki, text.encodeToByteArray(), Base64.decode(answer.signature, Base64.DEFAULT)))
    }

    @Test
    fun signsNothingWhenThePromptIsCancelled() {
        needsScreenLock()
        signer.createKey()

        val signature = withAttached { runBlocking { withTimeout(60_000) { signer.sign(byteArrayOf(1, 2, 3)) } } }

        assertNull(signature)
    }
}
