package dev.ahpclient.push

import android.content.Context
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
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
        } catch (e: CancellationException) {
            throw java.io.IOException("No push token yet", e)
        } catch (e: Exception) {
            throw java.io.IOException("No push token yet", e)
        }
    }

    private companion object {
        const val TOKEN_TIMEOUT_MS = 15_000L
    }
}
