package com.ispmanager.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.MainActivity
import com.ispmanager.app.data.PhoneVpn
import com.ispmanager.app.data.RouterApi
import com.ispmanager.app.data.ServerException
import com.ispmanager.app.data.Session
import com.ispmanager.app.data.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shown when the app opens: is the phone inside the router's network or outside it?
 * Inside, the app talks to the router directly. Outside, the secure tunnel is turned on
 * automatically and the app reaches the router through it.
 *
 * [auto] repeats the last answer without asking, when the person turned the question off.
 */
@Composable
fun StartScreen(vm: AppViewModel, auto: Boolean, onReady: () -> Unit) {
    val context = LocalContext.current
    val session = remember { Session(context) }
    val scope = rememberCoroutineScope()
    val outsideNow by vm.outside.collectAsStateWithLifecycle()
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var canForce by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf(vm.askAtStart()) }

    fun goInside() {
        scope.launch {
            busy = true
            error = null
            // The tunnel is not needed on the local network: turn it off quietly.
            withContext(Dispatchers.IO) {
                try { if (PhoneVpn.isUp(context)) PhoneVpn.down(context) } catch (e: Exception) { /* leave it as it is */ }
            }
            vm.beginSession(false)
            onReady()
        }
    }

    fun connectOutside() {
        val conn = vm.activeConn()
        if (conn == null) {
            error = tr("Add a router first.")
            return
        }
        scope.launch {
            busy = true
            error = null
            canForce = false
            try {
                progress = tr("Starting the secure tunnel…")
                withContext(Dispatchers.IO) { PhoneVpn.up(context, session) }
                var ip = conn.tunnelHost
                if (ip.isNullOrBlank()) {
                    progress = tr("Looking for the router…")
                    ip = withContext(Dispatchers.IO) { PhoneVpn.routerTunnelIp(session) }
                    if (ip == null) {
                        error = tr("No linked router was found on your account. Open the app once inside the network to link the router.")
                        return@launch
                    }
                    vm.setTunnelHost(conn.id, ip)
                }
                progress = tr("Checking the router…")
                val probe = conn.copy(host = ip, tunnelHost = null)
                var reached = false
                var last = ""
                var round = 0
                while (!reached && round < 5) {
                    try {
                        RouterApi(probe).systemSummary()
                        reached = true
                    } catch (e: Exception) {
                        last = e.message.orEmpty()
                        round++
                        delay(1500)
                    }
                }
                if (reached) {
                    vm.beginSession(true)
                    onReady()
                } else {
                    error = tr("The tunnel is on, but the router did not answer: %s", last)
                    canForce = true
                }
            } catch (e: ServerException) {
                error = tr(e.message ?: "Could not reach the server")
            } catch (e: Exception) {
                error = tr("Could not start the connection")
            } finally {
                busy = false
            }
        }
    }

    // A plain startActivityForResult via MainActivity: the androidx ActivityResultContracts launcher
    // crashes in this activity (see MainActivity.requestVpnPermission).
    fun goOutside() {
        val activity = context as? MainActivity
        if (activity == null) {
            connectOutside()
            return
        }
        activity.requestVpnPermission { granted ->
            if (granted) connectOutside() else error = tr("Permission to use the VPN was not granted")
        }
    }

    LaunchedEffect(Unit) {
        if (auto && !vm.askAtStart() && vm.activeConn() != null) {
            if (vm.lastOutside()) goOutside() else goInside()
        }
    }

    Column(
        Modifier.fillMaxSize().background(Ui.Page).verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Text("Where are you now?", fontSize = 26.sp, fontWeight = FontWeight.ExtraBold, color = Ui.Text)
        Spacer(Modifier.height(6.dp))
        Text("Choose how the app reaches your router.", color = Ui.Muted, fontSize = 14.sp)
        Spacer(Modifier.height(20.dp))
        ChoiceCard(
            Icons.Filled.Wifi, "Inside the network",
            "Connects straight to the router on your local network.",
            enabled = !busy, selected = !outsideNow
        ) { goInside() }
        Spacer(Modifier.height(12.dp))
        ChoiceCard(
            Icons.Filled.Public, "Outside the network",
            "Turns on the secure tunnel by itself, then connects to the router.",
            enabled = !busy, selected = outsideNow
        ) { goOutside() }
        if (busy) {
            Spacer(Modifier.height(20.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                Text(progress.ifBlank { tr("Connecting…") }, color = Ui.Muted, fontSize = 13.sp)
            }
        }
        error?.let {
            Spacer(Modifier.height(16.dp))
            Text(it, color = Ui.Bad, fontSize = 13.sp)
        }
        if (canForce && !busy) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = { vm.beginSession(true); onReady() }, modifier = Modifier.fillMaxWidth()) {
                Text("Continue anyway")
            }
        }
        Spacer(Modifier.height(24.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Ask me every time the app opens", fontSize = 14.sp, color = Ui.Text)
                Text("When off, the app repeats your last answer.", color = Ui.Muted, fontSize = 12.sp)
            }
            Switch(checked = ask, onCheckedChange = { ask = it; vm.setAskAtStart(it) })
        }
    }
}

@Composable
private fun ChoiceCard(icon: ImageVector, title: String, text: String, enabled: Boolean, selected: Boolean, onClick: () -> Unit) {
    Surface(
        color = Ui.Card,
        shape = RoundedCornerShape(20.dp),
        shadowElevation = if (Ui.dark) 0.dp else 1.dp,
        border = androidx.compose.foundation.BorderStroke(if (selected) 2.dp else 1.dp, if (selected) Ui.Primary else Ui.Line),
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick)
    ) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(icon, contentDescription = null, tint = Ui.Primary)
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Ui.Text)
                Text(text, color = Ui.Muted, fontSize = 13.sp)
            }
        }
    }
}
