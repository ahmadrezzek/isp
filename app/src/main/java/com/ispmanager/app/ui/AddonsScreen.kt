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
import com.ispmanager.app.data.AddonSpec
import com.ispmanager.app.data.AddonState
import com.ispmanager.app.data.Addons
import com.ispmanager.app.data.tr

/** An add-on as the screen shows it. The texts are English keys; they are translated when drawn. */
private class AddonInfo(val id: String, val title: String, val what: String, val block: Boolean = false)

private val addonInfos = listOf(
    AddonInfo(
        Addons.WHATSAPP, "Exempt WhatsApp from the account speed",
        "WhatsApp traffic goes through its own queue with a 1G limit, so it does not use the speed of the customer's package."
    ),
    AddonInfo(
        Addons.PUBG, "Exempt PUBG Mobile from the account speed",
        "PUBG Mobile traffic goes through its own queue with a 1G limit, so it does not use the speed of the customer's package."
    ),
    AddonInfo(
        Addons.SPEED_FREE, "Exempt speed-test apps from the account speed",
        "Speed-test sites and apps get their own queue with a 1G limit, so the customer sees the real line speed. It cannot be on together with blocking speed tests."
    ),
    AddonInfo(
        Addons.SPEED_BLOCK, "Block speed-test apps",
        "Drops the traffic to speed-test sites and apps. It cannot be on together with the speed-test exemption.", block = true
    ),
    AddonInfo(
        Addons.PORN, "Block porn sites",
        "Drops the traffic to a list of well-known adult sites. More names can be added to the address list called Porn Sites on the router.", block = true
    )
)

private class Pending(val id: String, val on: Boolean, val title: String, val text: String)

private fun changeText(spec: AddonSpec): String {
    val names = spec.dns?.domains?.size ?: 0
    val core = if (spec.queue != null) {
        tr("Adds %s names to the router's DNS list, %s marking rules and the queue %s.", names, spec.mangle.size, spec.queue.name)
    } else {
        tr("Adds %s names to the router's DNS list and one rule that drops the traffic to them.", names)
    }
    return core + if(spec.needsDns) " " + tr("Router DNS will only accept ARAMTEK-DNS-CLIENTS. Include trusted LAN devices before enabling.") else ""
}

/**
 * Add-ons: extra rules the app puts on the router, each one switched on and off on its own.
 * The state is read from the router, so a rule made by hand with the same comment shows as on.
 */
@Composable
fun AddonsScreen(vm: AppViewModel) {
    val snap by vm.addons.collectAsStateWithLifecycle()
    val ports by vm.ports.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val error by vm.addonError.collectAsStateWithLifecycle()
    val states = remember(snap) { snap?.let { Addons.states(it) } }
    var pending by remember { mutableStateOf<Pending?>(null) }
    var confirmRepair by remember { mutableStateOf(false) }
    var pickPort by remember { mutableStateOf(false) }
    var pendingPort by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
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

            error?.let { msg ->
                Surface(color = Ui.BadBg, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(msg, color = Ui.Bad, fontSize = 13.sp)
                        TextButton(onClick = { vm.loadAddons() }, enabled = !loading) { Text("Try again") }
                    }
                }
            }

            if (states?.values?.contains(AddonState.ON) == true) {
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
                            Text(info.title, fontWeight = FontWeight.Bold, fontSize = 15.sp)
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
                                val order = snap?.profilesFirst.orEmpty()
                                val text = if (on) {
                                    changeText(spec) +
                                        (if (spec.queue != null) " " + tr(
                                            "Hotspot only: verify install-hotspot-queue=no, then move %s rate-limited card profiles to the bottom. PPP profiles stay unchanged.",
                                            order.size
                                        ) else "") +
                                        (if (other != null) " " + tr("This turns off the other speed-test add-on first.") else "")
                                } else {
                                    tr("Removes the rules this add-on made. The router's DNS settings stay as they are.")
                                }
                                pending = Pending(info.id, on, tr(info.title), text)
                            }
                        )
                    }
                    Text(info.what, color = Ui.Muted, fontSize = 12.sp)
                    if (state == AddonState.PARTIAL) {
                        TextButton(
                            onClick = {
                                pending = Pending(info.id, false, tr(info.title), tr("Removes the rules this add-on made. The router's DNS settings stay as they are."))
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

            SectionCard("How these work") {
                Text(
                    "Most add-ons work by name, so the router must answer the customers' DNS itself. Turning on the first one sets that up. " +
                        "A customer whose phone uses private DNS (DNS over HTTPS) can bypass the rules that work by name. " +
                        "Lists fill as customers open sites, so a new rule can take a few minutes to catch everything.",
                    color = Ui.Muted, fontSize = 12.sp
                )
            }
        }
    }

    if (confirmRepair) {
        ConfirmDialog(
            title = tr("Update active add-ons"),
            text = tr("Redirect DNS for active PPP and Hotspot clients. Other sources cannot query router DNS. Speed exemptions use individual Hotspot queues. PPP profiles stay unchanged."),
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
            text = tr(
                "Packets that leave the router through %s will get a time-to-live of 1. A phone that shares its connection cannot pass them on. " +
                    "A customer's own router behind this port will stop working too, so use only the port the hotspot customers are on.",
                port
            ),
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
        Text(
            "Stops a customer from sharing his phone's connection with other devices. Choose the router port the hotspot customers are on.",
            color = Ui.Muted, fontSize = 12.sp
        )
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
