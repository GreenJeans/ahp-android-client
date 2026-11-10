package dev.ahpclient.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ahpclient.clienttools.DecisionInbox
import dev.ahpclient.clienttools.PhoneTools
import dev.ahpclient.phone.DecisionDraft
import dev.ahpclient.phone.GateAction
import dev.ahpclient.phone.GateRow
import dev.ahpclient.phone.PhoneDecisionRequest
import dev.ahpclient.phone.RowDecision

/*
 * The screen for a Nexus approval that waits on the phone (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5.1 step 3).
 * Everything on it was written by an agent or a gate, so it is shown as plain text and nothing in it is a link, a button or markup. The person
 * decides each row (apply, skip, or edit with a note) and submits; the fingerprint, face or screen-lock check comes after, when the decision is signed.
 */

/** Shows the gate waiting in [inbox], if any, over whatever the app is showing. Answers go back to the inbox, which checks they are for the gate on screen. */
@Composable
fun DecisionCardHost(inbox: DecisionInbox) {
    val pending by inbox.pending.collectAsStateWithLifecycle()
    pending?.let { request ->
        key(request.gateId) {
            DecisionCard(
                request = request,
                onSubmit = { choices -> inbox.submit(request.gateId, choices) },
                onDismiss = { inbox.dismiss(request.gateId) },
            )
        }
    }
}

/** From this size of text up, the rows' choices and the buttons are stacked instead of side by side, so each keeps its words whole. */
private const val LARGE_TEXT = 1.3f

/**
 * One gate, full screen. [onSubmit] gets one decision per row, in the gate's order, and is offered only once every row is decided and every edit
 * has a note. [onDismiss] leaves the gate undecided. Back dismisses. What the person has chosen so far survives a rotation.
 */
@Composable
fun DecisionCard(
    request: PhoneDecisionRequest,
    onSubmit: (List<RowDecision>) -> Unit,
    onDismiss: () -> Unit,
) {
    // Kept above the dialog, in the activity's own saved state, so a rotation or a change of text size does not lose what was chosen.
    var draft by rememberSaveable(
        request.gateId,
        stateSaver = listSaver<DecisionDraft, String>(save = { it.toSaved() }, restore = { DecisionDraft.restore(request.rows, it) }),
    ) { mutableStateOf(DecisionDraft.of(request.rows)) }
    val stacked = LocalDensity.current.fontScale > LARGE_TEXT

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxSize().testTag("decision_card"),
            color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
        ) {
            Column(Modifier.fillMaxSize().imePadding()) {
                Column(
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        request.title,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.semantics { heading() }.testTag("decision_title"),
                    )
                    Text(
                        "Nexus approval · " + if (request.rows.size == 1) "1 item" else "${request.rows.size} items",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("decision_count"),
                    )
                }
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).testTag("decision_rows"),
                    verticalArrangement = Arrangement.spacedBy(Design.Gap),
                ) {
                    request.rows.forEachIndexed { index, row ->
                        key(row.id) {
                            DecisionRow(
                                index = index,
                                count = request.rows.size,
                                row = row,
                                action = draft.action(row.id),
                                note = draft.note(row.id),
                                stacked = stacked,
                                onAction = { draft = draft.choose(row.id, it) },
                                onNote = { draft = draft.withNote(row.id, it) },
                            )
                        }
                    }
                    Text(
                        "Dismiss leaves the approval undecided; Nexus then asks in the chat.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 12.dp).testTag("decision_dismiss_hint"),
                    )
                }
                DecisionBar(
                    remaining = draft.remaining,
                    count = request.rows.size,
                    stacked = stacked,
                    onSubmit = { draft.decisions()?.let(onSubmit) },
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun DecisionRow(
    index: Int,
    count: Int,
    row: GateRow,
    action: GateAction?,
    note: String,
    stacked: Boolean,
    onAction: (GateAction) -> Unit,
    onNote: (String) -> Unit,
) {
    // The limits are the gate store's own, so a row it accepted is shown whole. Control characters and the ones that reorder text are taken out.
    val summary = remember(row.summary) { PhoneTools.plain(row.summary, TEXT_MAX, keepNewlines = false) }
    val detail = remember(row.detail) { row.detail?.let { PhoneTools.plain(it, TEXT_MAX, keepNewlines = true) }.orEmpty() }
    val source = remember(row.source) { row.source?.let { PhoneTools.plain(it, SOURCE_MAX, keepNewlines = false) }.orEmpty() }
    val number = index + 1
    TileCard(shape = connectedShape(index, count), modifier = Modifier.testTag("decision_row_${row.id}")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.semantics(mergeDescendants = true) {}.testTag("decision_text_${row.id}"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Item $number of $count", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(summary, style = MaterialTheme.typography.bodyLarge)
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (source.isNotEmpty()) Text("Source: $source", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val choice: @Composable (GateAction, String, Modifier) -> Unit = { which, label, modifier ->
                FilterChip(
                    selected = action == which,
                    onClick = { onAction(which) },
                    label = { Text(label) },
                    modifier = modifier
                        .heightIn(min = 48.dp)
                        // Each chip says which item it is for: every row has the same three.
                        .semantics { contentDescription = "$label item $number" }
                        .testTag("decision_${row.id}_${which.wire}"),
                )
            }
            if (stacked) {
                Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    choice(GateAction.APPLY, "Apply", Modifier.fillMaxWidth())
                    choice(GateAction.SKIP, "Skip", Modifier.fillMaxWidth())
                    choice(GateAction.EDIT, "Edit", Modifier.fillMaxWidth())
                }
            } else {
                Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    choice(GateAction.APPLY, "Apply", Modifier.weight(1f))
                    choice(GateAction.SKIP, "Skip", Modifier.weight(1f))
                    choice(GateAction.EDIT, "Edit", Modifier.weight(1f))
                }
            }
            if (action == GateAction.EDIT) {
                OutlinedTextField(
                    value = note,
                    onValueChange = onNote,
                    label = { Text("What should change? (item $number)") },
                    supportingText = { Text(if (note.isBlank()) "An edit needs a note." else "${note.length} of ${DecisionDraft.MAX_NOTE}") },
                    isError = note.isBlank(),
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth().testTag("decision_${row.id}_note"),
                )
            }
        }
    }
}

@Composable
private fun DecisionBar(remaining: Int, count: Int, stacked: Boolean, onSubmit: () -> Unit, onDismiss: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                when {
                    remaining == 0 -> "Every item is decided. Submitting asks for your fingerprint, face or screen lock."
                    remaining == count -> "Choose what to do with each item."
                    else -> "${count - remaining} of $count decided."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("decision_status"),
            )
            val submit: @Composable (Modifier) -> Unit = { modifier ->
                Button(onClick = onSubmit, enabled = remaining == 0, modifier = modifier.heightIn(min = 48.dp).testTag("decision_submit")) { Text("Submit") }
            }
            val dismiss: @Composable (Modifier) -> Unit = { modifier ->
                OutlinedButton(onClick = onDismiss, modifier = modifier.heightIn(min = 48.dp).testTag("decision_dismiss")) { Text("Dismiss") }
            }
            if (stacked) {
                submit(Modifier.fillMaxWidth())
                dismiss(Modifier.fillMaxWidth())
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    dismiss(Modifier.weight(1f))
                    submit(Modifier.weight(1f))
                }
            }
        }
    }
}

/** The longest summary or detail, and source, the gate store accepts. */
private const val TEXT_MAX = 2000
private const val SOURCE_MAX = 64
