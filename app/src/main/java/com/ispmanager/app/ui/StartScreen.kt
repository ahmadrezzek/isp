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

private val modes=listOf("Automatic connection","Local network only","VPN only")

@Composable
fun ConnectionBadge(vm:AppViewModel) {
    val state by vm.routeState.collectAsStateWithLifecycle()
    var details by remember { mutableStateOf(false) }
    val c=vm.activeConn() ?: return
    val color=when(state){"Local network"->Ui.Good;"Connected via VPN"->Color(0xff3185ee);"Connecting…"->Color(0xffcf8700);else->Ui.Bad}
    val latency by vm.routerLatencyMs.collectAsStateWithLifecycle()
    OutlinedButton(onClick={details=true}) {
        Column {
            Text("● "+tr(state),color=color)
            if(state=="Local network" || state=="Connected via VPN")
                latency?.let { Text("Ping · "+it+" ms",color=Ui.Muted) }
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
    LaunchedEffect(c,mode,retry,owner) {
        val cm=ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val session=try { withContext(Dispatchers.IO){Session(ctx)} } catch(e:CancellationException){throw e} catch(_:Exception){vm.invalidateRoute("Disconnected");return@LaunchedEffect}
        val pin=c.certFingerprint.orEmpty()
        suspend fun probe(target:RouterConn, reportUnreachable:Boolean=false, binding:RouterConn=c):Boolean {
            return try {
                val actual=RouterApi(target,4,2).identity().serial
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
            fun valid()=current() && physical==fingerprint()
            if(!valid())return "Disconnected"
            // An old LAN-only record may lack both fields. Allow identity discovery only.
            fun canProbe()=if(c.tunnelHost.isNullOrBlank() && session.knownBoard(pin)==null)
                session.hasActiveLicence() else session.permitsRouter(c)
            if(!withContext(Dispatchers.IO){canProbe()}) {
                val auth=session.token ?: return "Licence unavailable"
                withContext(Dispatchers.IO){
                    val grants=ServerApi.licenceResponse(auth).getJSONArray("licences")
                    if(session.token==auth)session.licenceTokens=grants.toString()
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
            if(localRouteReady(mode,c.host.isNotBlank() && c.host!=c.tunnelHost,hasLan) {
                    valid() && probe(c,reportUnreachable=true)
                }) {
                if(!current() || physical!=fingerprint())return "Disconnected"
                withContext(Dispatchers.IO){runCatching { if(PhoneVpn.isUp(ctx)) PhoneVpn.down(ctx) }}
                return "Local network"
            }
            if(mode==1 || !valid()) return "Disconnected"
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
            withContext(Dispatchers.IO){if(!PhoneVpn.isUp(ctx)) PhoneVpn.up(ctx,session)}
            val ready=verifyTunnelRoute(
                current={valid()},
                tunnelUp={withContext(Dispatchers.IO){PhoneVpn.isUp(ctx)}}
            ) { probe(c.copy(host=ip),binding=binding) }
            if(ready) {
                if(ip!=c.tunnelHost) vm.setTunnelHost(c.id,ip)
                return "Connected via VPN"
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
                    if(next==0L || physical!=last) vm.invalidateRoute("Connecting…")
                    val result=try { choose(physical) } catch(e:CancellationException){throw e} catch(_:Exception){"Disconnected"}
                    ensureActive()
                    if(!current()) return@repeatOnLifecycle
                    if(physical!=fingerprint()){
                        vm.invalidateRoute("Connecting…")
                        next=0L
                        delay(350L)
                        continue
                    }
                    val changed=result!=old || vm.routeState.value=="Connecting…"
                    if(result=="Local network" || result=="Connected via VPN") {
                        vm.routeState.value=result
                        if(changed) vm.beginSession(result=="Connected via VPN")
                    } else vm.invalidateRoute(result)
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
