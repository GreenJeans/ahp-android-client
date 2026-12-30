package dev.ahpclient.ui

import dev.ahpclient.state.FinishedChoices
import dev.ahpclient.state.FinishedWatch
import dev.ahpclient.state.HostChoices

/**
 * What the screens need for "alert me when it finishes" on one host: the choice (every session, or those picked with the bell), whether
 * the phone hears of it at all ([heard]: background monitoring or the host's push is on), and how to pick a session.
 */
data class FinishedAlertsUi(
    val watch: FinishedWatch = FinishedWatch(),
    val heard: Boolean = false,
    val onSession: (resource: String, on: Boolean) -> Unit = { _, _ -> },
)

/** Each host's own monitoring and finished-alert switches, as the platform keeps them, and how to change them. */
data class HostAlertsUi(
    val monitoring: HostChoices = HostChoices(),
    val finished: FinishedChoices = FinishedChoices(),
    val onMonitor: (hostId: String, on: Boolean) -> Unit = { _, _ -> },
    val onFinishedAll: (hostId: String, on: Boolean) -> Unit = { _, _ -> },
    val onSession: (resource: String, on: Boolean) -> Unit = { _, _ -> },
) {
    /** The alerts of the host shown, or with none only the sessions picked. [pushOn] is the hosts whose push is on. */
    fun forHost(hostId: String?, pushOn: Set<String> = emptySet()): FinishedAlertsUi =
        if (hostId == null) FinishedAlertsUi(FinishedWatch(sessions = finished.sessions), false, onSession)
        else FinishedAlertsUi(finished.forHost(hostId), monitoring.isOn(hostId) || hostId in pushOn, onSession)
}
