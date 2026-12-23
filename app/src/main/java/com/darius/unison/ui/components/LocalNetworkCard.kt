package com.darius.unison.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.darius.unison.model.HotspotInfo

/**
 * Android generates the name and password of the hosted network, so this is the only place another
 * phone can learn how to join it.
 */
@Composable
internal fun LocalNetworkCard(
    hotspot: HotspotInfo,
    modifier: Modifier = Modifier,
    onStop: (() -> Unit)? = null,
) {
    Card(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                Icons.Default.WifiTethering,
                null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Local connection active", fontWeight = FontWeight.SemiBold)
                Text(
                    "Other phones join this Wi-Fi first, then the room.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SelectionContainer {
                    Column(Modifier.padding(top = 4.dp)) {
                        Text(
                            "Network: ${hotspot.ssid}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        hotspot.passphrase?.let {
                            Text("Password: $it", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            if (onStop != null) TextButton(onClick = onStop) { Text("Stop") }
        }
    }
}
