package dev.ahpclient.ui.chat

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.ahpclient.app.WriteGate
import dev.ahpclient.app.WriteGatePointer

/**
 * The gate holding this chat's write controls back, or null when none is: set by the chat only while its connection is read-only and the
 * consent names why ([WriteGatePointer.shown]). Rows that leave a control out read it to say why in that control's place.
 */
internal val LocalWriteGate = compositionLocalOf<WriteGate?> { null }

/** One line, in place of a control the connection does not allow, naming the gate and where it opens. */
@Composable
internal fun WithheldPointer(gate: WriteGate, control: WriteGatePointer.Control, modifier: Modifier = Modifier) {
    Text(
        WriteGatePointer.text(gate, control),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.testTag("withheld_${control.name.lowercase()}"),
    )
}

/** Where the message box would be, the same width and at the same place, holding the line that says why it is not. */
@Composable
internal fun WithheldComposer(gate: WriteGate, modifier: Modifier = Modifier) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = modifier.fillMaxWidth()) {
        WithheldPointer(gate, WriteGatePointer.Control.SEND, Modifier.padding(horizontal = 16.dp, vertical = 14.dp))
    }
}
