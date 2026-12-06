package com.jelenxp.cryptochat.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.jelenxp.cryptochat.R
import com.jelenxp.cryptochat.chat.Group
import com.jelenxp.cryptochat.chat.GroupMemberNames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Volba „nikomu nepředávat — zrušit skupinu" v seznamu nástupců. */
private const val DISBAND = ""

/**
 * Potvrzení odchodu ze skupiny — sdílí ho seznam, chat i detail skupiny. Admin, který
 * ve skupině není sám ([GroupLeaveMode.ADMIN_HANDOVER]), si vybere nástupce, nebo
 * výslovně „nikdo — zrušit skupinu". [onConfirm] dostane memberId nástupce (null =
 * běžný odchod / zrušení).
 */
@Composable
fun GroupLeaveDialog(group: Group, onConfirm: (successorId: String?) -> Unit, onDismiss: () -> Unit) {
    val mode = groupLeaveMode(group)
    val title = stringResource(if (mode == GroupLeaveMode.DELETE_ENDED) R.string.group_delete else R.string.group_leave)
    if (mode != GroupLeaveMode.ADMIN_HANDOVER) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(title) },
            text = { Text(stringResource(groupLeaveConfirmText(group))) },
            confirmButton = {
                TextButton(onClick = { onConfirm(null) }) { Text(title, color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } }
        )
        return
    }

    val ctx = LocalContext.current
    // Jména čtou Keystore → mimo hlavní vlákno; do načtení roster jména.
    val names by produceState(initialValue = emptyMap<String, String>(), group.groupId, group.groupEpoch) {
        value = withContext(Dispatchers.IO) { runCatching { GroupMemberNames.resolvedNames(ctx, group) }.getOrDefault(emptyMap()) }
    }
    val candidates = groupSuccessorCandidates(group, names)
    var picked by remember(group.groupId) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(stringResource(R.string.group_leave_handover_text))
                Column(Modifier.padding(top = 8.dp).heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    for ((id, name) in candidates) {
                        ChoiceRow(name, picked == id) { picked = id }
                    }
                    ChoiceRow(stringResource(R.string.group_leave_disband_option), picked == DISBAND, danger = true) { picked = DISBAND }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = picked != null,
                onClick = { picked?.let { onConfirm(it.takeIf { id -> id != DISBAND }) } }
            ) {
                Text(
                    stringResource(if (picked == DISBAND) R.string.group_disband_btn else R.string.group_leave_handover_btn),
                    color = if (picked == DISBAND) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } }
    )
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, danger: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, onClick = onClick).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(label, color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
    }
}
