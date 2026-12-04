package dev.ahpclient.push

import android.content.Context
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout

/**
 * The phone's FCM token. A phone without Google Play services (a `github`-flavor install on a de-Googled phone, say) has none: [current] is
 * null there, and Settings points to background monitoring instead.
 */
class FcmPushTokens(private val context: Context) : PushTokens {
    /** Whether this phone has a working Google Play services, which FCM needs. */
    fun available(): Boolean = try {
        GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    } catch (_: RuntimeException) {
        false
    }

    /** @throws java.io.IOException when there is a push service but it did not give a token in time. */
    override suspend fun current(): String? {
        if (!available()) return null
        return try {
            withTimeout(TOKEN_TIMEOUT_MS) { FirebaseMessaging.getInstance().token.await() }
        } catch (e: TimeoutCancellationException) {
            // Our own time limit: a push service that did not answer, reported as a failure to try again.
            throw java.io.IOException("No push token yet", e)
        } catch (e: CancellationException) {
            // The caller was cancelled (the connection ended, the switch turned off): that is not a failure, and must propagate.
            throw e
        } catch (e: Exception) {
            throw java.io.IOException("No push token yet", e)
        }
    }

    /**
     * Deletes this phone's FCM token, for when no host has Notifications on any more, or Pro lapsed: the relay's endpoint for it then dies at FCM, so a host
     * that still holds a registration (it was offline when it was taken back) reaches nothing. A later turn-on makes a new token. Best effort.
     */
    suspend fun deleteToken() {
        if (!available()) return
        try {
            withTimeout(TOKEN_TIMEOUT_MS) { FirebaseMessaging.getInstance().deleteToken().await() }
        } catch (_: TimeoutCancellationException) {
            // Not deleted in time; the delivery side still drops what no key opens.
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best effort, as above.
        }
    }

    private companion object {
        const val TOKEN_TIMEOUT_MS = 15_000L
    }
}
