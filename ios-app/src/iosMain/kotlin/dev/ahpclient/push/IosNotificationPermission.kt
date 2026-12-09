package dev.ahpclient.push

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import platform.UserNotifications.UNAuthorizationStatusDenied
import platform.UserNotifications.UNUserNotificationCenter

/**
 * Whether this app's notifications are blocked in iOS Settings: the Notifications switch is disabled while they are, as on Android while
 * POST_NOTIFICATIONS is denied. Not yet asked counts as allowed: turning Notifications on asks first.
 */
object IosNotificationPermission {
    private val _allowed = MutableStateFlow(true)
    val allowed: StateFlow<Boolean> = _allowed.asStateFlow()

    /** Reads the setting again (at start and whenever the app comes to the front: it may have been changed in Settings meanwhile). */
    fun refresh() {
        UNUserNotificationCenter.currentNotificationCenter().getNotificationSettingsWithCompletionHandler { settings ->
            if (settings != null) _allowed.value = settings.authorizationStatus != UNAuthorizationStatusDenied
        }
    }
}
