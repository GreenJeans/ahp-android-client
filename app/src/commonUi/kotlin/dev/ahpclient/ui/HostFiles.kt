package dev.ahpclient.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/**
 * The system's own file screens, for the hosts file. Each platform provides `rememberHostFileDriver(export, onPicked, onProblem)`:
 * - `export` makes the file's text, or null when it cannot (its tokens could not be read). It is called only once the person has chosen
 *   where the file goes, so text holding tokens is never kept while a system screen is up.
 * - `onPicked` gets the text of the file the person picked; `onProblem` gets words for a file that could not be read or written.
 *
 * Leaving a system screen without choosing reports nothing. A platform with no file screens gives no driver, and Settings then shows
 * neither button.
 */
interface HostFileDriver {
    /** Asks where to save the file; null where the share sheet is the way to save one. */
    val save: (() -> Unit)?

    /** Hands the file to the system share sheet. */
    fun share()

    /** Asks for a hosts file to read. */
    fun pick()
}

/** "Export hosts" and "Import hosts". Exporting first says what the file holds; with nothing to export its button is off. */
@Composable
internal fun HostFileButtons(files: HostFileDriver, canExport: Boolean) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(top = Design.Gap), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { confirming = true }, enabled = canExport, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("export_hosts")) {
            Text("Export hosts")
        }
        OutlinedButton(onClick = files::pick, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("import_hosts")) {
            Text("Import hosts")
        }
    }
    if (!confirming) return
    val save = files.save
    AlertDialog(
        onDismissRequest = { confirming = false },
        modifier = Modifier.testTag("export_hosts_dialog"),
        title = { Text("Export hosts?") },
        text = {
            Text(
                "This file contains host tokens, and it is not encrypted. Treat it like a password file: anyone who has it can connect to " +
                    "these hosts.\n\nIt holds the hosts you added by address. GitHub accounts, their hosts, and permissions are not in it.",
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            Column {
                if (save != null) {
                    TextButton(onClick = { confirming = false; save() }, modifier = Modifier.heightIn(min = 48.dp).testTag("export_hosts_save")) { Text("Save to a file") }
                }
                TextButton(onClick = { confirming = false; files.share() }, modifier = Modifier.heightIn(min = 48.dp).testTag("export_hosts_share")) { Text("Share") }
            }
        },
        dismissButton = {
            TextButton(onClick = { confirming = false }, modifier = Modifier.heightIn(min = 48.dp).testTag("export_hosts_cancel")) { Text("Cancel") }
        },
    )
}

/** What an import, or a file that could not be read or written, came to. [message] may run to many lines. */
@Composable
internal fun HostFileResultDialog(message: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("host_file_result"),
        title = { Text("Hosts file") },
        text = { Text(message, modifier = Modifier.verticalScroll(rememberScrollState()).testTag("host_file_message")) },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp).testTag("host_file_ok")) { Text("OK") } },
    )
}
