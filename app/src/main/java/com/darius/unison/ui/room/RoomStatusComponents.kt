package com.darius.unison.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.darius.unison.R
import com.darius.unison.model.RoomIssue
import com.darius.unison.model.RoomIssueSeverity
import com.darius.unison.model.TransportCommandStatus

@Composable
internal fun PersistentRoomIssueCard(
    issue: RoomIssue,
    transportStatus: TransportCommandStatus?,
    onDismiss: () -> Unit,
    onRetryTransport: (() -> Unit)?,
    onChooseFiles: () -> Unit,
    onLeaveRoom: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val action =
        RoomPlaybackUiPolicy.issueAction(issue, transportStatus)?.takeUnless {
            when (it) {
                RoomPlaybackUiPolicy.IssueAction.RETRY_TRANSPORT,
                RoomPlaybackUiPolicy.IssueAction.RETRY_PREPARATION -> onRetryTransport == null
                RoomPlaybackUiPolicy.IssueAction.LEAVE_ROOM -> onLeaveRoom == null
                RoomPlaybackUiPolicy.IssueAction.CHOOSE_FILES -> false
            }
        }
    val presentation = RoomPlaybackUiPolicy.issuePresentation(issue)
    val icon =
        when (issue.severity) {
            RoomIssueSeverity.INFO -> Icons.Default.Info
            RoomIssueSeverity.WARNING -> Icons.Default.Warning
            RoomIssueSeverity.ERROR -> Icons.Default.ErrorOutline
        }
    val colors =
        when (issue.severity) {
            RoomIssueSeverity.INFO ->
                CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                )

            RoomIssueSeverity.WARNING ->
                CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                )

            RoomIssueSeverity.ERROR ->
                CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                )
        }

    Card(
        modifier = modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Assertive },
        colors = colors,
    ) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 14.dp, top = 10.dp, end = 4.dp, bottom = 8.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = presentation.title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(presentation.message, style = MaterialTheme.typography.bodyMedium)
                when (action) {
                    RoomPlaybackUiPolicy.IssueAction.RETRY_TRANSPORT,
                    RoomPlaybackUiPolicy.IssueAction.RETRY_PREPARATION ->
                        IssueActionButton(
                            label = stringResource(R.string.action_try_again),
                            icon = Icons.Default.Refresh,
                            onClick = { onRetryTransport?.invoke() },
                        )
                    RoomPlaybackUiPolicy.IssueAction.CHOOSE_FILES ->
                        IssueActionButton(
                            label = stringResource(R.string.action_choose_files),
                            icon = Icons.Default.FolderOpen,
                            onClick = onChooseFiles,
                        )
                    RoomPlaybackUiPolicy.IssueAction.LEAVE_ROOM ->
                        IssueActionButton(
                            label = stringResource(R.string.action_leave_room),
                            icon = Icons.AutoMirrored.Filled.ExitToApp,
                            onClick = { onLeaveRoom?.invoke() },
                        )
                    null -> Unit
                }
            }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Default.Close, stringResource(R.string.action_dismiss))
            }
        }
    }
}

@Composable
private fun IssueActionButton(label: String, icon: ImageVector, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        // The card carries the severity color; its action reads as part of the same message.
        colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current),
        contentPadding = PaddingValues(end = 12.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Text(label, modifier = Modifier.padding(start = 6.dp))
    }
}
