package com.ispmanager.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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

/** The subscriber whose dish matches a station of the sector: by dish IP, then by name. */
fun matchSub(st: Station, subs: List<Subscriber>): Subscriber? =
    subs.firstOrNull { it.info.dishIp.isNotBlank() && it.info.dishIp == st.ip }
        ?: subs.firstOrNull { st.name.isNotBlank() && (it.username.equals(st.name, true) || it.info.name.equals(st.name, true)) }

fun stationFor(rep: SectorReport?, s: Subscriber): Station? =
    rep?.stations?.firstOrNull { matchSub(it, listOf(s)) != null }

@Composable
fun SectorSshCard(vm: AppViewModel, sector: Sector, members: List<Subscriber>) {
    val reports by vm.sectorReports.collectAsStateWithLifecycle()
    val busy by vm.sectorBusy.collectAsStateWithLifecycle()
    val rep = reports[sector.host]
    var login by remember { mutableStateOf(false) }
    var showPw by remember { mutableStateOf(false) }
    val creds = vm.sshCreds(sector.host)

    SectionCard("Sector report (SSH)") {
        if (creds == null) {
            Text("Save the SSH login of this radio to read its name, SSID, password, channel and connected dishes.", color = Ui.Muted, fontSize = 12.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(onClick = { login = true }, modifier = Modifier.weight(1f)) {
                Text(if (creds == null) "Set SSH login" else "SSH login")
            }
            if (creds != null) OutlinedButton(
                enabled = busy == null, modifier = Modifier.weight(1f),
                onClick = { vm.fetchSectorReport(sector) }
            ) { Text(if (busy == sector.host) "Reading..." else "Read now") }
        }
        if (rep != null) {
            Text(
                tr("Updated %s", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(rep.time))) + " · " + rep.vendor,
                color = Ui.Muted, fontSize = 11.sp
            )
            KeyValue("Identity", rep.deviceName)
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
                    if (sub == null) Text("Not linked to a subscriber", color = Ui.Warn, fontSize = 11.sp)
                }
            }
            val unseen = members.filter { m -> rep.stations.none { matchSub(it, listOf(m)) != null } }
            if (unseen.isNotEmpty()) {
                Text(tr("Subscribers not seen on this radio: %s", unseen.joinToString(", ") { it.label }), color = Ui.Muted, fontSize = 12.sp)
            }
        }
    }

    if (login) {
        var user by remember { mutableStateOf(creds?.user ?: "ubnt") }
        var pass by remember { mutableStateOf(creds?.password.orEmpty()) }
        var port by remember { mutableStateOf((creds?.port ?: 22).toString()) }
        AlertDialog(
            onDismissRequest = { login = false },
            title = { Text("SSH login of the radio") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
