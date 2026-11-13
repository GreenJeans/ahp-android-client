package dev.ahpclient.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.ahpclient.clienttools.PhoneSessionChoice
import dev.ahpclient.clienttools.PhoneToolsController
import dev.ahpclient.clienttools.Presence
import dev.ahpclient.phone.DeviceKeyStatus

/*
 * The "Phone tools" tile of Settings (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 6.2 and M14): the switch that lets agents use this
 * phone's tools, where the person says they are, the decision key they pair, and which sessions the tools are offered to. Everything here stays out of
 * sight on a phone given no [PhoneToolsSettings].
 */

/** What the tile shows and does. Built by the screen that owns the state. */
class PhoneToolsSettings(
    /** The saved switch for the connected host. */
    val allowed: Boolean,
    val onAllowedChange: (Boolean) -> Unit,
    /** False on a phone that cannot tie the device check to a key (Android before 11). */
    val supported: Boolean,
    /** "Act for me" is on: the phone's tools are offered only on top of it. */
    val actingAllowed: Boolean,
    /** False when notifications are blocked for the app: messages and approvals would then not alert the person. */
    val notificationsAllowed: Boolean,
    val presence: Presence,
    val onPresenceChange: (Presence) -> Unit,
    /** The sessions of the connected host that can be picked. */
    val sessions: List<PhoneSessionChoice>,
    val picked: Set<String>,
    val onPick: (sessionUri: String, on: Boolean) -> Unit,
    /** Null until the key store has been read. */
    val pairing: PhoneToolsController.PairingView?,
    val onMakeKey: () -> Unit,
    val onCopyKey: (String) -> Unit,
    val onShareKey: (String) -> Unit,
    /** True while the list of sessions is only what was saved last time, until the host sends its own: none is offered to pick from it. */
    val listUpdating: Boolean = false,
)

/**
 * The switch, and under it, once it is on: presence, the decision key, and one switch per session. Off until turned on; turning it on is a decision
 * made in a dialog that says what it allows, and turning it off needs no question. It needs "Act for me" (and Pro), because the approvals it brings
 * are a kind of acting for the person.
 */
@Composable
fun PhoneToolsSection(settings: PhoneToolsSettings, modifier: Modifier = Modifier, proUnlocked: Boolean = true) {
    var asking by rememberSaveable { mutableStateOf(false) }
    val enabled = settings.supported && proUnlocked && settings.actingAllowed
    Column(modifier = modifier.fillMaxWidth().testTag("phone_tools_section")) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(
                    value = settings.allowed,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = { on -> if (on) asking = true else settings.onAllowedChange(false) },
                )
                .testTag("phone_tools_toggle"),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Phone tools", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Switch(checked = settings.allowed, onCheckedChange = null, enabled = enabled)
        }
        Text(
            when {
                !settings.supported -> "Needs Android 11+ for device-lock checks."
                !proUnlocked -> "Requires Pro."
                !settings.actingAllowed -> "Turn on \"Act for me\" first."
                settings.allowed -> "On: agents in the sessions you pick can use your phone's tools."
                else -> "Off: no agent can use your phone."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("phone_tools_hint"),
        )
        if (settings.allowed) {
            if (!settings.notificationsAllowed) {
                Text(
                    "Notifications are blocked in Android settings, so a message or an approval would not alert you.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 8.dp).testTag("phone_tools_notifications"),
                )
            }
            PresenceBlock(settings.presence, settings.onPresenceChange)
            PairingBlock(settings.pairing, settings.onMakeKey, settings.onCopyKey, settings.onShareKey)
            SessionsBlock(settings.sessions, settings.picked, settings.listUpdating, settings.onPick)
        }
    }
    if (asking && enabled) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("Offer your phone's tools?") },
            text = {
                Text(
                    "Lets agents in the sessions you pick send you a short notification (at most 5 in 10 minutes per session), read whether you said you are " +
                        "at your desk, away or not to be disturbed, and ask you to approve a Nexus gate on this phone with your fingerprint, face or screen lock. " +
                        "They also get a short note, which an agent can read, that you are on a phone and how to word replies for it. " +
                        "Nothing is offered to a session until you switch it on below. Agents cannot use your camera, microphone, location, contacts or files. " +
                        "Turning off \"Act for me\", turning this off, or signing out takes the tools back.",
                    modifier = Modifier.testTag("phone_tools_dialog_text"),
                )
            },
            confirmButton = { TextButton(onClick = { asking = false; settings.onAllowedChange(true) }, modifier = Modifier.testTag("phone_tools_confirm")) { Text("Turn on") } },
            dismissButton = { TextButton(onClick = { asking = false }, modifier = Modifier.testTag("phone_tools_cancel")) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PresenceBlock(presence: Presence, onChange: (Presence) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("phone_presence_section")) {
        Text("Where are you?", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.heightIn(min = 40.dp).padding(top = 8.dp))
        for ((which, label) in listOf(Presence.AT_DESK to "At my desk", Presence.AWAY to "Away", Presence.DO_NOT_DISTURB to "Do not disturb")) {
            ChoiceRow(label, selected = presence == which, tag = "phone_presence_${which.wire}", onSelect = { onChange(which) })
        }
        Text(
            "Agents you offer the phone's tools to can read this. It is only what you say here; nothing on the phone is detected.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("phone_presence_hint"),
        )
    }
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, tag: String, onSelect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .testTag(tag),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun PairingBlock(
    pairing: PhoneToolsController.PairingView?,
    onMakeKey: () -> Unit,
    onCopyKey: (String) -> Unit,
    onShareKey: (String) -> Unit,
) {
    var replacing by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("phone_pair_section"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 8.dp))
        Text("Decision key", style = MaterialTheme.typography.bodyLarge)
        when (pairing?.status) {
            null -> PairingLine("Checking the key…")
            DeviceKeyStatus.UNSUPPORTED -> PairingLine("Needs Android 11+ to sign approvals. This phone can still send messages and report where you are.")
            DeviceKeyStatus.MISSING -> {
                PairingLine("Not paired. Make a key on this phone, then pair it with your computer.")
                Button(onClick = onMakeKey, modifier = Modifier.heightIn(min = 48.dp).testTag("phone_pair_make")) { Text("Make decision key") }
            }
            DeviceKeyStatus.INVALIDATED -> {
                PairingLine("The key is gone: the screen lock was removed, or a fingerprint or face was added. Make a new key and pair it again.")
                Button(onClick = onMakeKey, modifier = Modifier.heightIn(min = 48.dp).testTag("phone_pair_make")) { Text("Make a new key") }
            }
            DeviceKeyStatus.READY -> {
                val info = pairing.info
                PairingLine("Ready. Approvals are signed with this key after your fingerprint, face or screen lock.")
                if (info != null) {
                    Text("Fingerprint", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SelectionContainer {
                        Text(info.fingerprint, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("phone_pair_fingerprint"))
                    }
                    Text("Key", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SelectionContainer {
                        Text(info.publicKeyBase64, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("phone_pair_key"))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onCopyKey(info.publicKeyBase64) }, modifier = Modifier.heightIn(min = 48.dp).testTag("phone_pair_copy")) { Text("Copy key") }
                        OutlinedButton(onClick = { onShareKey(info.publicKeyBase64) }, modifier = Modifier.heightIn(min = 48.dp).testTag("phone_pair_share")) { Text("Share key") }
                    }
                    PairingLine(
                        "On your computer, in the nexus repo, run: node tools/phone-pair.mjs add --key <the key>. " +
                            "It asks for the last 8 characters of the fingerprint above.",
                        tag = "phone_pair_steps",
                    )
                    TextButton(onClick = { replacing = true }, modifier = Modifier.heightIn(min = 48.dp).testTag("phone_pair_replace")) { Text("Make a new key") }
                }
            }
        }
        pairing?.error?.let { ErrorText(it, Modifier.testTag("phone_pair_error")) }
    }
    if (replacing) {
        AlertDialog(
            onDismissRequest = { replacing = false },
            title = { Text("Make a new key?") },
            text = {
                Text(
                    "Your computer will refuse approvals from this phone until you pair the new key with it.",
                    modifier = Modifier.testTag("phone_pair_replace_text"),
                )
            },
            confirmButton = { TextButton(onClick = { replacing = false; onMakeKey() }, modifier = Modifier.testTag("phone_pair_replace_confirm")) { Text("Make new key") } },
            dismissButton = { TextButton(onClick = { replacing = false }, modifier = Modifier.testTag("phone_pair_replace_cancel")) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PairingLine(text: String, tag: String = "phone_pair_status") {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag(tag))
}

@Composable
private fun SessionsBlock(sessions: List<PhoneSessionChoice>, picked: Set<String>, updating: Boolean, onPick: (String, Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("phone_sessions_section")) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 8.dp))
        Text("Offer the tools to these sessions", style = MaterialTheme.typography.bodyLarge)
        Text(
            "None is picked until you pick it. Your picks are forgotten when the app closes.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("phone_sessions_hint"),
        )
        Spacer(Modifier.height(4.dp))
        if (updating) {
            Text("Waiting for the host's own list of sessions…", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("phone_sessions_updating"))
        } else if (sessions.isEmpty()) {
            Text("This host lists no sessions yet.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("phone_sessions_empty"))
        }
        if (!updating) sessions.forEach { session ->
            val on = session.uri in picked
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .toggleable(value = on, role = Role.Switch, onValueChange = { onPick(session.uri, it) })
                    .testTag("phone_session_${session.uri}"),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                    Text(session.title, style = MaterialTheme.typography.bodyLarge)
                    session.project?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                Switch(checked = on, onCheckedChange = null)
            }
        }
    }
}
