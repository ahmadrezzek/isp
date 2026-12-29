package com.ispmanager.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ispmanager.app.data.tr
import kotlinx.coroutines.delay
import java.util.Locale

private enum class Light(val color: Color) {
    GREEN(Color(0xFF22C55E)), AMBER(Color(0xFFF59E0B)), RED(Color(0xFFEF4444)), GREY(Color(0xFF9AA5B4))
}

/** Green: answers and no loss. Amber: some loss or slow. Red: no answer or most of the packets lost. Grey: not measured. */
private fun lightOf(r: AppViewModel.MonitorReading?): Light {
    if(r?.service!=null) return when(r.service) {
        "Healthy" -> Light.GREEN
        "Service unavailable" -> Light.AMBER
        "Unknown" -> Light.GREY
        else -> Light.RED
    }
    if (r == null || r.error != null || r.lossPercent == null) return Light.GREY
    val avg = r.avgMs
    return when {
        r.lossPercent >= 50 -> Light.RED
        avg==null -> Light.GREY
        r.lossPercent > 0 || avg > 150.0 -> Light.AMBER
        else -> Light.GREEN
    }
}

private fun resultText(r: AppViewModel.MonitorReading?): String {
    if(r?.service!=null) return tr(r.service) + (r.avgMs?.let { " · "+it.toInt()+" ms" } ?: "")
    if (r == null || r.error != null || r.lossPercent == null) return "-"
    val avg=r.avgMs ?: return if(r.lossPercent==100)tr("No reply") else tr("RTT unavailable · loss %s%%",r.lossPercent)
    return tr("%s ms · loss %s%%", String.format(Locale.US, "%.0f", avg), r.lossPercent)
}

/** A small round light with a soft glow around it. */
@Composable
private fun LightDot(light: Light) {
    Box(Modifier.size(18.dp).background(light.color.copy(alpha = 0.22f), CircleShape), contentAlignment = Alignment.Center) {
        Box(Modifier.size(10.dp).background(light.color, CircleShape))
    }
}

@Composable
private fun CheckRow(label: String, address: String, reading: AppViewModel.MonitorReading?, onClick: (() -> Unit)? = null) {
    val light = lightOf(reading)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth().let { if (onClick != null) it.clickable(onClick = onClick) else it }
    ) {
        LightDot(light)
        Column(Modifier.weight(1f)) {
            Text(label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            if (address.isNotBlank()) Text(address, color = Ui.Muted, fontSize = 11.sp)
        }
        Text(
            resultText(reading),
            color = when (light) { Light.GREEN -> Ui.Good; Light.AMBER -> Ui.Warn; Light.RED -> Ui.Bad; Light.GREY -> Ui.Muted },
            fontSize = 12.sp, fontWeight = FontWeight.SemiBold
        )
    }
}

/**
 * Four checks, each with a small light: Google, the ARAM-TEK server, the router's own default gateway,
 * and one the owner chooses. The pings are sent by the router, so they show the router's line, not the phone's.
 */
@Composable
fun ConnectionMonitorCard(vm: AppViewModel) {
    val readings by vm.monitor.collectAsStateWithLifecycle()
    val gateway by vm.monitorGateway.collectAsStateWithLifecycle()
    val custom by vm.monitorCustom.collectAsStateWithLifecycle()
    val owner = LocalLifecycleOwner.current
    var edit by remember { mutableStateOf(false) }

    val router by vm.activeId.collectAsStateWithLifecycle()
    val route by vm.routeState.collectAsStateWithLifecycle()
    LaunchedEffect(router,owner,route) {
        if(router==null || (route!="Local network" && route!="Connected via VPN"))return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                vm.tickMonitor()
                delay(20000)
            }
        }
    }

    SectionCard("Connection checks") {
        CheckRow(tr("Google server"), "8.8.8.8", readings["google"])
        CheckRow(tr("ARAM-TEK server"), vm.serverHost(), readings["server"])
        CheckRow(tr("Router gateway"), gateway ?: tr("Not found yet"), readings["gateway"])
        val (label, address) = custom
        if (address.isBlank()) {
            CheckRow(tr("Your own check"), tr("Tap to choose an address"), null) { edit = true }
        } else {
            CheckRow(label.ifBlank { address }, if (label.isBlank()) "" else address, readings["custom"]) { edit = true }
        }
        Text(
            "The phone checks the service and database over HTTPS. Other checks run on the router.",
            color = Ui.Muted, fontSize = 11.sp
        )
    }

    if (edit) {
        var name by remember { mutableStateOf(custom.first) }
        var addr by remember { mutableStateOf(custom.second) }
        val valid = addr.isBlank() || Regex("^[A-Za-z0-9._:-]{1,100}$").matches(addr.trim())
        AlertDialog(
            onDismissRequest = { edit = false },
            title = { Text("Your own check") },
            text = {
                DialogBody(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Choose a device or site to watch, for example the main tower or a camera. The router pings it.", color = Ui.Muted, fontSize = 12.sp)
                    OutlinedTextField(
                        value = name, onValueChange = { name = it.take(30) }, singleLine = true,
                        label = { Text("Name") }, modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        textStyle = numberStyle(), value = addr, onValueChange = { addr = it.trim() }, singleLine = true, isError = !valid,
                        label = { Text("IP address or domain") }, modifier = Modifier.fillMaxWidth().padding(top = 2.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = valid, onClick = { vm.setMonitorCustom(name, addr); edit = false }) { Text("Save") }
            },
            dismissButton = {
                Row {
                    if (custom.second.isNotBlank()) {
                        TextButton(onClick = { vm.setMonitorCustom("", ""); edit = false }) { Text("Remove", color = Ui.Bad) }
                    }
                    TextButton(onClick = { edit = false }) { Text("Cancel") }
                }
            }
        )
    }
}
