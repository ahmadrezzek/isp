package com.ispmanager.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.Binding
import com.ispmanager.app.data.DhcpGuard
import com.ispmanager.app.data.tr

/** Hotspot tools. The router is asked first whether it has a hotspot server at all; nothing is changed by looking. */
@Composable
fun HotspotScreen(vm: AppViewModel, onBack: () -> Unit) {
    val info by vm.hotspotInfo.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    var tab by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { vm.loadHotspot() }

    val i = info
    val hasHotspot = i != null && i.servers.isNotEmpty()
    // Without a hotspot server only the status page and the DHCP guard (which does not need a hotspot) are offered.
    val tabs = if (hasHotspot) listOf(0, 1, 2) else listOf(0, 2)
    val labels = tabs.map { when (it) { 0 -> tr("Status"); 1 -> tr("Skip login"); else -> tr("DHCP guard") } }
    val shown = tabs.getOrElse(tab) { 0 }

    Column(Modifier.fillMaxSize()) {
        Bar("Hotspot", onBack = onBack)
        if (i == null) {
            Text(if (loading) "Checking the router for a hotspot server..." else "Could not read the hotspot. Check the router connection.", color = Ui.Muted, modifier = Modifier.padding(16.dp))
            OutlinedButton(onClick = { vm.loadHotspot() }, enabled = !loading, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) { Text("Refresh") }
            return@Column
        }
        SegmentTabs(labels, tab.coerceAtMost(tabs.size - 1), emptyMap()) { tab = it }
        when (shown) {
            0 -> HotspotStatus(vm)
            1 -> BypassList(vm)
            else -> DhcpGuardTab(vm)
        }
    }
}

@Composable
private fun HotspotStatus(vm: AppViewModel) {
    val info by vm.hotspotInfo.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val i = info
        if (i == null) {
            item { Text(if (loading) "Loading..." else "Nothing loaded yet.", color = Ui.Muted) }
            return@LazyColumn
        }
        if (i.servers.isEmpty()) {
            item {
                SectionCard("No hotspot found") {
                    Text("This router has no hotspot server. Nothing was changed.", color = Ui.Muted, fontSize = 13.sp)
                }
            }
        }
        item {
            SectionCard("Overview") {
                Text(tr("Hotspot users: %s", i.userCount))
                Text(tr("Connected now: %s", i.activeCount))
                OutlinedButton(onClick = { vm.loadHotspot() }, enabled = !loading, modifier = Modifier.fillMaxWidth()) { Text("Refresh") }
            }
        }
        items(i.servers, key = { "server-" + it.id }) { sv ->
            SectionCard(sv.name) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Interface") + ": " + sv.iface, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    if (sv.disabled) Pill(tr("Disabled"), Color.White, Ui.Warn) else Pill(tr("Active"), Color.White, Ui.Good)
                }
                if (sv.profile.isNotBlank()) Text(tr("Profile") + ": " + sv.profile, color = Ui.Muted, fontSize = 12.sp)
                if (sv.pool.isNotBlank()) Text(tr("Address pool") + ": " + sv.pool, color = Ui.Muted, fontSize = 12.sp)
            }
        }
        if (i.profiles.isNotEmpty()) {
            item { GroupLabel("User profiles") }
            items(i.profiles, key = { "profile-" + it.id }) { p ->
                SectionCard(p.name) {
                    if (p.rateLimit.isNotBlank()) Text(tr("Speed") + ": " + p.rateLimit, fontSize = 13.sp)
                    if (p.sharedUsers.isNotBlank()) Text(tr("Devices per card") + ": " + p.sharedUsers, fontSize = 13.sp)
                    Text(
                        if (p.hasLoginScript) tr("Has a login script") else tr("No login script"),
                        color = Ui.Muted, fontSize = 12.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun BypassList(vm: AppViewModel) {
    val list by vm.bindings.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<Binding?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Binding?>(null) }
    LaunchedEffect(Unit) { vm.loadBindings() }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Devices listed here do not have to log in to the hotspot. Use the MAC address together with the IP, so a device that copies the IP is not let in.", color = Ui.Muted, fontSize = 12.sp)
                Button(onClick = { adding = true }, enabled = !loading, modifier = Modifier.fillMaxWidth()) { Text("Add a device") }
            }
        }
        if (list.isEmpty()) item { Text("Nothing here yet.", color = Ui.Muted, modifier = Modifier.padding(8.dp)) }
        items(list, key = { "binding-" + it.id }) { b ->
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(b.address.ifBlank { b.mac }, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    Pill(
                        if (b.type == "bypassed") tr("Skips login") else b.type,
                        Color.White, if (b.type == "bypassed") Ui.Good else Ui.Muted
                    )
                }
                if (b.address.isNotBlank() && b.mac.isNotBlank()) Text(b.mac, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                if (b.comment.isNotBlank()) Text(b.comment, color = Ui.Muted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { editing = b }, enabled = !loading, modifier = Modifier.weight(1f)) { Text("Edit") }
                    OutlinedButton(onClick = { deleting = b }, enabled = !loading, modifier = Modifier.weight(1f)) { Text("Remove") }
                }
            }
        }
    }

    if (adding || editing != null) {
        val e = editing
        BindingDialog(
            initial = e,
            onSave = { a, m, c -> vm.saveBinding(e?.id, a, m, c) { adding = false; editing = null } },
            onDismiss = { adding = false; editing = null }
        )
    }
    deleting?.let { b ->
        ConfirmDialog(
            title = tr("Remove %s?", b.address.ifBlank { b.mac }),
            text = tr("The device will have to log in to the hotspot again."),
            confirm = "Remove", danger = true,
            onConfirm = { vm.removeBinding(b); deleting = null },
            onDismiss = { deleting = null }
        )
    }
}

@Composable
private fun BindingDialog(initial: Binding?, onSave: (String, String, String) -> Unit, onDismiss: () -> Unit) {
    var address by remember { mutableStateOf(initial?.address.orEmpty()) }
    var mac by remember { mutableStateOf(initial?.mac.orEmpty()) }
    var comment by remember { mutableStateOf(initial?.comment.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) tr("Add a device") else tr("Edit")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    address, { address = normalizeDigits(it) }, label = { Text("IP address") }, singleLine = true,
                    textStyle = numberStyle(), modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    mac, { mac = normalizeDigits(it) }, label = { Text("MAC address") }, singleLine = true,
                    textStyle = numberStyle(), modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(comment, { comment = it }, label = { Text("Note") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(address, mac, comment) }, enabled = address.isNotBlank() || mac.isNotBlank()) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun DhcpGuardTab(vm: AppViewModel) {
    val guards by vm.dhcpGuards.collectAsStateWithLifecycle()
    val rogue by vm.rogueNow.collectAsStateWithLifecycle()
    val bridges by vm.bridgeNames.collectAsStateWithLifecycle()
    val info by vm.hotspotInfo.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    var picking by remember { mutableStateOf(false) }
    var extra by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<DhcpGuard?>(null) }
    LaunchedEffect(Unit) { vm.loadDhcpGuards() }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("The router listens on an interface and tells you when a DHCP server it does not know starts answering, usually a home router plugged in by mistake. It only reports, it blocks nothing.", color = Ui.Muted, fontSize = 12.sp)
                Button(onClick = { picking = true }, enabled = !loading, modifier = Modifier.fillMaxWidth()) { Text("Watch an interface") }
                OutlinedButton(onClick = { vm.loadDhcpGuards() }, enabled = !loading, modifier = Modifier.fillMaxWidth()) { Text("Refresh") }
            }
        }
        if (rogue.isNotEmpty()) {
            item { GroupLabel("Unknown DHCP servers now") }
            items(rogue, key = { "rogue-" + it.iface + it.mac }) { r ->
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(r.mac, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Pill(tr("Unknown"), Color.White, Ui.Bad)
                    }
                    Text(tr("Interface") + ": " + r.iface, fontSize = 13.sp)
                    Text(
                        if (r.port.isNotBlank()) tr("Behind port %s", r.port) else tr("The port could not be found."),
                        fontSize = 13.sp, color = if (r.port.isNotBlank()) Ui.Text else Ui.Muted
                    )
                }
            }
        }
        item { GroupLabel("Watched interfaces") }
        if (guards.isEmpty()) item { Text("No interface is watched yet.", color = Ui.Muted, modifier = Modifier.padding(8.dp)) }
        items(guards, key = { "guard-" + it.id }) { g ->
            SectionCard(g.iface) {
                Text(tr("Valid servers") + ": " + g.valid.ifBlank { "-" }, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                if (g.disabled) Pill(tr("Disabled"), Color.White, Ui.Warn)
                OutlinedButton(onClick = { removing = g }, enabled = !loading, modifier = Modifier.fillMaxWidth()) { Text("Stop watching") }
            }
        }
    }

    if (picking) {
        val options = (info?.servers?.map { it.iface }.orEmpty() + bridges).filter { it.isNotBlank() }.distinct()
            .filter { n -> guards.none { it.iface == n } }
        if (options.isEmpty()) {
            AlertDialog(
                onDismissRequest = { picking = false },
                title = { Text("Watch an interface") },
                text = { Text("No interface left to choose.") },
                confirmButton = { TextButton(onClick = { picking = false }) { Text("Close") } }
            )
        } else {
            ChoiceDialog(
                title = tr("Watch an interface"),
                options = options,
                optionLabel = { it },
                onPick = { vm.addDhcpGuard(it, emptyList()); picking = false },
                onDismiss = { picking = false }
            )
        }
    }
    removing?.let { g ->
        ConfirmDialog(
            title = tr("Stop watching %s?", g.iface),
            text = tr("You will no longer be told about unknown DHCP servers there."),
            confirm = "Stop watching", danger = true,
            onConfirm = { vm.removeDhcpGuard(g); removing = null },
            onDismiss = { removing = null }
        )
    }
}
