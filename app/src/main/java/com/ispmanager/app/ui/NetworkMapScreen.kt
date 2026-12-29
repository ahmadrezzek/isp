package com.ispmanager.app.ui

import android.graphics.Paint
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.font.FontWeight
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
        var readHost by remember { mutableStateOf<String?>(null) }
        var selectedNodeId by remember { mutableStateOf<String?>(null) }
        // Open in the vertically scrolling tree, not the wide canvas overview.
        var diagramMode by remember { mutableStateOf(false) }
        var treeQuery by rememberSaveable { mutableStateOf("") }
        var openFolders by remember { mutableStateOf(setOf<String>()) }
        var closedDevices by remember { mutableStateOf(setOf<String>()) }
        val treeScroll=rememberLazyListState()
        val treeScope=rememberCoroutineScope()
        var snmpNow by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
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
                        snmpNow=android.os.SystemClock.elapsedRealtime()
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
                            live = live.copy(rootUp=true,sectors=sectorUp,receivers=receiverUp,evidence=live.evidence + evidence)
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
        val groups = remember(towers) { towers.filter{it.towerIp.isBlank()}.map{"tower:"+it.id}.toSet() }
        val nodeHosts = remember(towers,sectors,receivers,id) { mapNodeHosts(vm.activeConn()?.host,towers,sectors,receivers) }
        val freshSnmp = currentDoctorSnmp(snmpEvidence,snmpNow,if(localSnmp && localSnmpNetwork(context)?.networkHandle==snmpNetworkHandle)snmpNetworkHandle else null)
        fun reach(node:MapNode)=mapNodeReach(node.id,status.evidence,groups,nodeHosts,freshSnmp)
        fun tint(node:MapNode)=mapReachColor(reach(node))
        fun reading(node:MapNode)=freshSnmp.firstOrNull{it.target.host==nodeHosts[node.id]}
        fun subtitle(node:MapNode):String {
            val signal=reading(node)?.report?.diagnostics?.radios?.mapNotNull{it.signalDbm}?.minOrNull()
            return listOfNotNull(nodeHosts[node.id],signal?.let{"$it dBm"}).joinToString(" · ").ifBlank { mapReachLabel(reach(node)) }
        }
        Column(Modifier.fillMaxSize()) {
            if (!full || editMode) Bar(
                when {
                    editMode -> phrase("إعداد الخريطة","Map setup")
                    doctor -> phrase("تشخيص الشبكة","Network doctor")
                    technician -> phrase("قراءة الأجهزة","Device readings")
                    else -> phrase("خريطة الشبكة","Network map")
                },
                onBack = {
                    if (doctor) doctor = false else if (technician) { technician = false; readHost=null } else if (editMode) editMode = false else onBack()
                }
            )
            if(!full && !editMode && !technician && !doctor) {
                Row(Modifier.fillMaxWidth().padding(horizontal=8.dp),horizontalArrangement=Arrangement.spacedBy(2.dp)){
                    TextButton(onClick={refresh++},modifier=Modifier.weight(1f),contentPadding=PaddingValues(horizontal=2.dp)){Text(phrase("تحديث","Refresh"))}
                    TextButton(onClick={doctor=true;full=false},modifier=Modifier.weight(1f),contentPadding=PaddingValues(horizontal=2.dp)){Text(phrase("تشخيص","Doctor"))}
                    TextButton(onClick={technician=true;readHost=null;full=false},modifier=Modifier.weight(1f),contentPadding=PaddingValues(horizontal=2.dp)){Text(phrase("الفني","Tech"))}
                    TextButton(onClick={editMode=true;full=false},modifier=Modifier.weight(1f),contentPadding=PaddingValues(horizontal=2.dp)){Text(phrase("إعداد","Edit"))}
                }
            }
            if (doctor) {
                val allDevices = remember(rootLabel,towers,sectors,receivers) { networkMapLayout(rootLabel,towers,sectors,receivers) }
                NetworkDoctorPanel(allDevices,status.evidence,groups,status.completedAt,status.checkFailed,connected,{refresh++},
                    snmpEvidence,if(localSnmp && localSnmpNetwork(context)?.networkHandle==snmpNetworkHandle)snmpNetworkHandle else null,nodeHosts)
            } else if (technician) {
                LocalSnmpPanel(targets, localSnmp, onEvidence={reading->
                    if(vm.routeState.value=="Local network" && !vm.outside.value && vm.activeId.value==id &&
                        context.accountFile("map")==accountScope && localSnmpNetwork(context)?.networkHandle==reading.networkHandle){
                        if(snmpNetworkHandle!=reading.networkHandle){
                            snmpEvidence=emptyList();snmpNetworkHandle=reading.networkHandle
                        }
                        snmpNow=android.os.SystemClock.elapsedRealtime()
                        snmpEvidence=(listOf(reading)+snmpEvidence.filter{it.target.host!=reading.target.host}).take(32)
                    }
                }, initialHost=readHost) {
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
                if(!full) Row(Modifier.fillMaxWidth().padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text(if(diagramMode)phrase("المخطط الأفقي","Horizontal diagram") else phrase("شجرة الشبكة","Network tree"),
                        modifier=Modifier.weight(1f),fontSize=17.sp,fontWeight=FontWeight.SemiBold)
                    TextButton(onClick={diagramMode=!diagramMode}){Text(if(diagramMode)phrase("شجرة عمودية","Tree") else phrase("مخطط أفقي","Diagram"))}
                }
                if(!diagramMode && !full) {
                    MapMobileTree(layout,::reach,::subtitle,nodeHosts,treeQuery,{q->
                        treeQuery=q
                        treeScope.launch{treeScroll.scrollToItem(0)}
                    },openFolders,closedDevices,{entry->
                        if(entry.node==null)openFolders=if(entry.id in openFolders)openFolders-entry.id else openFolders+entry.id
                        else closedDevices=if(entry.id in closedDevices)closedDevices-entry.id else closedDevices+entry.id
                    },{openFolders=emptySet();closedDevices=emptySet();treeQuery="";treeScope.launch{treeScroll.scrollToItem(0)}},
                    {selectedNodeId=it.id},treeScroll,Modifier.weight(1f))
                }else MapViewport(layout,{reach(it)==DoctorReach.UP},full,onFull={full=!full},modifier=Modifier.weight(1f),
                    nodeTint=::tint,nodeSubtitle=::subtitle,onNode={selectedNodeId=it.id})
                if (!full) {
                    Row(Modifier.fillMaxWidth().padding(horizontal=8.dp,vertical=4.dp),horizontalArrangement=Arrangement.SpaceEvenly) {
                        Text("● "+phrase("متصل","Up"),color=Ui.Good,fontSize=12.sp)
                        Text("● "+phrase("لا يستجيب","No reply"),color=Ui.Bad,fontSize=12.sp)
                        Text("● "+phrase("غير مؤكد","Unknown"),color=Ui.Muted,fontSize=12.sp)
                    }
                    Text(if(diagramMode)phrase("اسحب المخطط للتنقل، أو عد إلى الشجرة العمودية","Pan the diagram or return to the vertical tree") else phrase("اضغط على اسم الجهاز لقراءة بياناته، وعلى + لفتح الفرع","Tap a device for readings, + to open a branch"),color=Ui.Muted,fontSize=12.sp,modifier=Modifier.padding(horizontal=12.dp,vertical=4.dp))
                }
                val node=layout.nodes.firstOrNull{it.id==selectedNodeId}
                if(node!=null){
                    val host=nodeHosts[node.id]
                    val record=reading(node)
                    AlertDialog(onDismissRequest={selectedNodeId=null},title={Text(node.name)},
                        text={
                            Column(verticalArrangement=Arrangement.spacedBy(7.dp)){
                                Text(mapKindLabel(node.kind)+" · "+mapReachLabel(reach(node)),color=tint(node))
                                Text(host ?: phrase("مجموعة بدون عنوان مستقل","Group without a separate address"))
                                if(record!=null){
                                    Text(phrase("قراءة SNMP حديثة","Recent SNMP reading"),color=Ui.Good)
                                    Text(record.report.identity.name.ifBlank{node.name})
                                    record.report.diagnostics?.let{d->
                                        Text(phrase("الحرارة: ","Temperature: ")+(d.temperatureC?.let{"$it °C"}?:"—")+
                                            " · "+phrase("الفولت: ","Voltage: ")+(d.voltageV?.let{"$it V"}?:"—"))
                                        d.radios.mapNotNull{it.signalDbm}.minOrNull()?.let{Text(phrase("أضعف إشارة: ","Weakest signal: ")+"$it dBm")}
                                    }
                                    Text(phrase("منذ ","Age: ")+((snmpNow-record.atMs).coerceAtLeast(0)/1000)+" s",fontSize=12.sp,color=Ui.Muted)
                                }else Text(phrase("لا توجد قراءة داخلية حديثة.","No recent internal reading."),color=Ui.Muted)
                                if(host!=null && (!localSnmp || !snmpPrivateIp(host)))Text(phrase("القراءة الداخلية متاحة على LAN ولعناوين IPv4 الخاصة فقط.","Internal reads require LAN and a private IPv4 address."),color=Ui.Muted,fontSize=12.sp)
                            }
                        },
                        confirmButton={TextButton(enabled=host!=null && localSnmp && snmpPrivateIp(host),onClick={
                            readHost=host;selectedNodeId=null;full=false;technician=true
                        }){Text(phrase("قراءة SNMP","Read SNMP"))}},
                        dismissButton={TextButton(onClick={selectedNodeId=null}){Text(phrase("إغلاق","Close"))}})
                }else if(selectedNodeId!=null){ LaunchedEffect(selectedNodeId){selectedNodeId=null} }

            }
        }
    }
}

private fun mapReachColor(reach:DoctorReach)=when(reach){DoctorReach.UP->Ui.Good;DoctorReach.DOWN->Ui.Bad;DoctorReach.UNKNOWN->Ui.Muted}
private fun mapReachLabel(reach:DoctorReach)=when(reach){
    DoctorReach.UP->phrase("متصل","Up")
    DoctorReach.DOWN->phrase("لا يستجيب","No reply")
    DoctorReach.UNKNOWN->phrase("غير مؤكد","Unknown")
}
private fun mapKindLabel(kind:MapKind)=when(kind){
    MapKind.ROOT->phrase("المركز","Center")
    MapKind.TX->phrase("مرسل","TX")
    MapKind.RX->phrase("مستقبل","RX")
    MapKind.TOWER->phrase("برج","Tower")
    MapKind.SECTOR->phrase("سكتر","Sector")
    MapKind.RECEIVER->phrase("صحن مشترك","Receiver")
}

private fun mobileFolderLabel(item:MobileMapItem)=when(item.folderKind){
    MapKind.SECTOR->phrase("السكترات","Sectors")
    MapKind.RECEIVER->if(item.displayParent==MAP_ROOT)phrase("صحون غير معيّنة لسكتر","Unassigned receivers") else phrase("صحون المشتركين","Subscriber receivers")
    else->phrase("الأجهزة","Devices")
}

/** Draw the branch rails at the start edge in both LTR and RTL. Only indentation is capped,
 * never labels or actual depth; a vertical scroller handles hundreds of devices. */
@Composable
private fun TreeBranchRails(row:MobileMapRow){
    val depth=row.depth.coerceAtMost(5)
    if(depth>0){
        val rtl=LocalLayoutDirection.current==LayoutDirection.Rtl
        val railColor=Ui.Muted.copy(alpha=.55f)
        Canvas(Modifier.width((depth*16).dp).fillMaxHeight()){
            val step=16.dp.toPx()
            fun railX(level:Int):Float {
                val x=step*level+step*.5f
                return if(rtl)size.width-x else x
            }
            val continuations=row.ancestorContinues.takeLast(depth-1)
            continuations.forEachIndexed{i,continues->
                if(continues)drawLine(railColor,Offset(railX(i),0f),Offset(railX(i),size.height),strokeWidth=1.3.dp.toPx())
            }
            val x=railX(depth-1)
            val mid=size.height/2f
            drawLine(railColor,Offset(x,0f),Offset(x,if(row.lastSibling)mid else size.height),strokeWidth=1.5.dp.toPx())
            drawLine(railColor,Offset(x,mid),Offset(if(rtl)0f else size.width,mid),strokeWidth=1.5.dp.toPx())
        }
    }
}

@Composable
private fun MapMobileTree(layout:MapLayout,reach:(MapNode)->DoctorReach,subtitle:(MapNode)->String,hosts:Map<String,String>,
    query:String,onQuery:(String)->Unit,openFolders:Set<String>,closedDevices:Set<String>,onToggle:(MobileMapItem)->Unit,onReset:()->Unit,
    onNode:(MapNode)->Unit,scroll:LazyListState,modifier:Modifier=Modifier){
    val entries=remember(layout){mobileMapItems(layout)}
    val rows=remember(entries,openFolders,closedDevices,query,hosts){mobileMapRows(entries,openFolders,closedDevices,query,hosts)}
    val members=remember(entries){entries.groupBy{it.displayParent}}
    val searching=query.isNotBlank()
    Column(modifier.fillMaxWidth()){
        Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=4.dp),verticalAlignment=Alignment.CenterVertically){
            OutlinedTextField(query,{onQuery(it.take(100))},modifier=Modifier.weight(1f),
                placeholder={Text(phrase("بحث بالاسم أو IP","Search name or IP"),fontSize=14.sp)},singleLine=true,
                trailingIcon={if(searching)IconButton(onClick={onQuery("")}){Text("×",fontSize=22.sp)}})
            TextButton(onClick=onReset,contentPadding=PaddingValues(horizontal=8.dp)){Text(phrase("المركز","Center"))}
        }
        if(rows.isEmpty()){
            Text(phrase("لا توجد أجهزة مطابقة","No matching devices"),modifier=Modifier.padding(16.dp),color=Ui.Muted)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(),state=scroll,contentPadding=PaddingValues(start=10.dp,end=10.dp,top=2.dp,bottom=8.dp)){
            items(rows,key={it.item.id}){entry->
                val item=entry.item
                val node=item.node
                val folder=node==null
                val tint=if(node==null)Ui.Muted else mapReachColor(reach(node))
                val label=node?.name?.replace('\n',' ') ?: mobileFolderLabel(item)
                val isRoot=entry.depth==0 && node!=null
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),verticalAlignment=Alignment.CenterVertically){
                    TreeBranchRails(entry)
                    Surface(modifier=Modifier.weight(1f).padding(vertical=3.dp),
                        shape=MaterialTheme.shapes.medium,color=Ui.Card,
                        border=androidx.compose.foundation.BorderStroke(if(isRoot)1.8.dp else 1.dp,if(folder)Ui.Muted.copy(alpha=.4f) else tint.copy(alpha=.65f))){
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                            Column(Modifier.weight(1f).clickable{
                                if(node!=null)onNode(node) else if(!searching)onToggle(item)
                            }.padding(horizontal=10.dp,vertical=8.dp),verticalArrangement=Arrangement.spacedBy(3.dp)){
                                Row(verticalAlignment=Alignment.CenterVertically){
                                    Text(if(folder)"▤" else "●",color=tint,fontSize=14.sp)
                                    Spacer(Modifier.width(6.dp))
                                    Text(label,fontSize=16.sp,fontWeight=if(isRoot || folder)FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                        modifier=Modifier.weight(1f))
                                }
                                if(node!=null){
                                    Text(mapKindLabel(node.kind)+" · "+mapReachLabel(reach(node)),color=tint,fontSize=12.sp,maxLines=2)
                                    if(hosts[node.id]!=null)Text(subtitle(node),fontSize=13.sp,color=Ui.Muted,maxLines=2)
                                    if(entry.depth>5)Text(phrase("المستوى ","Level ")+entry.depth,fontSize=11.sp,color=Ui.Muted)
                                }else {
                                    Text(item.folderCount.toString()+" "+phrase("جهاز في هذا الفرع","devices in this branch"),fontSize=13.sp,color=Ui.Muted)
                                    val counts=members[item.id].orEmpty().mapNotNull{it.node}.groupingBy{reach(it)}.eachCount()
                                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                                        Text("● "+(counts[DoctorReach.UP]?:0),color=Ui.Good,fontSize=12.sp)
                                        Text("● "+(counts[DoctorReach.DOWN]?:0),color=Ui.Bad,fontSize=12.sp)
                                        Text("● "+(counts[DoctorReach.UNKNOWN]?:0),color=Ui.Muted,fontSize=12.sp)
                                    }
                                }
                            }
                            if(entry.childCount>0 && !searching){
                                val hint=if(entry.expanded)phrase("طي الفرع","Collapse branch") else phrase("فتح الفرع","Expand branch")
                                IconButton(onClick={onToggle(item)},modifier=Modifier.size(48.dp).semantics{contentDescription=hint}){
                                    Column(horizontalAlignment=Alignment.CenterHorizontally){
                                        Text(if(entry.expanded)"−" else "+",fontSize=22.sp,color=Ui.Text)
                                        Text(entry.childCount.toString(),fontSize=11.sp,color=Ui.Muted)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MapViewport(layout: MapLayout, up: (MapNode) -> Boolean, full: Boolean, onFull: () -> Unit, modifier: Modifier = Modifier,
    graphEdges: List<Pair<String,String>> = emptyList(), nodeTint: ((MapNode)->Color)? = null, graphMode:Boolean=false,
    nodeSubtitle:((MapNode)->String)?=null,onNode:((MapNode)->Unit)?=null) {
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var manualScale by remember { mutableFloatStateOf(0f) }
    var px by remember { mutableFloatStateOf(0f) }
    var py by remember { mutableFloatStateOf(0f) }
    val localDensity=LocalDensity.current
    val density=localDensity.density
    val bounds=mapZoomBounds(viewport.width.toFloat(),viewport.height.toFloat(),layout.width,layout.height,density,localDensity.fontScale)
    val fit=bounds.fit
    val scale=if(manualScale==0f)fit else manualScale.coerceIn(bounds.minimum,bounds.maximum)
    val center=Offset(viewport.width/2f,viewport.height/2f)
    val root=layout.nodes.firstOrNull{it.id==MAP_ROOT} ?: layout.nodes.firstOrNull{it.parent==null}
    fun placeTop(next:Float,focusRoot:Boolean=false){
        px=if(root!=null && (focusRoot || layout.width*next>viewport.width)) (layout.width/2f-root.x)*next else 0f
        // Align the root to the top, not the middle of an empty viewport.
        py=12*density+layout.height*next/2f-viewport.height/2f
    }
    LaunchedEffect(layout,viewport,density,localDensity.fontScale){
        if(viewport.width>0 && viewport.height>0 && manualScale==0f)placeTop(fit)
    }
    fun zoom(factor:Float,anchor:Offset=center,pan:Offset=Offset.Zero){
        val next=(scale*factor).coerceIn(bounds.minimum,bounds.maximum)
        val ratio=next/scale
        px=(px+center.x-anchor.x)*ratio+anchor.x-center.x+pan.x
        py=(py+center.y-anchor.y)*ratio+anchor.y-center.y+pan.y
        manualScale=next
    }
    // Pointer coroutines read fresh transform state without restarting mid-pinch.
    val zoomAction by rememberUpdatedState<(Float, Offset, Offset) -> Unit>({ z, a, p -> zoom(z, a, p) })
    val tapAction by rememberUpdatedState<(Offset)->Unit>({ point ->
        val x=(point.x-center.x-px)/scale+layout.width/2f
        val y=(point.y-center.y-py)/scale+layout.height/2f
        layout.nodes.firstOrNull{kotlin.math.abs(it.x-x)<=78f && kotlin.math.abs(it.y-y)<=44f}?.let{onNode?.invoke(it)}
    })
    val nodes = remember(layout) { layout.nodes.associateBy { it.id } }
    val line = Ui.Off.copy(alpha = .65f)
    val ink = Ui.Text
    val good = Ui.Good
    val bad = Ui.Bad
    Box(modifier.fillMaxWidth().clipToBounds().onSizeChanged { viewport = it }) {
        Canvas(Modifier.fillMaxSize()
            .pointerInput(Unit) { detectTransformGestures { centroid, pan, z, _ -> zoomAction(z, centroid, pan) } }
            .pointerInput(Unit) { detectTapGestures(onTap={tapAction(it)},onDoubleTap = { zoomAction(1.5f, it, Offset.Zero) }) }) {
            withTransform({
                translate(center.x - layout.width * scale / 2f + px, center.y - layout.height * scale / 2f + py)
                scale(scale, scale, pivot = Offset.Zero)
            }) {
                graphEdges.forEach { (from,to) ->
                    val a=nodes[from]
                    val b=nodes[to]
                    if(a!=null && b!=null)drawLine(line,Offset(a.x,a.y),Offset(b.x,b.y),2f,pathEffect=PathEffect.dashPathEffect(floatArrayOf(5f,5f)))
                }
                layout.nodes.forEach { n ->
                    val p = nodes[n.parent] ?: return@forEach
                    val start = Offset(p.x, p.y + 44f)
                    val end = Offset(n.x, n.y - 44f)
                    val path = Path().apply {
                        moveTo(start.x, start.y); lineTo(start.x, (start.y + end.y) / 2f)
                        lineTo(end.x, (start.y + end.y) / 2f); lineTo(end.x, end.y)
                    }
                    drawPath(path, line, style = Stroke(1.6f, pathEffect = if (n.kind == MapKind.RX || n.kind == MapKind.RECEIVER && p.kind == MapKind.SECTOR) PathEffect.dashPathEffect(floatArrayOf(5f, 5f)) else null))
                }
                val left=(0f-center.x-px)/scale+layout.width/2f
                val right=(viewport.width-center.x-px)/scale+layout.width/2f
                val top=(0f-center.y-py)/scale+layout.height/2f
                val bottom=(viewport.height-center.y-py)/scale+layout.height/2f
                layout.nodes.forEach { n ->
                    // Skip offscreen card text allocations when a wide topology is being panned.
                    if(n.x+78f<left || n.x-78f>right || n.y+44f<top || n.y-44f>bottom)return@forEach
                    val tint = nodeTint?.invoke(n) ?: if (up(n)) good else bad
                    val topLeft=Offset(n.x-78f,n.y-44f)
                    val corner=androidx.compose.ui.geometry.CornerRadius(9f)
                    drawRoundRect(Ui.Card,topLeft,Size(156f,88f),corner)
                    drawRoundRect(tint,topLeft,Size(156f,88f),corner,style=Stroke(1.8f))
                    drawCircle(tint,4.5f,Offset(n.x-66f,n.y-30f))
                    drawIntoCanvas { canvas ->
                        val native=canvas.nativeCanvas
                        fun label(value:String,size:Float,color:Color,y:Float,lines:Int){
                            val paint=TextPaint(Paint.ANTI_ALIAS_FLAG).apply{this.color=color.toArgb();textSize=size}
                            val text=StaticLayout.Builder.obtain(value,0,value.length,paint,140)
                                .setAlignment(Layout.Alignment.ALIGN_CENTER).setMaxLines(lines)
                                .setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build()
                            native.save();native.translate(n.x-70f,y);text.draw(native);native.restore()
                        }
                        label(if(graphMode)phrase("جهاز","Device") else mapKindLabel(n.kind),11f,tint,n.y-37f,1)
                        label(n.name,14f,ink,n.y-19f,2)
                        nodeSubtitle?.invoke(n)?.let{label(it,10f,Ui.Muted,n.y+25f,1)}
                    }

                }
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).padding(6.dp),horizontalAlignment=Alignment.CenterHorizontally) {
            if(bounds.needsPan)Surface(shape=MaterialTheme.shapes.small,color=Ui.Card){
                Text(phrase("اسحب للتنقل؛ التصغير محدود لوضوح الأسماء","Pan to navigate; zoom is limited for readability"),
                    fontSize=11.sp,color=Ui.Muted,modifier=Modifier.padding(horizontal=8.dp,vertical=4.dp))
            }
            Surface(shape=MaterialTheme.shapes.medium,color=Ui.Card,border=androidx.compose.foundation.BorderStroke(1.dp,Ui.Muted.copy(alpha=.3f))){
                Row(Modifier.padding(horizontal=2.dp),horizontalArrangement=Arrangement.spacedBy(0.dp),verticalAlignment=Alignment.CenterVertically){
                    IconButton(onClick={zoom(1.25f)},enabled=scale<bounds.maximum){Text("+",fontSize=22.sp)}
                    IconButton(onClick={zoom(.8f)},enabled=scale>bounds.minimum){Text("−",fontSize=22.sp)}
                    TextButton(onClick={manualScale=fit;placeTop(fit)},contentPadding=PaddingValues(horizontal=8.dp)){
                        Text(phrase("ملاءمة","Fit"),fontSize=12.sp)
                    }
                    TextButton(onClick={manualScale=maxOf(scale,bounds.minimum);placeTop(manualScale,true)},contentPadding=PaddingValues(horizontal=8.dp)){
                        Text(phrase("المركز","Center"),fontSize=12.sp)
                    }
                    if(!graphMode)IconButton(onClick=onFull){Text(if(full)"×" else "⛶",fontSize=20.sp)}
                }
            }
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
