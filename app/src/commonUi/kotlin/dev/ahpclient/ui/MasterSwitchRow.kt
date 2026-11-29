package dev.ahpclient.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ahpclient.app.HostRef
import dev.ahpclient.app.transport
import dev.ahpclient.state.HostSession
import dev.ahpclient.state.MasterSwitch
import dev.ahpclient.state.MasterSwitchMessages
import dev.ahpclient.state.MasterSwitchView
import dev.ahpclient.state.RootWriteResult
import kotlinx.coroutines.launch

/** The master switch's live view for [host], from its own [session]: hidden, or what the host holds and whether it can be flipped. */
@Composable
internal fun rememberMasterSwitch(host: HostRef, session: HostSession): MasterSwitchView {
    val automations by session.automations.collectAsStateWithLifecycle()
    val root by session.root.root.collectAsStateWithLifecycle()
    val canManage by session.canManage.collectAsStateWithLifecycle()
    val pending by session.rootConfig.pending.collectAsStateWithLifecycle()
    return remember(automations, root, canManage, pending, host) {
        MasterSwitch.view(automations, root, host.transport, canManage, pending)
    }
}

/**
 * The automations master switch for one connected [host], in its card on the hosts sheet. Nothing at all when the host does not offer
 * it (the three-part gate). A flip is asked about first, naming the host, and [onSet] is bound to that host. The switch shows only what
 * the host holds, so it moves when the host's echo or a fresh snapshot says so, and a rejection or timeout is said under it.
 */
@Composable
internal fun MasterSwitchRow(host: HostRef, session: HostSession, onSet: suspend (Boolean) -> RootWriteResult) {
    val view = rememberMasterSwitch(host, session)
    MasterSwitchControl(host.name, view, onSet)
}

/** [MasterSwitchRow] without the session, for a [view] already worked out. */
@Composable
internal fun MasterSwitchControl(hostName: String, view: MasterSwitchView, onSet: suspend (Boolean) -> RootWriteResult) {
    val shown = view as? MasterSwitchView.Shown ?: return
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf<Boolean?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val reason = MasterSwitchMessages.reason(shown.block)
    // A confirm asked while the switch could be used is dropped the moment it no longer can (tier lost, connection gone, relay).
    LaunchedEffect(shown.writable) { if (!shown.writable) confirm = null }
    val state = if (shown.on) "On" else "Off"
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp).testTag("master_switch")) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(value = shown.on, enabled = shown.writable, role = Role.Switch, onValueChange = { notice = null; confirm = it })
                .semantics(mergeDescendants = true) {
                    contentDescription = "Automations on this host"
                    stateDescription = listOfNotNull(state, reason).joinToString(". ")
                },
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Automations on this host", style = MaterialTheme.typography.bodyMedium)
                Text(
                    reason ?: state,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("master_switch_status"),
                )
            }
            Switch(checked = shown.on, onCheckedChange = null, enabled = shown.writable, modifier = Modifier.testTag("master_switch_toggle"))
        }
        notice?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("master_switch_notice")) }
    }
    confirm?.let { enabled ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            modifier = Modifier.testTag("master_switch_confirm_dialog"),
            title = { Text(if (enabled) "Turn on automations on $hostName?" else "Turn off automations on $hostName?") },
            text = {
                Text(
                    if (enabled) {
                        "This is for the whole host, not one automation. Automations on $hostName that are switched on will run on their schedules again, and can be run by hand."
                    } else {
                        "This is for the whole host, not one automation. No automation on $hostName will run on its schedule or by hand until this is turned back on. Runs already going will finish; they are not stopped."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    scope.launch { notice = MasterSwitchMessages.describe(onSet(enabled)) }
                }, modifier = Modifier.testTag("master_switch_confirm")) { Text(if (enabled) "Turn on" else "Turn off") }
            },
            dismissButton = {
                TextButton(onClick = { confirm = null }, modifier = Modifier.testTag("master_switch_keep")) { Text(if (shown.on) "Keep on" else "Keep off") }
            },
        )
    }
}
