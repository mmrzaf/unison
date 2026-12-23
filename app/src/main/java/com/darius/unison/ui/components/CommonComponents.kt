package com.darius.unison.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.darius.unison.model.RepeatMode
import java.util.Locale

private val SAFE_FILE_NAME_CHARS = Regex("[^\\p{L}\\p{M}\\p{N}\u200C._-]+")

@Composable
internal fun OperationBanner(
    progress: ImportProgress?,
    onCancel: (() -> Unit)?,
    windowInsets: WindowInsets,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 2.dp,
    ) {
        Column(
            Modifier.fillMaxWidth()
                .windowInsetsPadding(windowInsets)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    progress?.let {
                        if (it.total > 0) "${it.headline} · ${it.completed} of ${it.total}"
                        else it.headline
                    } ?: "Working…",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).wrapContentWidth(Alignment.Start),
                )
                if (onCancel != null) {
                    TextButton(
                        onClick = onCancel,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text("Cancel")
                    }
                }
            }
            if (progress?.total != null && progress.total > 0) {
                LinearProgressIndicator(
                    progress = { progress.fraction.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
internal fun StorageLine(label: String, bytes: Long) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f))
        Text(formatBytes(bytes), fontWeight = FontWeight.Medium)
    }
}

@Composable
internal fun EmptyState(
    title: String,
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 44.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ) {
            Icon(icon, null, Modifier.padding(14.dp).size(32.dp))
        }
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp),
        )
        Text(
            text,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 340.dp),
        )
        if (actionLabel != null) {
            Button(onClick = onAction, modifier = Modifier.padding(top = 6.dp)) {
                Text(actionLabel)
            }
        }
    }
}

internal fun RepeatMode.next(): RepeatMode =
    when (this) {
        RepeatMode.OFF -> RepeatMode.ALL
        RepeatMode.ALL -> RepeatMode.ONE
        RepeatMode.ONE -> RepeatMode.OFF
    }

/** The interface is English, so numbers keep Latin digits whatever the phone's language. */
internal fun formatDuration(ms: Long): String {
    if (ms <= 0) return "0:00"
    val total = ms / 1000
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(Locale.ROOT, hours, minutes, seconds)
    } else {
        "%d:%02d".format(Locale.ROOT, minutes, seconds)
    }
}

/** Track duration for lists; unknown duration is not a zero-length track. */
internal fun formatTrackDuration(ms: Long): String = if (ms <= 0L) "—:—" else formatDuration(ms)

internal fun formatBytes(bytes: Long): String =
    when {
        bytes >= 1_000_000_000 -> "%.1f GB".format(Locale.ROOT, bytes / 1_000_000_000.0)
        bytes >= 1_000_000 -> "%.1f MB".format(Locale.ROOT, bytes / 1_000_000.0)
        bytes >= 1_000 -> "%.1f KB".format(Locale.ROOT, bytes / 1_000.0)
        else -> "$bytes B"
    }

/**
 * The first [maxLength] digits typed, as ASCII. Keyboards in other scripts emit their own digits,
 * which a room code or a number must accept as the same value.
 */
internal fun String.asciiDigits(maxLength: Int): String =
    mapNotNull(Char::digitToIntOrNull).take(maxLength).joinToString("")

/** Keeps letters and digits of every script; only separators and punctuation collapse. */
internal fun String.safeFileName(fallback: String): String =
    lowercase(Locale.ROOT).replace(SAFE_FILE_NAME_CHARS, "-").trim('-', '.').ifBlank { fallback }

internal val M3U_TYPES =
    arrayOf(
        "audio/x-mpegurl",
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "text/plain",
    )
