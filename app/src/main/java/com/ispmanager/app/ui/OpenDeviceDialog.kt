package com.ispmanager.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.tr

private val MINUTES = listOf(15, 30, 60)

/** Asks which port and for how long, before a device inside the network is opened to this phone's tunnel. */
@Composable
fun OpenDeviceDialog(ip: String, onOpen: (port: Int, minutes: Int) -> Unit, onDismiss: () -> Unit) {
    var portIndex by remember { mutableStateOf(0) }
    var minutesIndex by remember { mutableStateOf(1) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Open the device from outside") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    tr("The router will let this phone reach %s through the secure tunnel. It closes by itself when the time ends, even if you close the app.", ip),
                    fontSize = 13.sp
                )
                SegmentTabs(listOf(tr("Secure web (443)"), tr("Web (80)")), portIndex) { portIndex = it }
                SegmentTabs(MINUTES.map { tr("%s min", it) }, minutesIndex) { minutesIndex = it }
            }
        },
        confirmButton = {
            TextButton(onClick = { onOpen(if (portIndex == 0) 443 else 80, MINUTES[minutesIndex]) }) { Text("Open") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

private fun openInBrowser(context: android.content.Context, url: String, onFail: () -> Unit) {
    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { onFail() }
}

/** True when the device can only be reached through the tunnel: outside the network, with the router's tunnel address known. */
@Composable
fun rememberNeedsTunnel(vm: AppViewModel): Boolean {
    val outside by vm.outside.collectAsStateWithLifecycle()
    return outside && !vm.activeConn()?.tunnelHost.isNullOrBlank()
}

/**
 * "Open web page" for a device inside the router's network. On the local network it opens the device directly.
 * Outside, it asks for how long, opens the device through the tunnel for that time, and then opens the page.
 */
@Composable
fun OpenWebButton(vm: AppViewModel, ip: String, ports: List<Int>, modifier: Modifier = Modifier.fillMaxWidth()) {
    val context = LocalContext.current
    val needsTunnel = rememberNeedsTunnel(vm)
    var ask by remember { mutableStateOf(false) }
    val fail = { vm.message.value = tr("Cannot open the page.") }
    OutlinedButton(
        onClick = {
            if (needsTunnel) ask = true
            else openInBrowser(context, (if (80 !in ports && 443 in ports) "https" else "http") + "://" + ip, fail)
        },
        modifier = modifier
    ) { Text("Open web page") }
    if (ask) {
        OpenDeviceDialog(
            ip,
            onOpen = { port, minutes ->
                ask = false
                vm.openDevice(ip, port, minutes) { url -> openInBrowser(context, url, fail) }
            },
            onDismiss = { ask = false }
        )
    }
}

/** The openings that are on for [deviceIp] now, with a button to open the page again and one to close it. Only outside the network. */
@Composable
fun OpeningsCard(vm: AppViewModel, deviceIp: String) {
    val context = LocalContext.current
    val outside by vm.outside.collectAsStateWithLifecycle()
    val all by vm.tempOpenings.collectAsStateWithLifecycle()
    val host = vm.activeConn()?.tunnelHost
    LaunchedEffect(outside) { if (outside) vm.loadTempOpenings() }
    val mine = all.filter { it.deviceIp == deviceIp }
    if (outside && !host.isNullOrBlank() && mine.isNotEmpty()) {
        SectionCard("Open from outside") {
            mine.forEach { o ->
                val url = (if (o.devicePort == 443) "https" else "http") + "://" + host + ":" + o.listenPort + "/"
                KeyValue(tr("Address"), "$host:${o.listenPort}")
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { openInBrowser(context, url) { vm.message.value = tr("Cannot open the page.") } },
                        modifier = Modifier.weight(1f)
                    ) { Text("Open in browser") }
                    OutlinedButton(onClick = { vm.closeOpening(o.token) }, modifier = Modifier.weight(1f)) { Text("Close now") }
                }
            }
            Text("It closes by itself when the time set on the router ends.", color = Ui.Muted, fontSize = 12.sp)
        }
    }
}
