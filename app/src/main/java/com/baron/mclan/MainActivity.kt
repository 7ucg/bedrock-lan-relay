package com.baron.mclan

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { LanRelayTheme { App(Config(this)) } }
    }
}

private val Green = Color(0xFF2E9E4F)

/** Erste private IPv4 einer WLAN-/Hotspot-Schnittstelle (nicht Mobilfunk). */
private fun lanIp(): String? = try {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && listOf("wlan", "ap", "swlan", "eth").any { p -> it.name.startsWith(p) } }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress }?.hostAddress
} catch (_: Exception) { null }

@Composable
private fun App(cfg: Config) {
    val ctx = LocalContext.current
    val activity = ctx as ComponentActivity
    val servers = remember { mutableStateListOf<ServerEntry>().apply { addAll(cfg.servers()) } }
    var running by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf(emptyList<LanRelay.RouteStatus>()) }
    var ip by remember { mutableStateOf<String?>(null) }
    var batteryOk by remember { mutableStateOf(true) }
    var notifOk by remember { mutableStateOf(true) }
    var autostart by remember { mutableStateOf(cfg.autostart) }
    var keepOn by remember { mutableStateOf(cfg.keepScreenOn) }
    var console by remember { mutableStateOf(cfg.console) }
    val nnAvailable = remember { NnProxy.available(ctx) }
    var nnStates by remember { mutableStateOf(emptyMap<String, NnProxy.State>()) }
    var nnHttps by remember { mutableStateOf(emptyMap<String, Boolean>()) }
    var nnBridged by remember { mutableStateOf(emptySet<String>()) }
    var bridgeUrl by remember { mutableStateOf(cfg.bridgeUrl) }
    var dialog by remember { mutableStateOf<ServerEntry?>(null) }
    var adding by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val r = RelayService.relay
                running = r?.running == true
                status = r?.status().orEmpty()
                nnHttps = RelayService.nn?.let { n -> servers.mapNotNull { e -> n.target(e.id)?.let { e.id to it.https } }.toMap() }.orEmpty()
                nnBridged = RelayService.nn?.let { n -> servers.filter { n.bridged(it.id) }.map { it.id }.toSet() }.orEmpty()
                nnStates = RelayService.nn?.let { n -> servers.mapNotNull { e -> n.state(e.id)?.let { e.id to it } }.toMap() }.orEmpty()
                ip = lanIp()
                batteryOk = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
                notifOk = ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                kotlinx.coroutines.delay(1000)
            }
        }
    }

    // Das Fenster-Flag gilt nur, solange die Activity sichtbar ist; im Hintergrund darf der Bildschirm normal ausgehen.
    LaunchedEffect(keepOn) {
        if (keepOn) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    fun persist() { cfg.save(servers.toList()); RelayService.apply(servers.toList()) }
    val askNotif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    fun toggle() {
        if (running) RelayService.stop(ctx) else {
            if (!notifOk) askNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
            RelayService.start(ctx)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { adding = true },
                icon = { Icon(Icons.Default.Add, null) },
                text = { Text(stringResource(R.string.add_server)) },
            )
        },
    ) { pad ->
        LazyColumn(
            modifier = Modifier.padding(top = pad.calculateTopPadding()),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp, 8.dp, 16.dp, pad.calculateBottomPadding() + 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Hero(running, ip, status.count { it.online }, servers.count { it.enabled }, ::toggle)
            }
            item {
                Text(
                    stringResource(R.string.servers_title), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                )
            }
            if (servers.isEmpty()) item { Empty() }
            items(servers, key = { it.id }) { s ->
                ServerCard(
                    s, running, status.firstOrNull { it.id == s.id }, if (console && nnAvailable) nnStates[s.id] else null,
                    if (console && nnAvailable) nnHttps[s.id] else null, console && nnAvailable, s.id in nnBridged,
                    onClick = { dialog = s },
                    onToggle = { on -> servers[servers.indexOf(s)] = s.copy(enabled = on); persist() },
                )
            }
            item {
                ConsoleMode(nnAvailable, console) { console = it; RelayService.setConsole(ctx, it) }
            }
            if (console && nnAvailable) item {
                BridgeSettings(bridgeUrl) { u ->
                    bridgeUrl = u; cfg.bridgeUrl = u
                    RelayService.nn?.update(servers.toList())
                }
            }
            item {
                Reliability(
                    batteryOk, notifOk, autostart, keepOn,
                    onBattery = {
                        ctx.startActivity(
                            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")),
                        )
                    },
                    onNotif = { askNotif.launch(Manifest.permission.POST_NOTIFICATIONS) },
                    onAutostart = { autostart = it; cfg.autostart = it },
                    onKeepOn = { keepOn = it; cfg.keepScreenOn = it },
                )
            }
            item {
                Text(
                    stringResource(R.string.about, BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(4.dp),
                )
            }
        }
    }

    if (adding || dialog != null) {
        ServerDialog(
            initial = dialog,
            onDismiss = { adding = false; dialog = null },
            onSave = { e ->
                val i = servers.indexOfFirst { it.id == e.id }
                if (i >= 0) servers[i] = e else servers.add(e)
                persist(); adding = false; dialog = null
            },
            onDelete = { e -> servers.removeAll { it.id == e.id }; persist(); dialog = null },
        )
    }
}

@Composable
private fun Hero(running: Boolean, ip: String?, visible: Int, total: Int, onToggle: () -> Unit) {
    val container by animateColorAsState(
        if (running) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant, label = "hero",
    )
    Surface(color = container, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(if (running) R.string.hero_running else R.string.hero_stopped),
                        style = MaterialTheme.typography.headlineMedium,
                    )
                    Spacer(Modifier.height(4.dp))
                    if (running) Text(stringResource(R.string.visible_count, visible, total), style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (ip != null) stringResource(R.string.wifi_ip, ip) else stringResource(R.string.no_wifi),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                PowerButton(running, onToggle)
            }
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(if (running) R.string.hero_hint_running else R.string.hero_hint_stopped),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun PowerButton(running: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(if (running) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary, label = "power")
    val fg = MaterialTheme.colorScheme.onPrimary
    val label = stringResource(if (running) R.string.action_stop else R.string.action_start)
    Box(
        Modifier.size(72.dp).clip(CircleShape).background(bg).clickable(onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(28.dp)) {
            if (running) {
                drawRoundRect(fg, size = size, cornerRadius = androidx.compose.ui.geometry.CornerRadius(4.dp.toPx()))
            } else {
                val p = Path().apply {
                    moveTo(size.width * 0.15f, 0f); lineTo(size.width, size.height / 2); lineTo(size.width * 0.15f, size.height); close()
                }
                drawPath(p, fg, style = Fill)
            }
        }
    }
}

@Composable
private fun Empty() {
    Column(Modifier.fillMaxWidth().padding(vertical = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.empty_title), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.empty_text), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 24.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

@Composable
private fun ServerCard(
    s: ServerEntry, running: Boolean, st: LanRelay.RouteStatus?, nn: NnProxy.State?, nnHttps: Boolean?, consoleOn: Boolean, bridged: Boolean,
    onClick: () -> Unit, onToggle: (Boolean) -> Unit,
) {
    val text = when {
        !s.enabled -> stringResource(R.string.status_disabled)
        !running -> stringResource(R.string.status_stopped)
        st == null -> stringResource(R.string.status_waiting)
        st.online -> stringResource(R.string.status_online, st.rttMs, st.players, st.maxPlayers) +
            if (st.clients > 0) " · " + stringResource(R.string.status_clients, st.clients) else ""
        else -> stringResource(R.string.status_offline)
    }
    val dot = when {
        s.enabled && running && st?.online == true -> Green
        s.enabled && running && st != null -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.outline
    }
    Card(
        onClick = onClick, shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Row(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(s.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${s.host}:${s.port}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(text, style = MaterialTheme.typography.bodySmall, color = dot)
                if (s.enabled && running && consoleOn) {
                    Text(
                        stringResource(
                            when (nn) {
                                NnProxy.State.ANNOUNCED -> if (bridged) R.string.console_listed_bridge else if (nnHttps == false) R.string.console_listed_http else R.string.console_listed
                                NnProxy.State.JOINED -> R.string.console_joining
                                NnProxy.State.UNREACHABLE -> if (NnProxy.isIpv4(s.host)) R.string.console_unreachable_ip else R.string.console_unreachable
                                null -> R.string.console_waiting
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (nn == NnProxy.State.UNREACHABLE) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Switch(s.enabled, onToggle, modifier = Modifier.padding(horizontal = 8.dp))
        }
    }
}

@Composable
private fun ConsoleMode(available: Boolean, on: Boolean, onChange: (Boolean) -> Unit) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.console_title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(on && available, onChange, enabled = available)
            }
            Text(
                stringResource(if (available) R.string.console_text else R.string.console_unavailable),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BridgeSettings(url: String, onChange: (String) -> Unit) {
    var u by remember { mutableStateOf(url) }
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.bridge_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.bridge_text), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                u, { u = it.trim() }, label = { Text(stringResource(R.string.bridge_url)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth(),
            )
            val urlBad = u.isNotEmpty() && !NnProxy.validBridgeUrl(u)
            if (urlBad) Text(stringResource(R.string.bridge_url_bad), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            // Erst mit "Speichern": halb getippte Adressen bekommen nie eine Anfrage.
            TextButton(onClick = { onChange(u) }, enabled = !urlBad && u != url) { Text(stringResource(R.string.save)) }
        }
    }
}

@Composable
private fun Reliability(
    batteryOk: Boolean, notifOk: Boolean, autostart: Boolean, keepOn: Boolean,
    onBattery: () -> Unit, onNotif: () -> Unit, onAutostart: (Boolean) -> Unit, onKeepOn: (Boolean) -> Unit,
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.reliab_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.reliab_intro), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            CheckRow(batteryOk, stringResource(R.string.battery_ok), stringResource(R.string.battery_fix), stringResource(R.string.action_fix), onBattery)
            CheckRow(notifOk, stringResource(R.string.notif_ok), stringResource(R.string.notif_fix), stringResource(R.string.action_allow), onNotif)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.autostart), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(autostart, onAutostart)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.keep_screen_on), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(keepOn, onKeepOn)
            }
        }
    }
}

@Composable
private fun CheckRow(ok: Boolean, okText: String, fixText: String, action: String, onFix: () -> Unit) {
    Row(verticalAlignment = Alignment.Top) {
        Icon(
            if (ok) Icons.Default.Check else Icons.Default.Warning, null,
            tint = if (ok) Green else MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 2.dp).size(20.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(if (ok) okText else fixText, style = MaterialTheme.typography.bodyMedium)
            if (!ok) FilledTonalButton(onClick = onFix, modifier = Modifier.padding(top = 8.dp)) { Text(action) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ServerDialog(initial: ServerEntry?, onDismiss: () -> Unit, onSave: (ServerEntry) -> Unit, onDelete: (ServerEntry) -> Unit) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var host by remember { mutableStateOf(initial?.host ?: "") }
    var port by remember { mutableStateOf((initial?.port ?: 19132).toString()) }
    var tried by remember { mutableStateOf(false) }
    val portNum = port.toIntOrNull()
    val hostBad = tried && host.isBlank()
    val portBad = tried && (portNum == null || portNum !in 1..65535)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (initial == null) R.string.dialog_add_title else R.string.dialog_edit_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.field_name)) }, singleLine = true)
                OutlinedTextField(
                    host, { host = it.trim() }, label = { Text(stringResource(R.string.field_host)) }, singleLine = true,
                    isError = hostBad, supportingText = { if (hostBad) Text(stringResource(R.string.error_host)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                OutlinedTextField(
                    port, { port = it.filter(Char::isDigit).take(5) }, label = { Text(stringResource(R.string.field_port)) },
                    singleLine = true, isError = portBad, supportingText = { if (portBad) Text(stringResource(R.string.error_port)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                if (initial != null) {
                    TextButton(onClick = { onDelete(initial) }) {
                        Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                tried = true
                if (host.isNotBlank() && portNum != null && portNum in 1..65535) {
                    onSave(
                        ServerEntry(
                            initial?.id ?: UUID.randomUUID().toString(), name.ifBlank { host }, host, portNum, initial?.enabled ?: true,
                        ),
                    )
                }
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
