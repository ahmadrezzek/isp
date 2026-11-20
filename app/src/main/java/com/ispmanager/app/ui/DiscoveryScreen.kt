package com.ispmanager.app.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.DishIdentity
import com.ispmanager.app.data.LanHost
import com.ispmanager.app.data.RouterDevice
import com.ispmanager.app.data.Subscriber
import com.ispmanager.app.data.tr

/** Finds dishes: the ones the router sees, and the ones on the phone's own network. */
@Composable
fun DiscoveryScreen(vm: AppViewModel, onOpenSub: (String) -> Unit) {
    var mode by remember { mutableStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        androidx.compose.foundation.layout.Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterPill(tr("From the router"), mode == 0) { mode = 0 }
            FilterPill(tr("On this network"), mode == 1) { mode = 1 }
        }
        if (mode == 0) RouterDiscovery(vm, onOpenSub) else LanDiscovery(vm, onOpenSub)
    }
}

private fun linkedTo(subs: List<Subscriber>, ip: String, macs: List<String>): Subscriber? =
    subs.firstOrNull { s ->
        (s.info.dishMac.isNotBlank() && macs.any { it.equals(s.info.dishMac, true) }) ||
            (ip.isNotBlank() && s.info.dishIp == ip)
    }

@Composable
private fun SubscriberPicker(subs: List<Subscriber>, onPick: (Subscriber) -> Unit, onDismiss: () -> Unit) {
    var q by remember { mutableStateOf("") }
    val shown = subs.filter { q.isBlank() || it.label.contains(q, true) || it.username.contains(q, true) }
        .sortedBy { it.label.lowercase() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Link to subscriber")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = q, onValueChange = { q = it }, label = { Text("Search") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                LazyColumn(Modifier.fillMaxWidth().height(320.dp)) {
                    items(shown, key = { it.id }) { s ->
                        Column(Modifier.fillMaxWidth().clickable { onPick(s) }.padding(vertical = 8.dp)) {
                            Text(s.label, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            Text(
                                s.username + if (s.info.dishIp.isNotBlank()) "  ·  " + s.info.dishIp else "",
                                color = Ui.Muted, fontSize = 12.sp
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun RouterDiscovery(vm: AppViewModel, onOpenSub: (String) -> Unit) {
    val devices by vm.routerDevices.collectAsStateWithLifecycle()
    val loaded by vm.routerDevicesLoaded.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val subs by vm.subscribers.collectAsStateWithLifecycle()
    var onlyDishes by remember { mutableStateOf(true) }
    var onlyFree by remember { mutableStateOf(false) }
    var q by remember { mutableStateOf("") }
    var linking by remember { mutableStateOf<RouterDevice?>(null) }

    LaunchedEffect(Unit) { if (!loaded) vm.loadRouterDevices() }

    val shown = devices
        .filter { !onlyDishes || it.looksLikeDish }
        .filter { !onlyFree || linkedTo(subs, it.ip, listOf(it.mac)) == null }
        .filter { q.isBlank() || it.ip.contains(q) || it.mac.contains(q, true) || it.host.contains(q, true) }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Devices the router has seen on its networks. Dishes are recognised by the maker part of the MAC address.", color = Ui.Muted, fontSize = 12.sp)
                OutlinedTextField(value = q, onValueChange = { q = it }, label = { Text("Search by address, MAC or name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterPill(tr("Likely dishes"), onlyDishes) { onlyDishes = !onlyDishes }
                    FilterPill(tr("Not linked"), onlyFree) { onlyFree = !onlyFree }
                }
                OutlinedButton(onClick = { vm.loadRouterDevices() }, enabled = !loading, modifier = Modifier.fillMaxWidth()) {
                    Text(tr("Refresh") + "  (" + shown.size + "/" + devices.size + ")")
                }
            }
        }
        if (loaded && shown.isEmpty()) item { Text("Nothing found with these filters.", color = Ui.Muted, modifier = Modifier.padding(8.dp)) }
        items(shown, key = { it.mac + it.ip }) { d ->
            val sub = linkedTo(subs, d.ip, listOf(d.mac))
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(d.ip, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    if (d.looksLikeDish) Pill(tr("Dish"), androidx.compose.ui.graphics.Color.White, Ui.Primary)
                }
                Text(d.mac, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                val extra = listOf(d.host, d.iface).filter { it.isNotBlank() }.joinToString("  ·  ")
                if (extra.isNotBlank()) Text(extra, color = Ui.Muted, fontSize = 12.sp)
                if (sub != null) {
                    OutlinedButton(onClick = { onOpenSub(sub.id) }, modifier = Modifier.fillMaxWidth()) { Text(tr("Linked to %s", sub.label)) }
                } else {
                    Button(onClick = { linking = d }, enabled = !loading, modifier = Modifier.fillMaxWidth()) { Text("Link to subscriber") }
                }
            }
        }
    }

    linking?.let { d ->
        SubscriberPicker(subs, onPick = { vm.linkDishManually(it, d.ip, d.mac); linking = null }, onDismiss = { linking = null })
    }
}

@Composable
private fun LoginDialog(initialUser: String, initialPass: String, title: String, onGo: (String, String) -> Unit, onDismiss: () -> Unit) {
    var user by remember { mutableStateOf(initialUser) }
    var pass by remember { mutableStateOf(initialPass) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = user, onValueChange = { user = it }, label = { Text("User name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    value = pass, onValueChange = { pass = it }, label = { Text("Password") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth()
                )
                Text("Kept in memory only, never saved.", color = Ui.Muted, fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(onClick = { onGo(user, pass) }, enabled = user.isNotBlank() && pass.isNotEmpty()) { Text("Sign in") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun LanDiscovery(vm: AppViewModel, onOpenSub: (String) -> Unit) {
    val net by vm.lanNetwork.collectAsStateWithLifecycle()
    val hosts by vm.lanHosts.collectAsStateWithLifecycle()
    val scanning by vm.lanScanning.collectAsStateWithLifecycle()
    val progress by vm.lanProgress.collectAsStateWithLifecycle()
    val scanned by vm.lanScanned.collectAsStateWithLifecycle()
    val who by vm.lanIdentity.collectAsStateWithLifecycle()
    val errors by vm.lanErrors.collectAsStateWithLifecycle()
    val busy by vm.lanLoginBusy.collectAsStateWithLifecycle()
    val subs by vm.subscribers.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    var loginFor by remember { mutableStateOf<String?>(null) }
    var loginAll by remember { mutableStateOf(false) }
    var linking by remember { mutableStateOf<Pair<LanHost, DishIdentity>?>(null) }
    var showAll by remember { mutableStateOf(false) }

    val radios = hosts.filter { it.looksLikeRadio }
    val shown = if (showAll) hosts else radios

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            SectionCard("Radios on this phone's network") {
                Text("Works only while the phone is on the same Wi-Fi as the dishes. It looks for devices that answer on SSH and web ports.", color = Ui.Muted, fontSize = 12.sp)
                if (net.isNotBlank()) Text(tr("Network") + ": " + net, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                Button(onClick = { vm.scanLan() }, enabled = !scanning, modifier = Modifier.fillMaxWidth()) {
                    Text(if (scanning) tr("Scanning... %s%%", (progress * 100).toInt()) else tr("Scan this network"))
                }
                if (scanning) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                if (scanned && radios.isNotEmpty()) {
                    OutlinedButton(onClick = { loginAll = true }, enabled = busy == null, modifier = Modifier.fillMaxWidth()) {
                        Text(tr("Sign in to all %s radios", radios.size))
                    }
                }
                if (scanned) {
                    FilterPill(tr("Show every device that answered") + " (" + hosts.size + ")", showAll) { showAll = !showAll }
                }
            }
        }
        if (scanned && shown.isEmpty()) item { Text("No radios found. Check that the phone is on the dishes' Wi-Fi.", color = Ui.Muted, modifier = Modifier.padding(8.dp)) }
        items(shown, key = { it.ip }) { h ->
            val id = who[h.ip]
            val sub = id?.let { linkedTo(subs, h.ip, it.macs) } ?: linkedTo(subs, h.ip, emptyList())
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(h.ip, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    if (h.looksLikeRadio) Pill(tr("Radio"), androidx.compose.ui.graphics.Color.White, Ui.Primary)
                }
                Text(tr("Ports") + ": " + h.ports.joinToString(", ") + if (h.banner.isNotBlank()) "  ·  " + h.banner else "", color = Ui.Muted, fontSize = 12.sp)
                if (id != null) {
                    val rows = listOf(
                        tr("Name") to id.name, "MAC" to id.macs.joinToString("  "), "SSID" to id.ssid,
                        tr("Access point") to id.apMac, tr("Mode") to id.mode, tr("Signal") to id.signal,
                        tr("Model") to id.platform, tr("Firmware") to id.firmware
                    ).filter { it.second.isNotBlank() }
                    rows.forEach { (k, v) ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(k, color = Ui.Muted, fontSize = 13.sp, modifier = Modifier.weight(0.4f))
                            Text(v, fontSize = 13.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(0.6f))
                        }
                    }
                    if (sub != null) {
                        OutlinedButton(onClick = { onOpenSub(sub.id) }, modifier = Modifier.fillMaxWidth()) { Text(tr("Linked to %s", sub.label)) }
                    } else if (id.isStation) {
                        Button(onClick = { linking = h to id }, enabled = !loading, modifier = Modifier.fillMaxWidth()) { Text("Link to subscriber") }
                    }
                } else {
                    errors[h.ip]?.let { Text(it, color = Ui.Bad, fontSize = 13.sp) }
                    val saved = vm.lanLoginSaved()
                    OutlinedButton(
                        onClick = { if (saved != null) vm.loginLan(h.ip, saved.first, saved.second) else loginFor = h.ip },
                        enabled = busy == null, modifier = Modifier.fillMaxWidth()
                    ) { Text(if (busy == h.ip) tr("Signing in...") else tr("Sign in")) }
                }
            }
        }
    }

    loginFor?.let { ip ->
        LoginDialog("ubnt", "", tr("Sign in to %s", ip), { u, p -> vm.loginLan(ip, u, p); loginFor = null }, { loginFor = null })
    }
    if (loginAll) {
        LoginDialog("ubnt", "", tr("Sign in to all %s radios", radios.size), { u, p -> vm.loginLanAll(u, p); loginAll = false }, { loginAll = false })
    }
    linking?.let { (h, id) ->
        SubscriberPicker(
            subs,
            onPick = { vm.linkDishManually(it, h.ip, id.macs.firstOrNull().orEmpty()); linking = null },
            onDismiss = { linking = null }
        )
    }
}
