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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.ahpclient.push.PushCoordinator
import dev.ahpclient.push.PushToggleView

/**
 * What a platform with push hands the shared screens: the coordinator, whether the phone has a push service, and how to turn Notifications
 * on or off for a host (which may ask for nothing else first: the switch is disabled while notifications are blocked), and the words that name the
 * platform's push service. Null where push is not offered, and then no Notifications switch is shown.
 */
class PushSettingsUi(
    val coordinator: PushCoordinator,
    val pushServiceAvailable: () -> Boolean,
    val onChange: (hostId: String, on: Boolean, done: (Boolean) -> Unit) -> Unit,
    val words: dev.ahpclient.push.PushToggle.Words = dev.ahpclient.push.PushToggle.ANDROID,
    /** Whether notifications are allowed, where the platform reads it for push alone (iOS); null: the screen's own `notificationsAllowed`. */
    val notificationsAllowed: Boolean? = null,
)

/**
 * The Notifications switch for the connected host: its own consent, not a tier. Shown disabled with the reason when it cannot be turned on,
 * never hidden. While it is on, [lastPush] says when a push last arrived, so a dead path shows. When the host refuses this app's relay the line an operator needs is shown, with a button to copy it.
 */
@Composable
internal fun PushToggle(view: PushToggleView, onChange: (Boolean) -> Unit, onCopy: (String) -> Unit, lastPush: String? = null) {
    Column(modifier = Modifier.fillMaxWidth().testTag("push_section")) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(value = view.checked, enabled = view.enabled, role = Role.Switch, onValueChange = onChange)
                .testTag("push_toggle"),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Notifications from this host", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Switch(checked = view.checked, onCheckedChange = null, enabled = view.enabled)
        }
        Text(
            view.hint,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("push_hint"),
        )
        if (view.checked && lastPush != null) {
            Text(
                lastPush,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 4.dp).testTag("push_last_arrived"),
            )
        }
        view.status?.let { line ->
            Text(
                line,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 4.dp).testTag("push_status"),
            )
        }
        view.copyable?.let { snippet ->
            Text(snippet, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp).testTag("push_snippet"))
            TextButton(onClick = { onCopy(snippet) }, modifier = Modifier.testTag("push_copy")) { Text("Copy") }
        }
    }
}
