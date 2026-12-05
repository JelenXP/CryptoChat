package com.jelenxp.cryptochat.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.jelenxp.cryptochat.R
import com.jelenxp.cryptochat.chat.MuteStore

private const val HOUR_MS = 3_600_000L

/**
 * Volby délky ztlumení. `durationMs == null` znamená [MuteStore.INDEFINITE]
 * („dokud to sám nezruším"). Sdílené mezi konverzací a detailem kontaktu.
 */
internal val MUTE_OPTIONS: List<Pair<Int, Long?>> = listOf(
    R.string.mute_1h to HOUR_MS,
    R.string.mute_8h to 8 * HOUR_MS,
    R.string.mute_24h to 24 * HOUR_MS,
    R.string.mute_1week to 7 * 24 * HOUR_MS,
    R.string.mute_indefinite to null
)

/**
 * Dialog výběru délky ztlumení. [onPick] dostane čas (epoch ms), do kterého se
 * má ztlumit (nebo [MuteStore.INDEFINITE]); volající ho předá [MuteStore.mute].
 * Čas se počítá až v okamžiku klepnutí, ne v kompozici.
 */
@Composable
fun MuteDurationDialog(onPick: (Long) -> Unit, onDismiss: () -> Unit) {
    MuteDialogContent(levelChoice = false, initialLevel = MuteStore.Level.EXCEPT_MENTIONS,
        onPick = { until, _ -> onPick(until) }, onDismiss = onDismiss)
}

/**
 * Varianta pro skupiny: nad délkou ještě volba, CO ztlumit ([MuteStore.Level]) -
 * vše, nebo vše kromě @zmínek a odpovědí na mé zprávy (výchozí).
 */
@Composable
fun GroupMuteDialog(
    initialLevel: MuteStore.Level,
    onPick: (until: Long, level: MuteStore.Level) -> Unit,
    onDismiss: () -> Unit,
) {
    MuteDialogContent(levelChoice = true, initialLevel = initialLevel, onPick = onPick, onDismiss = onDismiss)
}

@Composable
private fun MuteDialogContent(
    levelChoice: Boolean,
    initialLevel: MuteStore.Level,
    onPick: (Long, MuteStore.Level) -> Unit,
    onDismiss: () -> Unit,
) {
    var level by remember { mutableStateOf(initialLevel) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.mute_dialog_title)) },
        text = {
            Column {
                if (levelChoice) {
                    SectionLabel(R.string.mute_level_label)
                    Column(Modifier.selectableGroup()) {
                        MUTE_LEVEL_OPTIONS.forEach { (labelRes, option) ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .selectable(selected = level == option, role = Role.RadioButton) { level = option }
                                    .padding(vertical = 4.dp)
                            ) {
                                RadioButton(selected = level == option, onClick = null)
                                Text(
                                    stringResource(labelRes),
                                    style = MaterialTheme.typography.bodyLarge,
                                    modifier = Modifier.padding(start = 12.dp)
                                )
                            }
                        }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 12.dp))
                    SectionLabel(R.string.mute_duration_label)
                }
                MUTE_OPTIONS.forEach { (labelRes, durationMs) ->
                    Text(
                        text = stringResource(labelRes),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onPick(MuteStore.untilFor(System.currentTimeMillis(), durationMs), level)
                            }
                            .padding(vertical = 14.dp)
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.btn_cancel)) } }
    )
}

@Composable
private fun SectionLabel(res: Int) {
    Text(
        stringResource(res),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
    )
    Spacer(Modifier.height(4.dp))
}

/** Volby úrovně ztlumení skupiny, výchozí první. */
internal val MUTE_LEVEL_OPTIONS: List<Pair<Int, MuteStore.Level>> = listOf(
    R.string.mute_level_except_mentions to MuteStore.Level.EXCEPT_MENTIONS,
    R.string.mute_level_all to MuteStore.Level.ALL,
)
