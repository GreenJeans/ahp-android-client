package dev.ahpclient.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.ahpclient.app.HostAlertText
import dev.ahpclient.push.PushToggleView

/**
 * What one host may tell this phone, on that host's own card: push, background monitoring, and alerts for every finished session. This is
 * the only place these are set; Settings › Notifications lists the hosts and leads here.
 */
@Composable
internal fun HostAlertControls(
    monitoring: Boolean,
    onMonitor: (Boolean) -> Unit,
    finishedAll: Boolean,
    onFinishedAll: (Boolean) -> Unit,
    notificationsAllowed: Boolean = true,
    proUnlocked: Boolean = true,
    /** Whether this is the host the app shows: with several connected, only that one is monitored, and the words say so. */
    shown: Boolean = true,
    /** Null where push is not offered, and then no push switch is shown. */
    push: PushToggleView? = null,
    /** When a push last arrived from this host; shown while its switch is on. */
    lastPush: String? = null,
    onPush: (Boolean) -> Unit = {},
    onCopyText: (String) -> Unit = {},
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp).testTag("host_alerts"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (push != null) PushToggle(push, onPush, onCopyText, lastPush = lastPush)
        MonitorToggle(monitoring, notificationsAllowed, onMonitor, proUnlocked = proUnlocked, shown = shown)
        FinishedAllToggle(finishedAll, heard = monitoring || push?.checked == true, onFinishedAll, proUnlocked = proUnlocked)
    }
}

/**
 * The background-monitoring switch. The whole row is the control, so the label and its state are read together and the
 * touch target is the full width. The words under it say what the current setting does, including when notifications
 * are blocked and the user would not be told.
 */
@Composable
internal fun MonitorToggle(enabled: Boolean, notificationsAllowed: Boolean, onChange: (Boolean) -> Unit, proUnlocked: Boolean = true, shown: Boolean = true) {
    Column(modifier = Modifier.fillMaxWidth().testTag("monitor_section")) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(value = enabled, enabled = proUnlocked, role = Role.Switch, onValueChange = onChange)
                .testTag("monitor_toggle"),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Monitor in background", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Switch(checked = enabled, onCheckedChange = null, enabled = proUnlocked)
        }
        Text(
            HostAlertText.monitor(enabled, notificationsAllowed, proUnlocked, shown),
            style = MaterialTheme.typography.bodyMedium,
            color = if (enabled && !notificationsAllowed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("monitor_hint"),
        )
    }
}

/**
 * Whether to be told when any session of the host finishes, not only the ones picked with the bell in a session's menu. The alerts come
 * from background monitoring or from the host's push, and the words under the switch say so when both are off ([heard] is false).
 */
@Composable
internal fun FinishedAllToggle(on: Boolean, heard: Boolean, onChange: (Boolean) -> Unit, proUnlocked: Boolean = true) {
    Column(modifier = Modifier.fillMaxWidth().testTag("finished_all_section")) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(value = on, enabled = proUnlocked, role = Role.Switch, onValueChange = onChange)
                .testTag("finished_all_toggle"),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Alert when any session finishes", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Switch(checked = on, onCheckedChange = null, enabled = proUnlocked)
        }
        Text(
            HostAlertText.finishedAll(on, heard, proUnlocked),
            style = MaterialTheme.typography.bodyMedium,
            color = if (on && !heard) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("finished_all_hint"),
        )
    }
}
