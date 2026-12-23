package com.ispmanager.app.ui

import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.SectorReport
import com.ispmanager.app.data.Sector
import com.ispmanager.app.data.SshCreds
import com.ispmanager.app.data.Station
import com.ispmanager.app.data.Subscriber
import com.ispmanager.app.data.durationText
import com.ispmanager.app.data.tr
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Prefer a unique MAC match. Never fall back to a name or IP that conflicts with a saved MAC. */
fun matchSub(st: Station, subs: List<Subscriber>): Subscriber? {
    val mac=com.ispmanager.app.data.CommentCodec.normalizeMac(st.mac)
    val exact=subs.filter { mac.isNotBlank() && com.ispmanager.app.data.CommentCodec.normalizeMac(it.info.dishMac)==mac }
    if(exact.isNotEmpty())return exact.singleOrNull()
    val candidates=subs.filter{it.info.dishMac.isBlank() || mac.isBlank()}
    val byIp=candidates.filter{st.ip.isNotBlank() && it.info.dishIp==st.ip}
    if(byIp.isNotEmpty())return byIp.singleOrNull()
    return candidates.filter{st.name.isNotBlank() && (it.username.equals(st.name,true) || it.info.name.equals(st.name,true))}.singleOrNull()
}

fun stationFor(rep: SectorReport?, s: Subscriber): Station? =
    rep?.stations?.filter { matchSub(it,listOf(s))!=null }?.singleOrNull()

@Composable
fun SectorSshCard(vm: AppViewModel, sector: Sector, members: List<Subscriber>) {
    val router by vm.activeId.collectAsStateWithLifecycle()
    val reports by vm.sectorReports.collectAsStateWithLifecycle()
    val busy by vm.sectorBusy.collectAsStateWithLifecycle()
    val rep = reports[sector.host]
    var login by remember(router,sector.host) { mutableStateOf(false) }
    var showPw by remember(router,sector.host) { mutableStateOf(false) }
    val creds = vm.sshCreds(sector.host)
    var linkFor by remember(router,sector.host) { mutableStateOf<Station?>(null) }
    val allSubs by vm.subscribers.collectAsStateWithLifecycle()

    // While this page is open the radio is read again every two minutes.
    VisibleUpdates(router,sector,creds != null) {
        if (creds == null) return@VisibleUpdates
        while (true) {
            vm.reloadSectorReports()
            val last = vm.sectorReports.value[sector.host]?.time ?: 0L
            if (System.currentTimeMillis() - last > 100_000L) vm.fetchSectorReport(sector, quiet = true)
            kotlinx.coroutines.delay(30_000)
        }
    }

    SectionCard("Sector report (SSH)") {
        if (creds == null) {
            Text("Save the SSH login of this radio to read its name, SSID, password, channel and connected dishes.", color = Ui.Muted, fontSize = 12.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            IconAction(Icons.Filled.VpnKey, if (creds == null) "Set SSH login" else "SSH login", Modifier.weight(1f)) { login = true }
            if (creds != null) IconAction(Icons.Filled.Refresh, "Read now", Modifier.weight(1f), enabled = busy == null, busy = busy == sector.host) {
                vm.fetchSectorReport(sector)
            }
        }
        if (rep != null) {
            Text(
                tr("Updated %s", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(rep.time))) + " · " + rep.vendor,
                color = Ui.Muted, fontSize = 11.sp
            )
            Text("Updates by itself every 2 minutes while this page is open.", color = Ui.Muted, fontSize = 11.sp)
            KeyValue("Identity", rep.deviceName)
            KeyValue("Processor load", rep.cpu?.let { "$it%" } ?: "")
            KeyValue("Running for", if (rep.uptimeSec > 0) durationText(rep.uptimeSec) else "")
            KeyValue("SSID", rep.ssid)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Wireless password", color = Ui.Muted, fontSize = 14.sp)
                Text(
                    if (rep.password.isBlank()) "-" else if (showPw) rep.password else "••••••••",
                    fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
            if (rep.password.isNotBlank()) TextButton(onClick = { showPw = !showPw }) { Text(if (showPw) "Hide" else "Show") }
            KeyValue("Frequency", rep.frequency)
            KeyValue("Channel width", rep.channelWidth)
            KeyValue("Mode", rep.mode)
            KeyValue("Connected dishes", rep.stations.size.toString() + " / " + members.size)
            if (rep.history.size >= 2) {
                Sparkline(
                    down = rep.history.map { it.second.toLong() * 1_000_000L }, up = emptyList(),
                    modifier = Modifier.fillMaxWidth().height(36.dp)
                )
                Text("Connected dishes at each reading", color = Ui.Muted, fontSize = 11.sp)
            }
            rep.stations.sortedBy { it.signal ?: -200 }.forEach { st ->
                val sub = matchSub(st, members)
                Column(Modifier.fillMaxWidth()) {
                    Text(sub?.label ?: st.name.ifBlank { st.mac }, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text(
                        listOfNotNull(
                            st.ip.ifBlank { null },
                            st.signal?.let { "$it dBm" },
                            st.ccq?.let { "CCQ $it%" },
                            if (st.txRate.isNotBlank()) "TX ${st.txRate}" else null,
                            if (st.rxRate.isNotBlank()) "RX ${st.rxRate}" else null,
                            if (st.uptimeSec > 0) durationText(st.uptimeSec) else null
                        ).joinToString(" · "),
                        color = if ((st.signal ?: 0) < -75 && st.signal != null) Ui.Warn else Ui.Muted, fontSize = 12.sp
                    )
                    if (sub == null) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("Not linked to a subscriber", color = Ui.Warn, fontSize = 11.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { linkFor = st }) { Text("Link to subscriber") }
                    }
                }
            }
            val unseen = members.filter { m -> rep.stations.none { matchSub(it, listOf(m)) != null } }
            if (unseen.isNotEmpty()) {
                Text(tr("Subscribers not seen on this radio: %s", unseen.joinToString(", ") { it.label }), color = Ui.Muted, fontSize = 12.sp)
            }
        }
    }

    linkFor?.let { st ->
        var q by remember(router,sector.host) { mutableStateOf("") }
        val list = allSubs.filter {
            q.isBlank() || it.label.contains(q, true) || it.username.contains(q, true)
        }.sortedWith(compareBy({ it.info.dishIp.isNotBlank() }, { it.label.lowercase() }))
        AlertDialog(
            onDismissRequest = { linkFor = null },
            title = { Text("Link this dish to a subscriber") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(listOfNotNull(st.name.ifBlank { null }, st.ip.ifBlank { null }, st.mac).joinToString(" · "), color = Ui.Muted, fontSize = 12.sp)
                    OutlinedTextField(q, { q = it }, singleLine = true, label = { Text("Search") })
                    androidx.compose.runtime.key(q) {
                        LazyColumn(Modifier.width(400.dp).weight(1f, fill = false).heightIn(max = 280.dp)) {
                            items(list, key = { it.id }) { m ->
                                Column(Modifier.fillMaxWidth().clickable {
                                    vm.linkDish(m, st, sector.num); linkFor = null
                                }.padding(vertical = 8.dp)) {
                                    Text(m.label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                    Text(
                                        listOfNotNull(m.username, m.profile, if (m.info.dishMac.isNotBlank() || m.info.dishIp.isNotBlank()) tr("has dish %s", m.info.dishMac.ifBlank { m.info.dishIp }) else null).joinToString(" · "),
                                        color = Ui.Muted, fontSize = 12.sp
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { linkFor = null }) { Text("Cancel") } }
        )
    }

    if (login) {
        var user by remember(router,sector.host) { mutableStateOf(creds?.user ?: "ubnt") }
        var pass by remember(router,sector.host) { mutableStateOf(creds?.password.orEmpty()) }
        var port by remember(router,sector.host) { mutableStateOf((creds?.port ?: 22).toString()) }
        AlertDialog(
            onDismissRequest = { login = false },
            title = { Text("SSH login of the radio") },
            text = {
                DialogBody(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(user, { user = it }, singleLine = true, label = { Text("Username") })
                    OutlinedTextField(pass, { pass = it }, singleLine = true, label = { Text("Password") }, visualTransformation = PasswordVisualTransformation())
                    OutlinedTextField(port, { port = it }, singleLine = true, label = { Text("SSH port") })
                    Text("Stored encrypted on this phone only. The phone must reach the radio's address.", color = Ui.Muted, fontSize = 12.sp)
                }
            },
            confirmButton = {
                TextButton(enabled = user.isNotBlank(), onClick = {
                    vm.saveSshCreds(sector.host, SshCreds(user.trim(), pass, port.trim().toIntOrNull() ?: 22))
                    login = false
                }) { Text("Save") }
            },
            dismissButton = {
                Row {
                    if (creds != null) TextButton(onClick = { vm.clearSsh(sector.host); login = false }) { Text("Remove", color = Ui.Bad) }
                    TextButton(onClick = { login = false }) { Text("Cancel") }
                }
            }
        )
    }
}

/** Shown on the subscriber page: what the sector radio sees of this subscriber's dish. */
@Composable
fun DishFromSectorCard(vm: AppViewModel, s: Subscriber, sectors: List<Sector>) {
    val reports by vm.sectorReports.collectAsStateWithLifecycle()
    val sec = sectors.firstOrNull { it.num == s.info.sector } ?: return
    val rep = reports[sec.host] ?: return
    val st = stationFor(rep, s)
    SectionCard("Dish seen by the sector") {
        Text(
            tr("From the last reading of Sector %s at %s", sec.num, SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(rep.time))),
            color = Ui.Muted, fontSize = 11.sp
        )
        if (st == null) {
            Text("This dish was not connected to the sector radio in the last reading.", color = Ui.Warn, fontSize = 13.sp)
        } else {
            KeyValue("Name", st.name)
            KeyValue("MAC", st.mac)
            KeyValue("Address", st.ip)
            KeyValue("Signal", st.signal?.let { "$it dBm" } ?: "")
            KeyValue("CCQ", st.ccq?.let { "$it%" } ?: "")
            KeyValue("TX / RX rate", listOf(st.txRate, st.rxRate).filter { it.isNotBlank() }.joinToString(" / "))
            KeyValue("Link uptime", if (st.uptimeSec > 0) durationText(st.uptimeSec) else "")
            KeyValue("Model", st.platform)
        }
    }
}
