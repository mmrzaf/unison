package com.darius.unison.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QueueSelectionSheet(
    pending: PendingQueueSelection,
    onDismiss: () -> Unit,
    onConfirm: (QueueSelectionMode, Int?) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var mode by remember(pending.id) { mutableStateOf(QueueSelectionMode.ALL) }
    var countText by remember(pending.id) { mutableStateOf(pending.maxSelectable.toString()) }
    val count = countText.toIntOrNull()
    val countValid =
        mode == QueueSelectionMode.ALL || (count != null && count in 1..pending.maxSelectable)
    val fitsQueue = pending.totalCount <= pending.availableSlots
    val modeLabel: (QueueSelectionMode) -> String = { option ->
        when (option) {
            QueueSelectionMode.ALL -> if (fitsQueue) "All" else "As many as fit"
            QueueSelectionMode.FIRST_N -> "From the start"
            QueueSelectionMode.RANDOM_N -> "Random"
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SheetHeader(
                title = pending.title,
                subtitle = "Choose how many songs to add to the room queue.",
                onClose = onDismiss,
            )
            Text(
                "${pending.totalCount} ${if (pending.totalCount == 1) "song" else "songs"} available · " +
                    "room for ${pending.availableSlots} in the queue"
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QueueSelectionMode.entries.forEach { option ->
                    FilterChip(
                        selected = mode == option,
                        onClick = {
                            mode = option
                            if (option != QueueSelectionMode.ALL) {
                                countText = pending.maxSelectable.toString()
                            }
                        },
                        label = { Text(modeLabel(option)) },
                    )
                }
            }
            if (mode != QueueSelectionMode.ALL) {
                OutlinedTextField(
                    value = countText,
                    onValueChange = { value -> countText = value.asciiDigits(4) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Number of songs") },
                    supportingText = { Text("Choose 1 to ${pending.maxSelectable}") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Text(
                    when (mode) {
                        QueueSelectionMode.FIRST_N -> "Takes the first songs in source order."
                        QueueSelectionMode.RANDOM_N ->
                            "Picks songs across the whole source and adds them in shuffled order."
                        QueueSelectionMode.ALL -> ""
                    },
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (!fitsQueue) {
                Text(
                    "Only the first ${pending.availableSlots} songs fit in the remaining queue space.",
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("Cancel") }
                Button(
                    onClick = {
                        onConfirm(mode, if (mode == QueueSelectionMode.ALL) null else count)
                    },
                    enabled = countValid,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        when (mode) {
                            QueueSelectionMode.ALL ->
                                if (fitsQueue) "Add all" else "Add first ${pending.maxSelectable}"
                            QueueSelectionMode.FIRST_N -> "Add first ${count ?: ""}".trim()
                            QueueSelectionMode.RANDOM_N -> "Add random ${count ?: ""}".trim()
                        }
                    )
                }
            }
        }
    }
}
