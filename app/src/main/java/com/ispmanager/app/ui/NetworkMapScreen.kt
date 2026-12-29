package com.ispmanager.app.ui

import android.graphics.Paint
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ispmanager.app.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.UUID

private data class MapLive(val rootUp: Boolean = false, val ips: Map<String, Boolean> = emptyMap(), val sectors: Set<String> = emptySet(), val receivers: Set<String> = emptySet(), val evidence: Map<String,DoctorReach> = emptyMap(), val completedAt: Long = 0L, val checkFailed:Boolean=false)

@Composable
internal fun NetworkMapScreen(vm: AppViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val routerId by vm.activeId.collectAsStateWithLifecycle()
    val route by vm.routeState.collectAsStateWithLifecycle()
    val accountScope = context.accountFile("map")
    val id = routerId
    if (id == null) {
        Column { Bar(phrase("خريطة الشبكة", "Network map"), onBack); Text(phrase("لا يوجد راوتر", "No router selected")) }
        return
    }
    key(accountScope, id) {
        val store = remember { NetworkMapStore(context, id) }
        var towers by remember { mutableStateOf(store.towers()) }
        var sectors by remember { mutableStateOf(store.sectors()) }
        var receivers by remember { mutableStateOf(store.receivers()) }
        var showReceivers by rememberSaveable { mutableStateOf(true) }
        var refresh by remember { mutableIntStateOf(0) }
        var live by remember { mutableStateOf(MapLive()) }
        var editMode by rememberSaveable { mutableStateOf(false) }
        var full by rememberSaveable { mutableStateOf(false) }
        var technician by rememberSaveable { mutableStateOf(false) }
        var doctor by rememberSaveable { mutableStateOf(false) }
        var snmpEvidence by remember { mutableStateOf<List<DoctorSnmpEvidence>>(emptyList()) }
        var snmpNetworkHandle by remember { mutableStateOf<Long?>(null) }
        val outside by vm.outside.collectAsStateWithLifecycle()
        val localSnmp = route == "Local network" && !outside
        val targets = remember(towers, sectors, receivers, id) {
            val rows = mutableListOf<SnmpTarget>()
            vm.activeConn()?.let { rows += SnmpTarget(it.name, it.host) }
            towers.forEach { t ->
                rows += SnmpTarget(t.txName,t.txIp)
                rows += SnmpTarget(t.rxName,t.rxIp)
                if (t.towerIp.isNotBlank()) rows += SnmpTarget(t.name,t.towerIp)
            }
            sectors.forEach { rows += SnmpTarget(it.name,it.key.substringAfter('|')) }
            receivers.forEach { rows += SnmpTarget(it.name,it.host) }
            rows.filter { snmpPrivateIp(it.host) }.distinctBy { it.host }
        }
        val owner = LocalLifecycleOwner.current
        LaunchedEffect(localSnmp,owner) {
            snmpEvidence=emptyList();snmpNetworkHandle=null
            if(localSnmp) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try{
                    while(isActive){
                        val handle=localSnmpNetwork(context)?.networkHandle
                        if(handle!=snmpNetworkHandle){
                            snmpEvidence=emptyList();snmpNetworkHandle=handle
                        }
                        delay(500)
                    }
                }finally{snmpEvidence=emptyList();snmpNetworkHandle=null}
            }
        }
        val connected = route == "Local network" || route == "Connected via VPN"
        LaunchedEffect(towers, route, owner, refresh) {
            live = MapLive()
            if (!connected) return@LaunchedEffect
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    while (isActive) {
                        val api = vm.connectedApi()
                        if (api == null) { live = MapLive(checkFailed=true); delay(3000); continue }
                        val result = try {
                            val watches = api.watchLists()
                            val rows = watches.first.map(MapSector::from)
                            val comments = try { api.secretComments() }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { null }
                            val found = if (comments != null) mapReceivers(rows, watches.second, comments) else {
                                // Preserve names and assignments when PPP read permission is unavailable.
                                val prior = receivers.associateBy { it.key }
                                val current = mapReceivers(rows, watches.second, emptyList()).map { r ->
                                    prior[r.key]?.copy(up = r.up) ?: r
                                }
                                (current + receivers.filter { old -> current.none { it.key == old.key } }.map { it.copy(up = false) })
                            }
                            if (vm.activeId.value != id || context.accountFile("map") != accountScope || vm.connectedApi() !== api) {
                                live = MapLive(); delay(3000); continue
                            }
                            sectors = rows.map { it.copy(up = false) }
                            receivers = found.map { it.copy(up = false) }
                            store.cacheSectors(sectors)
                            store.cacheReceivers(receivers)
                            val evidence = mutableMapOf(MAP_ROOT to DoctorReach.UP)
                            watches.first.groupBy { MapSector.from(it).key }.forEach { (key, entries) ->
                                evidence["sector:"+key] = doctorNetwatch(entries.map{it.status})
                            }
                            watches.second.groupBy { it.user+"|"+it.host }.forEach { (key, entries) ->
                                evidence["receiver:"+key] = doctorNetwatch(entries.map{it.status})
                            }
                            val sectorUp = rows.filter { it.up }.map { it.key }.toSet()
                            val receiverUp = found.filter { it.up }.map { it.key }.toSet()
                            // Publish names immediately, independently of the slower backhaul ping batch.
                            live = MapLive(true, live.ips, sectorUp, receiverUp)
                            val addresses = towers.flatMap { listOf(it.txIp, it.rxIp, it.towerIp) }
                                .filter(::mapIpv4).distinct()
                            val gate = Semaphore(4)
                            val ips = coroutineScope {
                                addresses.map { ip -> async {
                                    ip to gate.withPermit {
                                        try { val reply=api.ping(ip, 2); if(reply.received>0) DoctorReach.UP else if(reply.sent>0) DoctorReach.DOWN else DoctorReach.UNKNOWN }
                                        catch (e: CancellationException) { throw e }
                                        catch (_: Exception) { DoctorReach.UNKNOWN }
                                    }
                                } }.awaitAll().toMap()
                            }
                            if (vm.activeId.value != id || context.accountFile("map") != accountScope || vm.connectedApi() !== api) {
                                live = MapLive(); delay(3000); continue
                            }
                            towers.forEach { t ->
                                evidence["tx:"+t.id]=ips[t.txIp] ?: DoctorReach.UNKNOWN
                                evidence["rx:"+t.id]=ips[t.rxIp] ?: DoctorReach.UNKNOWN
                                // A tower without its own IP is a grouping node, not another independent test.
                                if(t.towerIp.isNotBlank()) evidence["tower:"+t.id]=ips[t.towerIp] ?: DoctorReach.UNKNOWN
                            }
                            MapLive(true, ips.mapValues{it.value==DoctorReach.UP}, sectorUp, receiverUp, evidence,
                                android.os.SystemClock.elapsedRealtime())
                        } catch (e: CancellationException) { throw e }
                          catch (_: Exception) { MapLive(checkFailed=true) }
                        live = result
                        delay(15000)
                    }
                } finally { live = MapLive() }
            }
        }
        val rootLabel = phrase("مركز الشبكة", "Network center") + "\n" + (vm.activeConn()?.name ?: "MikroTik")
        val layout = remember(rootLabel, towers, sectors, receivers, showReceivers) {
            networkMapLayout(rootLabel, towers, sectors, if (showReceivers) receivers else emptyList())
        }
        val status = if (connected) live else MapLive()
        val towerById = remember(towers) { towers.associateBy { it.id } }
        fun up(node: MapNode): Boolean {
            if (!status.rootUp) return false
            val tid = node.id.substringAfter(':')
            val t = towerById[tid]
            return when (node.kind) {
                MapKind.ROOT -> true
                MapKind.TX -> t != null && status.ips[t.txIp] == true
                MapKind.RX -> t != null && status.ips[t.rxIp] == true
                MapKind.TOWER -> t != null && status.ips[t.towerIp.ifBlank { t.rxIp }] == true
                MapKind.SECTOR -> tid in status.sectors
                MapKind.RECEIVER -> tid in status.receivers
            }
        }
        Column(Modifier.fillMaxSize()) {
            if (!full || editMode) Bar(phrase("خريطة الشبكة", "Network map"), onBack = {
                if (doctor) doctor = false else if (technician) technician = false else if (editMode) editMode = false else onBack()
            }, actions = {
                if (!editMode && !technician && !doctor) TextButton(onClick = { refresh++ }) { Text(phrase("تحديث", "Refresh")) }
                if (!editMode && !technician) TextButton(onClick = { doctor = !doctor; full = false }) {
                    Text(if(doctor)phrase("الخريطة","Map") else phrase("تشخيص","Doctor"))
                }
                if (!editMode && !doctor) TextButton(onClick = { technician = !technician; full = false }) {
                    Text(if (technician) phrase("الخريطة","Map") else phrase("الفني","Tech"))
                }
                TextButton(onClick = { editMode = !editMode; technician = false; doctor = false; full = false }) {
                    Text(if (editMode) phrase("الخريطة", "Map") else phrase("إعداد", "Edit"))
                }
            })
            if (doctor) {
                val allDevices = remember(rootLabel,towers,sectors,receivers) { networkMapLayout(rootLabel,towers,sectors,receivers) }
                val groups = towers.filter{it.towerIp.isBlank()}.map{"tower:"+it.id}.toSet()
                val nodeHosts=buildMap {
                    vm.activeConn()?.let{put(MAP_ROOT,it.host)}
                    towers.forEach{t->
                        put("tx:"+t.id,t.txIp);put("rx:"+t.id,t.rxIp)
                        if(t.towerIp.isNotBlank())put("tower:"+t.id,t.towerIp)
                    }
                    sectors.forEach{put("sector:"+it.key,it.key.substringAfter('|'))}
                    receivers.forEach{put("receiver:"+it.key,it.host)}
                }
                NetworkDoctorPanel(allDevices,status.evidence,groups,status.completedAt,status.checkFailed,connected,{refresh++},
                    snmpEvidence,if(localSnmp && localSnmpNetwork(context)?.networkHandle==snmpNetworkHandle)snmpNetworkHandle else null,nodeHosts)
            } else if (technician) {
                LocalSnmpPanel(targets, localSnmp, onEvidence={reading->
                    if(vm.routeState.value=="Local network" && !vm.outside.value && vm.activeId.value==id &&
                        context.accountFile("map")==accountScope && localSnmpNetwork(context)?.networkHandle==reading.networkHandle){
                        if(snmpNetworkHandle!=reading.networkHandle){
                            snmpEvidence=emptyList();snmpNetworkHandle=reading.networkHandle
                        }
                        snmpEvidence=(listOf(reading)+snmpEvidence.filter{it.target.host!=reading.target.host}).take(32)
                    }
                }) {
                    vm.routeState.value == "Local network" && !vm.outside.value &&
                        vm.activeId.value == id && context.accountFile("map") == accountScope
                }
            } else if (editMode) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(phrase("إظهار الصحون المستقبلة", "Show receiver dishes"), modifier = Modifier.weight(1f))
                    Switch(checked = showReceivers, onCheckedChange = { showReceivers = it })
                }
                MapSetup(towers, sectors) { updated ->
                    if (vm.activeId.value == id && context.accountFile("map") == accountScope) {
                        store.save(updated); towers = updated
                    }
                }
            } else {
                MapViewport(layout, ::up, full, onFull = { full = !full }, modifier = Modifier.weight(1f))
                if (!full) Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.Center) {
                    Text("● " + phrase("متصل", "Connected"), color = Ui.Good)
                    Spacer(Modifier.width(24.dp))
                    Text("● " + phrase("غير متصل", "Not connected"), color = Ui.Bad)
                }
            }
        }
    }
}

@Composable
internal fun MapViewport(layout: MapLayout, up: (MapNode) -> Boolean, full: Boolean, onFull: () -> Unit, modifier: Modifier = Modifier,
    graphEdges: List<Pair<String,String>> = emptyList(), nodeTint: ((MapNode)->Color)? = null, graphMode:Boolean=false) {
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var manualScale by rememberSaveable { mutableFloatStateOf(0f) }
    var px by rememberSaveable { mutableFloatStateOf(0f) }
    var py by rememberSaveable { mutableFloatStateOf(0f) }
    val density = LocalDensity.current.density
    val fit = minOf((viewport.width - 24 * density).coerceAtLeast(1f) / layout.width,
        (viewport.height - 24 * density).coerceAtLeast(1f) / layout.height, density * 1.4f).coerceAtLeast(0.0001f)
    val scale = if (manualScale == 0f) maxOf(fit, density * .7f) else manualScale
    val center = Offset(viewport.width / 2f, viewport.height / 2f)
    LaunchedEffect(layout, viewport) {
        if (manualScale == 0f && viewport.height > 0) {
            py = ((layout.height * scale - viewport.height) / 2f + 12f * density).coerceAtLeast(0f)
        }
    }
    fun zoom(factor: Float, anchor: Offset = center, pan: Offset = Offset.Zero) {
        val next = (scale * factor).coerceIn(fit * .25f, maxOf(fit * 5f, density * 5f))
        val ratio = next / scale
        px = (px + center.x - anchor.x) * ratio + anchor.x - center.x + pan.x
        py = (py + center.y - anchor.y) * ratio + anchor.y - center.y + pan.y
        manualScale = next
    }
    // Pointer coroutines read fresh transform state without restarting mid-pinch.
    val zoomAction by rememberUpdatedState<(Float, Offset, Offset) -> Unit>({ z, a, p -> zoom(z, a, p) })
    val nodes = remember(layout) { layout.nodes.associateBy { it.id } }
    val line = Ui.Off.copy(alpha = .65f)
    val ink = Ui.Text
    val good = Ui.Good
    val bad = Ui.Bad
    Box(modifier.fillMaxWidth().clipToBounds().onSizeChanged { viewport = it }) {
        Canvas(Modifier.fillMaxSize()
            .pointerInput(Unit) { detectTransformGestures { centroid, pan, z, _ -> zoomAction(z, centroid, pan) } }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { zoomAction(1.5f, it, Offset.Zero) }) }) {
            withTransform({
                translate(center.x - layout.width * scale / 2f + px, center.y - layout.height * scale / 2f + py)
                scale(scale, scale, pivot = Offset.Zero)
            }) {
                graphEdges.forEach { (from,to) ->
                    val a=nodes[from]
                    val b=nodes[to]
                    if(a!=null && b!=null)drawLine(line,Offset(a.x,a.y),Offset(b.x,b.y),2f)
                }
                layout.nodes.forEach { n ->
                    val p = nodes[n.parent] ?: return@forEach
                    val start = Offset(p.x, p.y + 38f)
                    val end = Offset(n.x, n.y - 20f)
                    val path = Path().apply {
                        moveTo(start.x, start.y); lineTo(start.x, (start.y + end.y) / 2f)
                        lineTo(end.x, (start.y + end.y) / 2f); lineTo(end.x, end.y)
                    }
                    drawPath(path, line, style = Stroke(1.6f, pathEffect = if (n.kind == MapKind.RX || n.kind == MapKind.RECEIVER && p.kind == MapKind.SECTOR) PathEffect.dashPathEffect(floatArrayOf(5f, 5f)) else null))
                }
                layout.nodes.forEach { n ->
                    val at = Offset(n.x, n.y)
                    val tint = nodeTint?.invoke(n) ?: if (up(n)) good else bad
                    when (n.kind) {
                        MapKind.ROOT -> {
                            drawRoundRect(tint, Offset(n.x-27,n.y-12), Size(54f,24f), androidx.compose.ui.geometry.CornerRadius(4f))
                            repeat(5) { i -> drawCircle(Ui.Card, 2f, Offset(n.x-17+i*8f,n.y)) }
                        }
                        MapKind.TOWER -> {
                            val p = Path().apply { moveTo(n.x,n.y-18); lineTo(n.x-15,n.y+18); lineTo(n.x+15,n.y+18); close() }
                            drawPath(p,tint,style=Stroke(3f))
                            drawLine(tint, Offset(n.x-9,n.y+4), Offset(n.x+9,n.y+4),2f)
                        }
                        MapKind.TX, MapKind.RX, MapKind.RECEIVER -> {
                            drawArc(tint, 20f, 170f, true, Offset(n.x-15,n.y-15), Size(30f,30f))
                            drawLine(tint, at, Offset(n.x+11,n.y-13),3f)
                            drawLine(tint, Offset(n.x,n.y+10), Offset(n.x,n.y+18),3f)
                            drawLine(tint, Offset(n.x-9,n.y+18), Offset(n.x+9,n.y+18),3f)
                        }
                        MapKind.SECTOR -> drawRoundRect(tint, Offset(n.x-8,n.y-17), Size(16f,34f), androidx.compose.ui.geometry.CornerRadius(4f))
                    }
                    drawIntoCanvas { canvas ->
                        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = ink.toArgb(); textSize = 14f }
                        val text = StaticLayout.Builder.obtain(n.name,0,n.name.length,paint,146)
                            .setAlignment(Layout.Alignment.ALIGN_CENTER).setMaxLines(2)
                            .setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build()
                        val native = canvas.nativeCanvas
                        native.save(); native.translate(n.x-73f,n.y+21f); text.draw(native); native.restore()
                    }
                }
            }
        }
        Column(Modifier.align(Alignment.BottomEnd).padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            FilledTonalButton(onClick = { zoom(1.25f) }, contentPadding = PaddingValues(8.dp)) { Text("+") }
            FilledTonalButton(onClick = { zoom(.8f) }, contentPadding = PaddingValues(8.dp)) { Text("−") }
            FilledTonalButton(onClick = { manualScale = fit; px = 0f; py = 0f }) { Text(phrase("الكل","Fit")) }
            if(!graphMode) FilledTonalButton(onClick = {
                val root = nodes[MAP_ROOT] ?: return@FilledTonalButton
                manualScale = maxOf(scale, density)
                px = (layout.width/2f-root.x)*manualScale
                py = (layout.height/2f-root.y)*manualScale
            }) { Text(phrase("المركز","Center")) }
            if(!graphMode) FilledTonalButton(onClick = onFull) { Text(if(full) phrase("رجوع","Exit") else "⛶") }
        }
    }
}

@Composable
private fun MapSetup(towers: List<MapTower>, sectors: List<MapSector>, onSave: (List<MapTower>) -> Unit) {
    var editor by remember { mutableStateOf<MapTower?>(null) }
    var deleting by remember { mutableStateOf<MapTower?>(null) }
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Button(onClick = {
            editor = MapTower(UUID.randomUUID().toString(),"",MAP_ROOT,phrase("مرسل","TX"),"",phrase("مستقبل","RX"),"")
        }, enabled = towers.size < MAX_MAP_TOWERS, modifier = Modifier.fillMaxWidth()) { Text(phrase("إضافة برج","Add tower")) }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(towers, key = { it.id }) { t ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(t.name)
                        Text(t.txName + " → " + t.rxName, color = Ui.Muted, fontSize = 12.sp)
                    }
                    TextButton(onClick = { editor = t }) { Text(phrase("تعديل","Edit")) }
                    TextButton(onClick = { deleting = t }, enabled = towers.none { it.parent == t.id }) { Text(phrase("حذف","Delete")) }
                }
            }
        }
        Text(phrase("السكترات غير المعينة تظهر تحت المركز. حذف برج متاح بعد نقل الأبراج التابعة له.","Unassigned sectors appear under the center. Move child towers before deleting a tower."), color = Ui.Muted, fontSize = 12.sp)
    }
    editor?.let { t -> MapTowerDialog(t, towers, sectors, onClose = { editor = null }) { updated ->
        onSave(saveMapTower(towers, updated)); editor = null
    } }
    deleting?.let { t ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text(phrase("حذف البرج؟","Delete tower?")) },
            text = { Text(phrase("يحذف من الخريطة فقط، دون تعديل الراوتر.","Only removes it from the map, not the router.")) },
            confirmButton = { TextButton(onClick = {
                if (towers.none { it.parent == t.id }) onSave(towers.filterNot { it.id == t.id })
                deleting = null
            }) { Text(phrase("حذف","Delete")) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(phrase("إلغاء","Cancel")) } })
    }
}

@Composable
private fun MapTowerDialog(original: MapTower, towers: List<MapTower>, sectors: List<MapSector>, onClose: () -> Unit, onSave: (MapTower) -> Unit) {
    var t by remember(original.id) { mutableStateOf(original) }
    var parentMenu by remember { mutableStateOf(false) }
    val parents = towers.filter { mapParentAllowed(towers,t.id,it.id) }
    val valid = t.name.isNotBlank() && t.txName.isNotBlank() && t.rxName.isNotBlank() &&
        mapIpv4(t.txIp) && mapIpv4(t.rxIp) && t.txIp != t.rxIp && (t.towerIp.isBlank() || mapIpv4(t.towerIp)) &&
        mapParentAllowed(towers,t.id,t.parent)
    AlertDialog(onDismissRequest = onClose, title = { Text(phrase("إعداد البرج","Tower setup")) },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                @Composable fun field(value: String, label: String, change: (String) -> Unit) {
                    OutlinedTextField(value, { change(it.take(80)) }, modifier=Modifier.fillMaxWidth(), label={Text(label)}, singleLine=true)
                }
                field(t.name,phrase("اسم البرج","Tower name")) { t=t.copy(name=it) }
                Text(phrase("مصدر الربط","Upstream"))
                Box {
                    OutlinedButton(onClick = { parentMenu = true }) {
                        Text(towers.firstOrNull { it.id == t.parent }?.name ?: phrase("مركز الشبكة","Network center"))
                    }
                    DropdownMenu(expanded = parentMenu, onDismissRequest = { parentMenu = false }) {
                        DropdownMenuItem(text={Text(phrase("مركز الشبكة","Network center"))},onClick={t=t.copy(parent=MAP_ROOT);parentMenu=false})
                        parents.forEach { p -> DropdownMenuItem(text={Text(p.name)},onClick={t=t.copy(parent=p.id);parentMenu=false}) }
                    }
                }
                field(t.txName,phrase("اسم المرسل","TX name")) { t=t.copy(txName=it) }
                field(t.txIp,phrase("IP المرسل","TX IPv4")) { t=t.copy(txIp=it.trim()) }
                field(t.rxName,phrase("اسم المستقبل","RX name")) { t=t.copy(rxName=it) }
                field(t.rxIp,phrase("IP المستقبل","RX IPv4")) { t=t.copy(rxIp=it.trim()) }
                field(t.towerIp,phrase("IP البرج (اختياري)","Tower IPv4 (optional)")) { t=t.copy(towerIp=it.trim()) }
                Text(phrase("دون IP مستقل، حالة البرج هي حالة المستقبل.","Without a separate IP, the tower uses the RX status."),color=Ui.Muted,fontSize=12.sp)
                Text(phrase("السكترات التابعة","Sectors"))
                sectors.forEach { s ->
                    val other = towers.firstOrNull { it.id != t.id && s.key in it.sectors }
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Checkbox(checked=s.key in t.sectors,onCheckedChange={ selected ->
                            t=t.copy(sectors=if(selected)t.sectors+s.key else t.sectors-s.key)
                        })
                        Text(s.name + (other?.let { " · "+it.name } ?: ""))
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled=valid,onClick={onSave(t.copy(name=t.name.trim(),txName=t.txName.trim(),rxName=t.rxName.trim()))}) {Text(phrase("حفظ","Save"))} },
        dismissButton = { TextButton(onClick=onClose) {Text(phrase("إلغاء","Cancel"))} })
}
