package com.ispmanager.app.ui

import android.net.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ispmanager.app.MainActivity
import com.ispmanager.app.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

private val modes=listOf("Automatic connection","Local network only","VPN only")

@Composable
fun ConnectionBadge(vm:AppViewModel) {
    val state by vm.routeState.collectAsStateWithLifecycle()
    var details by remember { mutableStateOf(false) }
    val c=vm.activeConn() ?: return
    val issue by vm.subscriberReadIssue.collectAsStateWithLifecycle()
    val dashboardError by vm.dashError.collectAsStateWithLifecycle()
    val latency by vm.routerLatencyMs.collectAsStateWithLifecycle()
    val routed = state == "Local network" || state == "Connected via VPN"
    val degraded = routed && (issue != null || dashboardError != null)
    val label = if (degraded) phrase("تحديث غير مكتمل", "Update incomplete") else tr(state)
    val color = when {
        degraded || state == "Connecting…" -> Ui.Warn
        state == "Local network" -> Ui.Good
        state == "Connected via VPN" -> Color(0xff3185ee)
        else -> Ui.Bad
    }
    OutlinedButton(onClick={details=true}) {
        Column {
            Text("● " + label, color = color)
            if (routed && !degraded) latency?.let {
                Text(phrase("الاستجابة", "Response") + " · " + it + " ms", color = Ui.Muted)
            }
        }
    }
    val mode = vm.routeMode.collectAsStateWithLifecycle().value
    if(details) androidx.compose.material3.AlertDialog(
        onDismissRequest={details=false},
        title={Text(tr("Connection mode"))},
        text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(c.name)
                Text(tr(state),color=color)
                if (degraded) Text(label, color = color)
                val address=when(state){
                    "Local network"->c.host
                    "Connected via VPN"->c.tunnelHost.orEmpty()
                    else->""
                }
                if(address.isNotBlank()) Text(address)
                modes.forEachIndexed { index,label ->
                    OutlinedButton(onClick={details=false;vm.changeRoute(index)},modifier=Modifier.fillMaxWidth()){
                        Text((if(index==mode) "✓ " else "")+tr(label))
                    }
                }
            }
        },
        confirmButton={
            androidx.compose.material3.TextButton(onClick={details=false;vm.retryRoute.value++}) {
                Text(tr("Try again"))
            }
        }
    )
}

@Composable
fun RouteMonitor(vm:AppViewModel) {
    val ctx=LocalContext.current
    val owner=LocalLifecycleOwner.current
    val list by vm.connections.collectAsStateWithLifecycle()
    val id by vm.activeId.collectAsStateWithLifecycle()
    val c=list.firstOrNull{it.id==id} ?: return
    val mode = vm.routeMode.collectAsStateWithLifecycle().value
    val retry = vm.retryRoute.collectAsStateWithLifecycle().value
    var permissionAsked by remember(c.id,mode,retry){ mutableStateOf(false) }
    // A valid local route can outlive a failed subscriber request. Recover even on
    // the subscriber screen, without restarting the session or replaying a write.
    LaunchedEffect(c, mode, retry, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            vm.subscriberReadIssue.collect { issue ->
                if (issue == SubscriberReadIssue.Network) {
                    var pause = 5_000L
                    while (vm.subscriberReadIssue.value == SubscriberReadIssue.Network) {
                        delay(pause)
                        if (!vm.loading.value && vm.subscriberReadIssue.value == SubscriberReadIssue.Network) {
                            vm.refreshQuiet()
                            pause = (pause * 2).coerceAtMost(30_000L)
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(c,mode,retry,owner) {
        val cm=ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val session=try { withContext(Dispatchers.IO){Session(ctx)} } catch(e:CancellationException){throw e} catch(_:Exception){vm.routeState.value="Disconnected";return@LaunchedEffect}
        val pin=c.certFingerprint.orEmpty()
        suspend fun probe(target:RouterConn, reportUnreachable:Boolean=false, binding:RouterConn=c):Boolean {
            return try {
                val actual=RouterApi(target,4,2,retryReads=false).identity().serial
                val known=session.knownBoard(pin)
                if(known!=null && !known.equals(actual,true)) false
                else if(!withContext(Dispatchers.IO){session.permitsRouter(binding,actual)}) false else {
                    if(known==null && !actual.isNullOrBlank()) session.rememberBoard(pin,actual)
                    true
                }
            } catch(e:CancellationException){throw e}
            catch(e:RouterUnreachable){if(reportUnreachable) throw e else false}
            catch(_:Exception){false}
        }
        fun fingerprint()=routeFingerprint(cm.allNetworks.filter {
            cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)==true
        }.associate { n -> n.toString() to cm.getLinkProperties(n)?.linkAddresses.orEmpty().map{it.toString()} })
        fun current()=vm.activeConn()==c && vm.routeMode.value==mode && vm.retryRoute.value==retry
        suspend fun choose(physical:String):String {
            // An old LAN-only record may lack both fields. Allow identity discovery only.
            fun canProbe()=if(c.tunnelHost.isNullOrBlank() && session.knownBoard(pin)==null)
                session.hasActiveLicence() else session.permitsRouter(c)
            if(!withContext(Dispatchers.IO){canProbe()}) {
                val auth=session.token ?: return "Licence unavailable"
                withContext(Dispatchers.IO){
                    val response=ServerApi.licenceResponse(auth)
                    if(!session.cacheLicences(auth,response))session.invalidateLicences(auth)
                }
                if(!withContext(Dispatchers.IO){canProbe()}) return "Licence unavailable"
            }
            if(!c.useHttps || pin.isBlank()) return "Verify HTTPS in router settings"
            val hasLan = cm.allNetworks.any { network ->
                val caps = cm.getNetworkCapabilities(network)
                caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }
            val lan = localSnmpNetwork(ctx)
            if(localRouteReady(mode,c.host.isNotBlank() && c.host!=c.tunnelHost,hasLan) {
                    probe(c,reportUnreachable=true)
                }) {
                if(!current() || physical!=fingerprint())return "Disconnected"
                withContext(Dispatchers.IO){runCatching { if(PhoneVpn.isUp(ctx)) PhoneVpn.down(ctx) }}
                // Only a network present throughout the router identity check can host receiver logins.
                vm.verifiedLan = lan?.takeIf { it == localSnmpNetwork(ctx) }?.let { c to it }
                return "Local network"
            }
            if(mode==1) return "Disconnected"
            val ip=c.tunnelHost?.takeIf{it.isNotBlank()} ?: withContext(Dispatchers.IO){PhoneVpn.routerTunnelIp(session,session.knownBoard(pin))}
                ?: return "No linked router"
            val binding=c.copy(tunnelHost=ip)
            if(!withContext(Dispatchers.IO){session.permitsRouter(binding)}) return "Licence unavailable"
            if(!current() || physical!=fingerprint())return "Disconnected"
            if(VpnService.prepare(ctx)!=null) {
                if(!permissionAsked) {
                    permissionAsked=true
                    (ctx as? MainActivity)?.requestVpnPermission { if(it) vm.retryRoute.value++ }
                }
                return "VPN permission required"
            }
            withContext(Dispatchers.IO){PhoneVpn.up(ctx,session)}
            for(i in 0..2) {
                if(i>0) delay(900)
                if(probe(c.copy(host=ip),binding=binding)) {
                    if(!current() || physical!=fingerprint())return "Disconnected"
                    if(ip!=c.tunnelHost) vm.setTunnelHost(c.id,ip)
                    return "Connected via VPN"
                }
            }
            return "Disconnected"
        }
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val events=kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
            val callback=object:ConnectivityManager.NetworkCallback(){
                override fun onAvailable(network:Network){events.trySend(Unit)}
                override fun onLost(network:Network){events.trySend(Unit)}
                override fun onLinkPropertiesChanged(network:Network,linkProperties:LinkProperties){events.trySend(Unit)}
            }
            val watching=runCatching { cm.registerNetworkCallback(NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),callback) }.isSuccess
            try {
            var last=""
            var next=0L
            while(isActive) {
                val physical=fingerprint()
                if(vm.routeState.value=="Connected via VPN" && !withContext(Dispatchers.IO){PhoneVpn.isUp(ctx)}) next=0L
                val now=android.os.SystemClock.elapsedRealtime()
                if(physical!=last || now>=next) {
                    val old=vm.routeState.value
                    if(next==0L || physical!=last) vm.routeState.value="Connecting…"
                    val result=try { choose(physical) } catch(e:CancellationException){throw e} catch(_:Exception){"Disconnected"}
                    ensureActive()
                    if(!current()) return@repeatOnLifecycle
                    if(physical!=fingerprint()){
                        vm.routeState.value="Connecting…"
                        next=0L
                        delay(350L)
                        continue
                    }
                    val changed=result!=old || vm.routeState.value=="Connecting…"
                    vm.routeState.value=result
                    if(changed && result in listOf("Local network","Connected via VPN")) vm.beginSession(result=="Connected via VPN")
                    last=physical
                    next=android.os.SystemClock.elapsedRealtime()+if(result=="Disconnected") 10000L else 30000L
                }
                val waitMs=routePollDelay(watching,vm.routeState.value=="Connected via VPN",next-android.os.SystemClock.elapsedRealtime())
                if(withTimeoutOrNull(waitMs){events.receive()}!=null) delay(350L)
            }
            } finally {
                if(watching) runCatching { cm.unregisterNetworkCallback(callback) }
                events.close()
            }
        }
    }
}
