package dev.ahpclient

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.ComposeUIViewController
import dev.ahpclient.push.IosNotificationPermission
import dev.ahpclient.push.PushToggle
import dev.ahpclient.state.FinishedChoices
import dev.ahpclient.state.HostChoices
import dev.ahpclient.ui.AppRoot
import dev.ahpclient.ui.HostAlertsUi
import dev.ahpclient.ui.IosPlatformUiActions
import dev.ahpclient.ui.PushSettingsUi
import dev.ahpclient.ui.openInBrowserOnIos
import platform.UIKit.UIViewController

/**
 * Entry point called from Swift (`ContentView.swift`) to embed the full Compose Multiplatform UI in `UIViewController`.
 */
fun MainViewController(): UIViewController {
    val container = IosAppContainer.shared
    container.start()
    return ComposeUIViewController {
        val monitoring by container.monitor.choices.collectAsState(initial = HostChoices())
        val finished by container.monitor.finishedWatch.collectAsState(initial = FinishedChoices())
        var sessionRequests by remember { mutableIntStateOf(0) }
        val pushAllowed by IosNotificationPermission.allowed.collectAsState()

        DisposableEffect(Unit) {
            container.inForeground = true
            container.controller.setAppVisible(true)
            container.monitorService.onEnterForeground()
            onDispose {
                container.inForeground = false
                container.controller.setAppVisible(false)
                container.monitorService.onEnterBackground()
            }
        }

        AppRoot(
            controller = container.controller,
            ui = container.ui,
            onOpenGitHub = { url ->
                if (!openInBrowserOnIos(url)) {
                    IosPlatformUiActions.showToast("Could not open browser")
                }
            },
            onCopyCode = { code ->
                IosPlatformUiActions.copyToClipboard("GitHub verification code", code)
                IosPlatformUiActions.showToast("Code copied")
            },
            notificationsAllowed = true,
            hostAlerts = HostAlertsUi(
                monitoring = monitoring,
                finished = finished,
                onMonitor = container::setMonitoring,
                onFinishedAll = container::setWatchAll,
                onSession = container::setWatched,
            ),
            sessionRequests = sessionRequests,
            quickReplyProvider = container.quickReplyProvider,
            push = PushSettingsUi(
                coordinator = container.push,
                pushServiceAvailable = container::pushServiceAvailable,
                onChange = { hostId, on, done -> container.setPush(hostId, on, done) },
                words = PushToggle.IOS,
                notificationsAllowed = pushAllowed,
            ),
        )
    }
}
