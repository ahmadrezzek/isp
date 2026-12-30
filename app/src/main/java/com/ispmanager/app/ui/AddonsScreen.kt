package com.ispmanager.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.AddonState
import com.ispmanager.app.data.Addons
import com.ispmanager.app.data.tr

/** An add-on as the screen shows it. The texts are English keys; they are translated when drawn. */
private class AddonInfo(val id:String,val title:String)
private val addonInfos=listOf(
    AddonInfo(Addons.WHATSAPP,"Exempt WhatsApp from the account speed"),
    AddonInfo(Addons.PUBG,"Exempt PUBG Mobile from the account speed"),
    AddonInfo(Addons.SHAM_CASH,"Exempt Sham Cash from the account speed"),
    AddonInfo(Addons.TELEGRAM,"Exempt Telegram from the account speed"),
    AddonInfo(Addons.AI,"Exempt AI apps from the account speed"),
    AddonInfo(Addons.SPEED_FREE,"Exempt speed-test apps from the account speed"),
    AddonInfo(Addons.SPEED_BLOCK,"Block speed-test apps"),
    AddonInfo(Addons.PORN,"Block porn sites")
)

private class Pending(val id: String, val on: Boolean, val title: String, val text: String)

@Composable
fun AddonsScreen(vm: AppViewModel) {
    val router by vm.activeId.collectAsStateWithLifecycle()
    val snap by vm.addons.collectAsStateWithLifecycle()
    val ports by vm.ports.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val error by vm.addonError.collectAsStateWithLifecycle()
    val states = remember(snap) { snap?.let { Addons.states(it) } }
    var pending by remember(router) { mutableStateOf<Pending?>(null) }
    var confirmRepair by remember(router) { mutableStateOf(false) }
    var pickPort by remember(router) { mutableStateOf(false) }
    var pendingPort by remember(router) { mutableStateOf<String?>(null) }

    val route by vm.routeState.collectAsStateWithLifecycle()
    LaunchedEffect(router,route) {
        if(vm.connectedApi()==null) return@LaunchedEffect
        vm.loadAddons()
        vm.loadPorts()
    }

    Column(Modifier.fillMaxSize()) {
        Bar("Add-ons")
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            FreeAllCard(vm)
            PublicHotspotCard(vm)

            error?.let { msg ->
                Surface(color = Ui.BadBg, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(msg, color = Ui.Bad, fontSize = 13.sp)
                        TextButton(onClick = { vm.loadAddons() }, enabled = !loading) { Text("Try again") }
                    }
                }
            }

            if (states?.values?.any { it!=AddonState.OFF } == true) {
                OutlinedButton(onClick = { confirmRepair = true }, enabled = !loading, modifier = Modifier.fillMaxWidth()) {
                    Text("Update active add-ons")
                }
            }

            addonInfos.forEach { info ->
                val spec = Addons.specs.getValue(info.id)
                val state = states?.get(info.id)
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(tr(info.title)+(if(info.id in listOf(Addons.SPEED_FREE,Addons.SPEED_BLOCK)) " · FAST.com / Netflix" else ""), fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            when (info.id) {
                                Addons.WHATSAPP, Addons.PUBG -> Text(tr("Ports only. Other apps using these ports may also be exempt."), color = Ui.Muted, fontSize = 13.sp)
                                Addons.AI -> Text("ChatGPT · Claude · Gemini · Copilot · DeepSeek · Perplexity · Grok", color = Ui.Muted, fontSize = 13.sp)
                            }
                            when (state) {
                                null -> Text("Checking the router...", color = Ui.Muted, fontSize = 13.sp)
                                AddonState.ON -> Text("On", color = Ui.Good, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                AddonState.PARTIAL -> Text(
                                    "Partly set up. Turn it on to finish it, or remove it.",
                                    color = Ui.Warn, fontWeight = FontWeight.SemiBold, fontSize = 13.sp
                                )
                                AddonState.OFF -> Text("Off", color = Ui.Muted, fontSize = 13.sp)
                            }
                        }
                        Switch(
                            checked = state == AddonState.ON,
                            enabled = state != null && !loading,
                            onCheckedChange = { on ->
                                val other = spec.conflict?.takeIf { (states?.get(it) ?: AddonState.OFF) != AddonState.OFF }
                                val text=buildString {
                                    append(tr(if(on) "Enable this feature?" else "Disable this feature?"))
                                    if(on && info.id in listOf(Addons.SPEED_BLOCK,Addons.SPEED_FREE)) append(" "+tr("This also affects Netflix streaming."))
                                    if(on && other!=null) append(" "+tr("This turns off the other speed-test add-on first."))
                                    if(on && spec.needsDns) append(" "+tr("Other devices may lose access to websites."))
                                }
                                pending = Pending(info.id, on, tr(info.title), text)
                            }
                        )
                    }

                    if (state == AddonState.PARTIAL) {
                        TextButton(
                            onClick = {
                                pending = Pending(info.id, false, tr(info.title), tr("Disable this feature?"))
                            },
                            enabled = !loading
                        ) { Text("Remove what is there", color = Ui.Bad) }
                    }
                }
            }

            TtlCard(
                interfaces = snap?.ttlInterfaces,
                loading = loading,
                onAdd = { pickPort = true },
                onRemove = { vm.setTtlBlock(it, false) }
            )

        }
    }

    if (confirmRepair) {
        ConfirmDialog(
            title = tr("Update active add-ons"),
            text = tr("Update active features? This also affects Netflix if speed testing is blocked or exempt."),
            confirm = tr("Update active add-ons"), danger = false,
            onConfirm = { confirmRepair = false; vm.refreshAddonSettings() },
            onDismiss = { confirmRepair = false }
        )
    }

    pending?.let { p ->
        ConfirmDialog(
            title = if (p.on) tr("Turn on: %s", p.title) else tr("Turn off: %s", p.title),
            text = p.text,
            confirm = if (p.on) tr("Turn on") else tr("Turn off"),
            danger = !p.on,
            onConfirm = { vm.setAddon(p.id, p.on, p.title) },
            onDismiss = { pending = null }
        )
    }

    if (pickPort) {
        val used = snap?.ttlInterfaces.orEmpty().toSet()
        ChoiceDialog(
            title = tr("Choose the port of the hotspot customers"),
            options = ports.filter { it.name !in used }
                .sortedBy { if (it.type == "bridge") 0 else 1 }.map { it.name },
            optionLabel = { name ->
                if (ports.any { it.name == name && it.type == "bridge" }) "$name  ·  Bridge" else name
            },
            onPick = { pendingPort = it },
            onDismiss = { pickPort = false }
        )
    }

    pendingPort?.let { port ->
        ConfirmDialog(
            title = tr("Block hotspot sharing on %s", port),
            text = tr("Devices behind this port may lose internet access."),
            confirm = tr("Block"),
            danger = true,
            onConfirm = { vm.setTtlBlock(port, true) },
            onDismiss = { pendingPort = null }
        )
    }
}

/** Block internet sharing from the hotspot: one rule per port of the router. */
@Composable
private fun TtlCard(interfaces: List<String>?, loading: Boolean, onAdd: () -> Unit, onRemove: (String) -> Unit) {
    SectionCard("Block internet sharing from the hotspot") {
        when {
            interfaces == null -> Text("Checking the router...", color = Ui.Muted, fontSize = 13.sp)
            interfaces.isEmpty() -> Text("Off", color = Ui.Muted, fontSize = 13.sp)
            else -> interfaces.forEach { port ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(tr("On for %s", port), color = Ui.Good, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { onRemove(port) }, enabled = !loading) { Text("Remove", color = Ui.Bad) }
                }
            }
        }
        OutlinedButton(onClick = onAdd, enabled = interfaces != null && !loading, modifier = Modifier.fillMaxWidth()) {
            Text("Add a port")
        }
    }
}
