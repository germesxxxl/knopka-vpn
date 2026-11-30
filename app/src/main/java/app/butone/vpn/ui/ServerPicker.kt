package app.butone.vpn.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.butone.vpn.BuildConfig
import app.butone.vpn.vpn.ServerRegion
import app.butone.vpn.vpn.VerifiedServer
import app.butone.vpn.vpn.VpnState
import app.butone.vpn.vpn.VpnStatus
import java.text.Collator
import java.util.Locale

@Composable
internal fun ServerPicker(status: VpnStatus, close: () -> Unit) {
    val directory by VpnState.directory.collectAsStateWithLifecycle()
    var region by remember { mutableStateOf<ServerRegion?>(null) }
    val openRegion = region
    val focus = remember { FocusRequester() }
    val collator = remember { Collator.getInstance(Locale.forLanguageTag("ru")) }
    val order = remember(collator) {
        compareBy<ServerRegion> { it.code.isEmpty() }.thenBy(collator) { it.country }.thenBy { it.code }
    }
    val byRegion = remember(directory.servers) {
        directory.servers.groupBy { it.region }.toSortedMap(order)
    }
    val activeServer = directory.servers.firstOrNull { it.id == directory.selectedId }
    val canChoose = status is VpnStatus.Connected || status is VpnStatus.Connecting
    val currentLabel = when {
        activeServer == null -> (status as? VpnStatus.Connected)?.node
        activeServer.region.code.isEmpty() -> "Сервер ${activeServer.displayCode}"
        else -> listOfNotNull(activeServer.region.country, activeServer.city).joinToString(" · ")
    }

    AlertDialog(
        onDismissRequest = { if (openRegion == null) close() else region = null },
        title = { Text("Проверенные серверы") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canChoose) {
                    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    when {
                                        currentLabel == null -> "Идёт проверка"
                                        activeServer?.region?.code?.isNotEmpty() == true ->
                                            "Подключено · ${activeServer.displayCode}"
                                        else -> "Подключено"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                )
                                currentLabel?.let {
                                    Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                                }
                            }
                            TextButton(
                                onClick = { VpnState.chooseServer(VpnState.AUTO) },
                                modifier = if (openRegion == null) Modifier.focusRequester(focus) else Modifier,
                            ) { Text(if (directory.manual) "Авто" else "Авто ✓") }
                        }
                    }
                }
                directory.message?.let { Text(it) }

                if (openRegion == null) {
                    if (byRegion.isEmpty()) {
                        Text(
                            if (canChoose) "Проверяем серверы в текущей сети…"
                            else "Включите VPN, чтобы проверить серверы."
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.heightIn(max = 296.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            items(byRegion.entries.toList(), key = { it.key.code }) { (country, servers) ->
                                PickerRow(
                                    title = country.country,
                                    subtitle = serverCount(servers.size),
                                    trailing = "от ${servers.minOf { it.delayMs }} мс",
                                    onClick = { region = country },
                                    leading = { CountryFlag(country) },
                                )
                            }
                        }
                    }
                } else {
                    TextButton(onClick = { region = null }, modifier = Modifier.focusRequester(focus)) {
                        Text("‹ Все страны")
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CountryFlag(openRegion)
                        Text(openRegion.country, style = MaterialTheme.typography.titleMedium)
                    }
                    val rows = byRegion[openRegion].orEmpty()
                        .sortedWith(compareBy<VerifiedServer> { it.delayMs }.thenBy { it.displayCode })
                    if (rows.isEmpty()) {
                        Text("Здесь пока нет проверенных серверов.")
                    } else {
                        key(openRegion.code) {
                            LazyColumn(
                                modifier = Modifier.heightIn(max = 250.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                items(rows, key = { it.id }) { server ->
                                    val active = server.id == directory.selectedId
                                    PickerRow(
                                        title = server.city ?: "Сервер ${server.displayCode}",
                                        subtitle = if (active) {
                                            if (server.city == null) "Подключено" else "${server.displayCode} · Подключено"
                                        } else server.displayCode.takeIf { server.city != null },
                                        trailing = if (server.id == directory.pendingId) "Проверяем…" else "${server.delayMs} мс",
                                        active = active,
                                        onClick = {
                                            if (directory.pendingId == null) VpnState.chooseServer(server.id)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                LaunchedEffect(openRegion, canChoose) {
                    if (BuildConfig.IS_TV) focus.requestFocus()
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = close,
                modifier = if (!canChoose && openRegion == null) Modifier.focusRequester(focus) else Modifier,
            ) { Text("Закрыть") }
        },
    )
}

@Composable
private fun CountryFlag(region: ServerRegion) {
    Text(region.flag, fontSize = 21.sp, modifier = Modifier.clearAndSetSemantics {})
}

@Composable
private fun PickerRow(
    title: String,
    subtitle: String?,
    trailing: String,
    onClick: () -> Unit,
    active: Boolean = false,
    leading: @Composable (() -> Unit)? = null,
) {
    OutlinedButton(
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (active) Palette.Green.copy(alpha = 0.16f) else Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            leading?.invoke()
            Column(Modifier.weight(1f)) {
                Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                subtitle?.let {
                    Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(trailing, maxLines = 1, softWrap = false)
        }
    }
}

private fun serverCount(count: Int): String =
    "$count " + when {
        count % 100 in 11..14 -> "серверов"
        count % 10 == 1 -> "сервер"
        count % 10 in 2..4 -> "сервера"
        else -> "серверов"
    }
