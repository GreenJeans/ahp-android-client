package dev.ahpclient.push

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.UIKit.UIApplication
import platform.UIKit.registerForRemoteNotifications
import platform.UIKit.unregisterForRemoteNotifications

/**
 * The phone's APNs device token, as the relay takes it (lowercase hex). Nothing registers with APNs until a host with Notifications on asks for
 * the token (as Android keeps Firebase from making one until then): [current] asks UIKit to register and waits for `AppDelegate` to pass the
 * answer to [received] or [failed]. The token is kept in memory only; UIKit hands it again at every registration.
 */
class IosPushTokens(private val waitMs: Long = 20_000) : PushTokens {
    private sealed interface State {
        data object Unknown : State
        data object Asking : State
        data class Token(val hex: String) : State
        data object Failed : State
    }

    private val state = MutableStateFlow<State>(State.Unknown)

    override suspend fun current(): String? {
        (state.value as? State.Token)?.let { return it.hex }
        state.value = State.Asking
        withContext(Dispatchers.Main) { UIApplication.sharedApplication.registerForRemoteNotifications() }
        val answer = withTimeoutOrNull(waitMs) { state.first { it != State.Asking } }
        return (answer as? State.Token)?.hex
    }

    /** Whether this phone can get a token: false only once APNs registration failed (until it is tried again). */
    fun available(): Boolean = state.value != State.Failed

    /**
     * APNs gave [hex] (from `application(_:didRegisterForRemoteNotificationsWithDeviceToken:)`). @return true when it replaces a different
     * token this run already had: the live hosts with Notifications on should register it now.
     */
    fun received(hex: String): Boolean {
        if (!isToken(hex)) return false
        val before = state.value
        state.value = State.Token(hex)
        return before is State.Token && before.hex != hex
    }

    /** APNs registration failed (`didFailToRegisterForRemoteNotificationsWithError`): no push service on this phone for now. */
    fun failed() {
        if (state.value !is State.Token) state.value = State.Failed
    }

    /**
     * Stops delivery to this phone: the last host's Notifications went off, or Pro lapsed. UIKit unregisters from APNs (a registration a host
     * still holds then reaches nothing here); the next [current] registers again.
     */
    suspend fun delete() {
        state.value = State.Unknown
        withContext(Dispatchers.Main) { UIApplication.sharedApplication.unregisterForRemoteNotifications() }
    }

    companion object {
        /** An APNs device token in hex: 32 octets today, up to 100 allowed by Apple. */
        private val TOKEN = Regex("^[0-9a-f]{64,200}$")

        fun isToken(hex: String): Boolean = TOKEN.matches(hex)
    }
}
