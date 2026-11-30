package app.butone.vpn.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.butone.vpn.BuildConfig
import app.butone.vpn.vpn.VerifiedServer
import app.butone.vpn.vpn.VpnState
import app.butone.vpn.vpn.VpnStatus
import java.text.Collator
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ServerPicker(status: VpnStatus, close: () -> Unit) {
    val directory by VpnState.directory.collectAsStateWithLifecycle()
    var byCountry by remember { mutableStateOf(false) }
    var country by remember { mutableStateOf<String?>(null) }
    var filterOpen by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val collator = remember { Collator.getInstance(Locale("ru")) }
    val countries = directory.servers.map { it.country }.distinct().sortedWith(collator)
    val rows = directory.servers.filter { country == null || country == it.country }
    val order = if (byCountry) {
        compareBy<VerifiedServer, String>(collator) { it.country }.thenBy { it.delayMs }
    } else compareBy { it.delayMs }

    AlertDialog(
        onDismissRequest = close,
        title = { Text("Проверенные серверы") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = { VpnState.chooseServer(VpnState.AUTO) },
                        modifier = Modifier.focusRequester(focus),
                    ) { Text(if (directory.manual) "Авто" else "Авто ✓") }
                    TextButton(onClick = { byCountry = !byCountry }) {
                        Text(if (byCountry) "По стране" else "По пингу")
                    }
                    Box {
                        TextButton(onClick = { filterOpen = true }) { Text(country ?: "Все страны") }
                        DropdownMenu(expanded = filterOpen, onDismissRequest = { filterOpen = false }) {
                            DropdownMenuItem(text = { Text("Все страны") }, onClick = {
                                country = null
                                filterOpen = false
                            })
                            countries.forEach { item ->
                                DropdownMenuItem(text = { Text(item) }, onClick = {
                                    country = item
                                    filterOpen = false
                                })
                            }
                        }
                    }
                }
                LaunchedEffect(Unit) { if (BuildConfig.IS_TV) focus.requestFocus() }
                directory.message?.let { Text(it) }
                if (rows.isEmpty()) {
                    Text(when {
                        status is VpnStatus.Disconnected || status is VpnStatus.Error -> "Включите VPN, чтобы проверить серверы."
                        country != null -> "В этой стране пока нет проверенных серверов."
                        else -> "Проверяем серверы в текущей сети…"
                    })
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 260.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(rows.sortedWith(order), key = { it.id }) { server ->
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { VpnState.chooseServer(server.id) },
                                enabled = directory.pendingId == null,
                            ) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Column(Modifier.weight(1f)) {
                                        Text(server.country + if (server.id == directory.selectedId) " ✓" else "")
                                        Text(server.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    Text(if (server.id == directory.pendingId) "Проверяем…" else "${server.delayMs} мс")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Закрыть") } },
    )
}
