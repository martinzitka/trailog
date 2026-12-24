package io.github.martinzitka.trailog.ui.account

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.martinzitka.trailog.R
import io.github.martinzitka.trailog.core.model.ActivityType
import io.github.martinzitka.trailog.data.ConflictedActivity
import io.github.martinzitka.trailog.ui.format.LocalFormatter
import io.github.martinzitka.trailog.ui.format.label

/**
 * The sync status on the Server account screen (ADR 0034): when the last sync finished, how many
 * activities are waiting to upload, why the last run stopped if it did, the activities in
 * conflict, and "Sync now". Times go through the app's one formatter.
 */
@Composable
fun SyncStatusSection(viewModel: SyncStatusViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SyncStatusSection(state, onSyncNow = viewModel::syncNow, modifier = modifier)
}

@Composable
fun SyncStatusSection(state: SyncStatusUiState, onSyncNow: () -> Unit, modifier: Modifier = Modifier) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.sync_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            when (state) {
                SyncStatusUiState.Loading -> Busy(stringResource(R.string.sync_loading))
                is SyncStatusUiState.Ready -> Ready(state, onSyncNow)
            }
        }
    }
}

@Composable
private fun Ready(state: SyncStatusUiState.Ready, onSyncNow: () -> Unit) {
    val o = state.overview
    val format = LocalFormatter.current

    Line(
        o.lastSuccessAt?.let { stringResource(R.string.sync_last_success, format.dateTime(it)) }
            ?: stringResource(R.string.sync_never),
    )
    Line(
        if (o.pendingUploads == 0) {
            stringResource(R.string.sync_nothing_pending)
        } else {
            pluralStringResource(R.plurals.sync_pending, o.pendingUploads, o.pendingUploads)
        },
    )
    if (o.failed > 0) Line(pluralStringResource(R.plurals.sync_failed, o.failed, o.failed))
    o.lastError?.let { code ->
        Text(
            text(syncRunErrorMessage(code)),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }

    when {
        o.running -> Busy(stringResource(R.string.sync_running))
        state.requested -> Busy(stringResource(R.string.sync_requested))
    }
    Button(
        onClick = onSyncNow,
        enabled = !o.running && !state.requested,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) {
        Icon(Icons.Filled.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
        Text(stringResource(R.string.sync_now), modifier = Modifier.padding(start = 8.dp))
    }

    if (o.conflicts.isNotEmpty()) Conflicts(o.conflicts)
}

@Composable
private fun Conflicts(conflicts: List<ConflictedActivity>) {
    val format = LocalFormatter.current
    HorizontalDivider()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(
            Icons.Filled.Warning,
            contentDescription = stringResource(R.string.sync_conflicts_icon),
            tint = MaterialTheme.colorScheme.error,
        )
        Text(
            pluralStringResource(R.plurals.sync_conflicts_title, conflicts.size, conflicts.size),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    Line(stringResource(R.string.sync_conflicts_body))
    for (conflict in conflicts) {
        val typeLabel = ActivityType.entries.firstOrNull { it.name == conflict.type }?.label() ?: conflict.type
        Column(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalArrangement = Arrangement.Center) {
            Text(
                stringResource(
                    R.string.sync_conflict_item,
                    conflict.name.ifBlank { typeLabel },
                    format.dateTime(conflict.startTime),
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text(syncConflictMessage(conflict.errorCode)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Busy(label: String) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(24.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Line(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun text(message: Message): String =
    if (message.arg != null) stringResource(message.res, message.arg) else stringResource(message.res)
