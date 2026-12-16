package com.ispmanager.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ispmanager.app.data.HsEntry
import com.ispmanager.app.data.RouterApi
import com.ispmanager.app.data.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@Composable
internal fun HotspotDirectoryTab(vm: AppViewModel, sessions: Boolean) {
    val id by vm.activeId.collectAsStateWithLifecycle()
    val connections by vm.connections.collectAsStateWithLifecycle()
    val outside by vm.outside.collectAsStateWithLifecycle()
    val conn = connections.firstOrNull { it.id == id }?.forMode(outside)
    val owner = LocalLifecycleOwner.current
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    key(conn, outside, sessions) {
        var selected by remember { mutableStateOf(setOf<String>()) }
        var menu by remember { mutableStateOf(emptyList<HsEntry>()) }
        var rows by remember { mutableStateOf<List<HsEntry>>(emptyList()) }
        var error by remember { mutableStateOf<String?>(null) }
        var refresh by remember { mutableStateOf(0) }
        var busy by remember { mutableStateOf(true) }
        var query by remember { mutableStateOf("") }
        var filter by remember { mutableStateOf("All") }
        LaunchedEffect(owner, refresh) {
            if (conn == null) {
                error = tr("No router configured")
                busy = false
                return@LaunchedEffect
            }
            val api = RouterApi(conn)
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var last=0L
                do {
                    busy = true
                    try {
                        if (outside && (conn.tunnelHost.isNullOrBlank() || !com.ispmanager.app.data.PhoneVpn.isUp(context))) {
                            rows = emptyList()
                            error = tr("Waiting for the secure tunnel")
                        } else {
                            val next=api.hotspotDirectoryRows(sessions)
                            val now=android.os.SystemClock.elapsedRealtime()
                            val previous=rows.associateBy{it.id}
                            rows=if(!sessions || last==0L || now<=last) next else next.map { r ->
                                val old=previous[r.id]
                                if(old==null || old.name!=r.name || r.downloaded<old.downloaded || r.uploaded<old.uploaded) r
                                else r.copy(rate="↓ "+com.ispmanager.app.service.wanRate((r.downloaded-old.downloaded)*8000/(now-last))+
                                    " ↑ "+com.ispmanager.app.service.wanRate((r.uploaded-old.uploaded)*8000/(now-last)))
                            }
                            last=now
                            selected=selected.intersect(rows.map{it.id}.toSet())
                            error = null
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = e.message ?: tr("Request failed") }
                    finally { busy = false }
                    if (sessions) delay(10000L)
                } while (sessions)
            }
        }
        val visible = remember(rows, query, filter) {
            rows.filter { it.matches(query) && (filter == "All" || filter == it.status ||
                (filter == "Other accounts" && !it.managed)) }
        }
        if(menu.isNotEmpty() && conn!=null) HsActions(vm,remember(conn){RouterApi(conn)},menu,sessions,outside,
            done={menu=emptyList();selected=emptySet();refresh++},close={menu=emptyList()})
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr(if (sessions) "Online sessions" else "Card list") + "  ${visible.size} / ${rows.size}", modifier = Modifier.weight(1f))
                TextButton(onClick = { refresh++ }, enabled = !busy) { Text(if (busy) "Loading..." else "Refresh") }
            }
            OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true,
                label = { Text(if (sessions) "User, IP, MAC or server" else "Card, profile or batch") },
                modifier = Modifier.fillMaxWidth())
            if (!sessions) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("All","New","Used","Expired","Disabled","Other accounts").forEach { f ->
                        FilterPill(tr(f), filter == f) { filter = f }
                    }
                }
            }
            if(!sessions && selected.isNotEmpty()) Row {
                TextButton(onClick={menu=rows.filter {it.id in selected}}){Text(tr("Manage")+" ("+selected.size+")")}
                TextButton(onClick={selected=emptySet()}){Text("Clear")}
            }
            error?.let { Text(it, color = Ui.Bad, fontSize = 13.sp) }
            if (visible.isEmpty() && !busy && error == null) Text("No matching records.",color = Ui.Muted)
            key(query,filter) {
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom=16.dp)) {
                    items(visible) { r ->
                        SectionCard {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if(!sessions) androidx.compose.material3.Checkbox(checked=r.id in selected,onCheckedChange={
                                    selected=if(it) selected+r.id else selected-r.id
                                })
                                Text(r.name, modifier=Modifier.weight(1f))
                                Text(tr(r.status), color = if (r.status in listOf("Disabled","Expired")) Ui.Bad else Ui.Good, fontSize=13.sp)
                            }
                            if(r.rate.isNotEmpty()) Text(r.rate,color=Ui.Good)
                            TextButton(onClick={menu=listOf(r)}) {Text("Manage")}
                            if (r.profile.isNotBlank()) KeyValue("Profile", r.profile)
                            if (r.batch.isNotBlank()) KeyValue("Batch",r.batch)
                            if (r.validity.isNotBlank()) KeyValue("Validity",r.validity)
                            if (r.server.isNotBlank()) KeyValue("Server",r.server)
                            if (r.address.isNotBlank()) KeyValue("IP",r.address)
                            if (r.mac.isNotBlank()) KeyValue("MAC",r.mac)
                            if (r.uptime.isNotBlank()) KeyValue("Uptime",r.uptime)
                            if (r.remaining.isNotBlank()) KeyValue(if (sessions) "Time left" else "Uptime limit",r.remaining)
                            Text("↓ " + formatBytes(r.downloaded) + "    ↑ " + formatBytes(r.uploaded), color=Ui.Muted, fontSize=13.sp)
                        }
                    }
                }
            }
        }
    }
}
