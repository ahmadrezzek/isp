package com.ispmanager.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ispmanager.app.data.*
import kotlinx.coroutines.*

@Composable
internal fun LocalSnmpPanel(targets:List<SnmpTarget>, local:Boolean, onEvidence:(DoctorSnmpEvidence)->Unit, initialHost:String?=null, allowed:()->Boolean) {
    val context=LocalContext.current
    val owner=LocalLifecycleOwner.current
    val currentAllowed by rememberUpdatedState(allowed)
    var network by remember { mutableStateOf(localSnmpNetwork(context)) }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while(isActive) { network=localSnmpNetwork(context);delay(500) }
        }
    }
    val enabled=local && network!=null
    // A handover or leaving the panel invalidates credentials and results.
    key(network,local) {
        var legacy by remember { mutableStateOf(false) }
        var monitoring by remember { mutableStateOf(false) }
        when {
            monitoring -> LocalSnmpWatchPanel(targets,enabled,!legacy,{monitoring=false},onEvidence,allowed)
            else -> key(legacy) { LocalSnmpLegacyPanel(targets,enabled,network,!legacy,{legacy=!legacy},{monitoring=true},onEvidence,allowed,initialHost) }
        }
    }
}

@Composable
private fun LocalSnmpLegacyPanel(targets:List<SnmpTarget>,enabled:Boolean,network:android.net.Network?,
    encrypted:Boolean,onV3:()->Unit,onMonitoring:()->Unit,onEvidence:(DoctorSnmpEvidence)->Unit,allowed:()->Boolean,initialHost:String?) {
    val context=LocalContext.current
    val owner=LocalLifecycleOwner.current
    val currentAllowed by rememberUpdatedState(allowed)
    if(!enabled) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Text(phrase("يتاح SNMP فقط داخل الشبكة المحلية.","SNMP is available only on the local network."),color=Ui.Muted)
        }
        return
    }
    var target by remember { mutableStateOf(targets.firstOrNull{it.host==initialHost}) }
    var menu by remember { mutableStateOf(false) }
    var community by remember(encrypted) { mutableStateOf("") }
    var user by remember(encrypted){mutableStateOf("")}
    var auth by remember(encrypted){mutableStateOf("")}
    var privacy by remember(encrypted){mutableStateOf("")}
    var algorithm by remember(encrypted){mutableStateOf(LocalSnmpAuth.SHA256)}
    val credentialsValid=if(encrypted)validSnmpV3Credentials(user,auth,privacy) else community.isNotBlank() && community.toByteArray().size<=128
    var consent by remember { mutableStateOf(false) }
    var trigger by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<SnmpReport?>(null) }
    var includePorts by remember { mutableStateOf(true) }
    var includeNeighbors by remember { mutableStateOf(true) }
    var includeDiagnostics by remember { mutableStateOf(initialHost!=null) }
    var error by remember { mutableStateOf(false) }
    var batch by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(setOf<String>()) }
    var observations by remember { mutableStateOf<List<SnmpObservation>>(emptyList()) }
    var progress by remember { mutableIntStateOf(0) }
    var batchSize by remember { mutableIntStateOf(0) }
    val selected=targets.firstOrNull{it.host==target?.host}
    LaunchedEffect(trigger,enabled,owner) {
        if(trigger==0 || !enabled || (!batch && selected==null)) return@LaunchedEffect
        if(!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if(!busy) return@repeatOnLifecycle
            try {
                val sessionNetwork=checkNotNull(network)
                val credentials=if(encrypted)LocalSnmpCredentials.V3(user,auth,privacy,algorithm) else LocalSnmpCredentials.V2(community)
                fun validRoute()=currentAllowed() && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && localSnmpNetwork(context)==sessionNetwork
                if(batch){
                    val snapshot=targets.filter{it.host in picked}.take(8)
                    batchSize=snapshot.size
                    val rows=mutableListOf<SnmpObservation>()
                    for(device in snapshot){
                        ensureActive()
                        if(!validRoute())throw CancellationException("Local route changed")
                        val report=try { readSnmpSession(context,device.host,credentials,false,true,false,::validRoute) }
                            catch(e:CancellationException){throw e}
                            catch(_:Exception){null}
                        rows+=SnmpObservation(device,report)
                        if(report!=null && validRoute())onEvidence(DoctorSnmpEvidence(device,report,android.os.SystemClock.elapsedRealtime(),encrypted,sessionNetwork.networkHandle))
                        progress=rows.size
                    }
                    if(!validRoute())throw CancellationException("Local route changed")
                    observations=rows.toList()
                }else{
                    val device=checkNotNull(selected)
                    val report=readSnmpSession(context,device.host,credentials,includePorts,includeNeighbors,includeDiagnostics,::validRoute)
                    if(validRoute())onEvidence(DoctorSnmpEvidence(device,report,android.os.SystemClock.elapsedRealtime(),encrypted,sessionNetwork.networkHandle))
                    if(!validRoute())throw CancellationException("Local route changed")
                    result=report
                }
                error=false
            } catch(e:CancellationException){throw e}
            catch(_:Exception){result=null;error=true}
            finally{busy=false;community="";auth="";privacy=""}
        }
    }
    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text(if(encrypted)phrase("SNMPv3 المشفر","Encrypted SNMPv3") else phrase("فحص SNMPv2c المحلي","Local SNMPv2c check"),fontSize=20.sp)
        TextButton(onClick=onV3,enabled=!busy){Text(if(encrypted)phrase("الأجهزة القديمة: SNMPv2c غير مشفر","Legacy: unencrypted SNMPv2c") else phrase("العودة إلى SNMPv3 المشفر","Return to encrypted SNMPv3"))}
        OutlinedButton(onClick=onMonitoring,enabled=enabled && !busy,modifier=Modifier.fillMaxWidth()){
            Text(phrase("المراقبة الدورية والتنبيهات","Periodic monitoring and alerts"))
        }
        Text(if(encrypted)phrase("authPriv • AES-128 • لا رجوع تلقائي إلى v2c","authPriv • AES-128 • no automatic v2c fallback") else phrase("SNMPv2c غير مشفر؛ استخدم صلاحية قراءة فقط على LAN موثوقة.","SNMPv2c is unencrypted; use read-only access on a trusted LAN."),color=Ui.Muted,fontSize=13.sp)
        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
            Switch(batch,{batch=it;result=null;observations=emptyList();error=false},enabled=!busy)
            Spacer(Modifier.width(8.dp))
            Text(phrase("خريطة عدة أجهزة","Multi-device topology"))
        }
        if(batch){
            Text(phrase("حدد حتى 8 أجهزة مسجلة تستخدم بيانات قراءة واحدة.","Select up to 8 registered devices sharing read-only credentials."),fontSize=13.sp,color=Ui.Muted)
            Text(phrase("المحدد: ","Selected: ")+picked.count{host->targets.any{it.host==host}}+"/8")
            Column(Modifier.heightIn(max=240.dp).verticalScroll(rememberScrollState())){
                targets.forEach{t->
                    val checked=t.host in picked
                    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
                        Checkbox(checked,{yes->picked=if(yes)picked+t.host else picked-t.host},
                            enabled=!busy && (checked || picked.size<8))
                        Text(t.name+" · "+t.host,fontSize=13.sp)
                    }
                }
            }
        }else Box {
            OutlinedButton(onClick={menu=true},enabled=!busy && targets.isNotEmpty(),modifier=Modifier.fillMaxWidth()){
                Text(selected?.let{it.name+" · "+it.host} ?: phrase("اختر جهازاً مسجلاً","Select a registered device"))
            }
            DropdownMenu(expanded=menu,onDismissRequest={menu=false}){
                targets.forEach{t->DropdownMenuItem(text={Text(t.name+" · "+t.host)},onClick={target=t;menu=false;result=null;error=false;trigger=0})}
            }
        }
        if(encrypted){
            SnmpV3Fields(user,{user=it},auth,{auth=it},privacy,{privacy=it},algorithm,{algorithm=it},!busy)
        }else OutlinedTextField(community,{community=it.take(128)},label={Text("Community (read-only)")},
            visualTransformation=PasswordVisualTransformation(),singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
            Checkbox(consent,{consent=it},enabled=!busy)
            Text(phrase("أوافق على قراءة SNMP المحلية","Allow local SNMP read"))
        }
        if(!batch) Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
            Checkbox(includePorts,{includePorts=it},enabled=!busy)
            Text(phrase("قراءة المنافذ أيضاً","Read interfaces too"))
        }
        if(!batch) Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
            Checkbox(includeNeighbors,{includeNeighbors=it},enabled=!busy)
            Text(phrase("اكتشاف الأجهزة المجاورة LLDP","Discover LLDP neighbors"))
        }
        if(!batch) Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
            Checkbox(includeDiagnostics,{includeDiagnostics=it},enabled=!busy)
            Text(phrase("الإشارة والحرارة والفولت وحركة المنافذ","Signal, temperature, voltage and interface traffic"))
        }
        Button(onClick={busy=true;result=null;observations=emptyList();progress=0;error=false;trigger++},
            enabled=(if(batch)targets.any{it.host in picked} else selected!=null) && credentialsValid && consent && !busy,
            modifier=Modifier.fillMaxWidth()){Text(if(batch)phrase("اكتشاف الخريطة","Discover topology") else phrase("قراءة الجهاز","Read device"))}
        if(busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            if(batch)Text("$progress / $batchSize")
        }
        if(observations.isNotEmpty()){
            val graph=remember(observations){snmpTopology(observations)}
            val layout=remember(graph){snmpTopologyLayout(graph)}
            val byId=remember(graph){graph.nodes.associateBy{it.id}}
            val crossLinks=remember(graph,layout){snmpCrossLinks(graph,layout).toSet()}
            val hosts=remember(graph){graph.nodes.mapNotNull{n->n.host?.let{n.id to it}}.toMap()}
            var query by remember(graph){mutableStateOf("")}
            var folders by remember(graph){mutableStateOf(setOf<String>())}
            var folded by remember(graph){mutableStateOf(setOf<String>())}
            val scroll=rememberLazyListState()
            val scope=rememberCoroutineScope()
            fun graphReach(n:MapNode)=when(byId[n.id]?.responded){
                true->DoctorReach.UP
                false->DoctorReach.DOWN
                null->DoctorReach.UNKNOWN
            }
            Text(phrase("شجرة الربط المكتشفة","Discovered link tree"),fontSize=18.sp)
            MapMobileTree(layout,::graphReach,{hosts[it.id].orEmpty()},hosts,query,{q->
                query=q;scope.launch{scroll.scrollToItem(0)}
            },folders,folded,{entry->
                if(entry.node==null)folders=if(entry.id in folders)folders-entry.id else folders+entry.id
                else folded=if(entry.id in folded)folded-entry.id else folded+entry.id
            },{folders=emptySet();folded=emptySet();query="";scope.launch{scroll.scrollToItem(0)}},{n->
                targets.firstOrNull{it.host==n.id}?.let{t->target=t;batch=false;observations=emptyList();error=false;trigger=0;includeDiagnostics=true}
            },scroll,Modifier.height(460.dp),
                nodeKindLabel={if(it.parent==null)phrase("جذر المجموعة","Component root") else phrase("جهاز","Device")},
                nodeStatusLabel={when(graphReach(it)){
                    DoctorReach.UP->phrase("قراءة مؤكدة","Confirmed read")
                    DoctorReach.DOWN->phrase("لم تنجح القراءة","Read failed")
                    DoctorReach.UNKNOWN->phrase("جار غير مفحوص","Unprobed neighbor")
                }})
            Text(phrase("أخضر: قراءة مؤكدة • أحمر: لم تنجح القراءة • رمادي: جار غير مفحوص. الروابط الإضافية مذكورة أدناه؛ الجذور المستقلة لا تعني وجود رابط.","Green: confirmed read • Red: read failed • Gray: unprobed neighbor. Additional links are listed below; separate roots are not connected."),fontSize=12.sp,color=Ui.Muted)
            if(observations.any{it.report==null || it.report.neighborsIncomplete})
                Text(phrase("الاكتشاف جزئي: بعض الأجهزة أو العلاقات لم تُقرأ.","Partial discovery: some devices or links could not be read."),color=Ui.Muted)
            if(graph.edges.isEmpty())Text(phrase("لم تُقرأ علاقات LLDP.","No LLDP links read."))
            graph.edges.forEach{e->
                val pair=if(e.from<e.to)e.from to e.to else e.to to e.from
                val extra=if(pair in crossLinks)phrase("رابط إضافي: ","Cross-link: ") else ""
                Text(extra+(byId[e.from]?.name?:e.from)+" ["+e.localPort+"] ↔ "+(byId[e.to]?.name?:e.to)+" ["+e.remotePort+"]",fontSize=12.sp)
            }
            Text(phrase("عرض مؤقت ولا يغيّر خريطة الشبكة المحفوظة.","Temporary view; does not modify the saved network map."),fontSize=12.sp,color=Ui.Muted)
        }
        if(error) Text(phrase("لا توجد استجابة SNMP مؤكدة. افحص الإعدادات وصلاحية القراءة والاتصال.","No confirmed SNMP response. Check settings, read access and connectivity."),color=Ui.Bad)
        result?.let{report->
            val it=report.identity
            Text(phrase("تمت القراءة من الجهاز عبر SNMP","Read from device via SNMP"),color=Ui.Good,fontSize=16.sp)
            Text(phrase("العنوان: ","Address: ")+(selected?.host.orEmpty()),color=Ui.Muted,fontSize=12.sp)
            Text(phrase("— تعني قيمة غير متاحة وليست صفراً.","— means unavailable, not zero."),color=Ui.Muted,fontSize=12.sp)
            Text(phrase("اسم الجهاز","Device name")+": "+it.name.ifBlank{"—"})
            Text(phrase("الوصف","Description")+": "+it.description.ifBlank{"—"})
            Text(phrase("مدة التشغيل","Uptime")+": "+(it.uptimeTicks?.let{t->"${t/100/3600}h ${t/100/60%60}m"}?:"—"))
            report.diagnostics?.let{diag->
                HorizontalDivider()
                Text(phrase("صحة الجهاز والربط","Device and link health"),fontSize=18.sp)
                Text(phrase("الحرارة","Temperature")+": "+(diag.temperatureC?.let{"$it °C"}?:"—"))
                Text(phrase("الفولت","Voltage")+": "+(diag.voltageV?.let{"$it V"}?:"—"))
                diag.radios.forEach{radio->
                    Text(radio.vendor+" #"+radio.index+" "+radio.ssid,fontSize=15.sp)
                    Text(phrase("الإشارة","Signal")+": "+(radio.signalDbm?.let{"$it dBm"}?:"—")+
                        " · "+phrase("الضجيج","Noise")+": "+(radio.noiseDbm?.let{"$it dBm"}?:"—"),fontSize=13.sp)
                }
                if(diag.radios.isEmpty())Text(phrase("لا توجد بيانات لاسلكية مدعومة.","No supported wireless readings."),color=Ui.Muted)
                if(diag.partial)Text(phrase("بعض القياسات جزئية أو غير متاحة.","Some readings are partial or unavailable."),color=Ui.Muted)
            }
            if(report.neighborsRequested) {
                HorizontalDivider()
                Text(phrase("خريطة الربط المكتشف","Discovered links"),fontSize=18.sp)
                Text(it.name.ifBlank{selected?.name.orEmpty()},fontSize=16.sp)
                if(report.neighbors.isEmpty()) Text(phrase("لا توجد علاقات LLDP مقروءة؛ قد لا يدعم الجهاز LLDP أو تكون غير مفعلة.","No LLDP links read; LLDP may be unsupported or disabled."),color=Ui.Muted,fontSize=13.sp)
                report.neighbors.forEach { neighbor ->
                    Text("  │  "+neighbor.localLabel,color=Ui.Muted,fontSize=13.sp)
                    Text("  └── "+neighbor.remoteName,fontSize=15.sp)
                    if(neighbor.remotePort.isNotBlank()) Text("         "+neighbor.remotePort,color=Ui.Muted,fontSize=12.sp)
                }
                if(report.neighborsIncomplete)Text(phrase("نتائج LLDP جزئية أو غير متاحة.","LLDP results partial or unavailable."),color=Ui.Muted)
                Text(phrase("علاقات أبلغ عنها الجهاز؛ لا تؤكد حالة الاتصال ولا تغير الخريطة المحفوظة.","Device-reported links; not live reachability and do not change the saved map."),color=Ui.Muted,fontSize=12.sp)
            }
            if(report.portsRequested && report.ports.isEmpty()) Text(phrase("لم تُقرأ أي واجهة من IF-MIB.","No IF-MIB interfaces were read."),color=Ui.Muted)
            if(report.portsIncomplete) Text(phrase("قراءة المنافذ جزئية أو غير متاحة.","Interface scan partial or unavailable."),color=Ui.Muted)
            if(report.ports.isNotEmpty()) {
                HorizontalDivider()
                Text(phrase("المنافذ والواجهات","Ports and interfaces"),fontSize=18.sp)
                report.ports.forEach{port->
                    val label=when {
                        port.admin==2 -> phrase("معطل إدارياً","Administratively disabled")
                        port.operational==1 -> phrase("متصل","Up")
                        port.operational==2 || port.operational==7 -> phrase("غير متصل","Down")
                        else -> phrase("غير مؤكد","Unknown")
                    }
                    Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
                        Column(Modifier.weight(1f)){
                            Text(port.name)
                            Text(phrase("السعة: ","Capacity: ")+(port.capacityBps?.let{(it/1_000_000.0).toString()+" Mbps"}?:"—"),fontSize=12.sp,color=Ui.Muted)
                            if(report.diagnostics?.trafficRequested==true){
                                fun rate(v:Double?)=v?.let{String.format(java.util.Locale.US,"%.2f Mbps",it/1_000_000.0)}?:"—"
                                Text("RX "+rate(port.rxBps)+" · TX "+rate(port.txBps),fontSize=12.sp,color=Ui.Muted)
                            }
                        }
                        Text(label,color=when{
                            port.admin==2 -> Ui.Muted
                            port.operational==1 -> Ui.Good
                            port.operational==2 || port.operational==7 -> Ui.Bad
                            else -> Ui.Muted
                        })
                    }
                    HorizontalDivider()
                }
                Text(phrase("السعة منفصلة عن RX/TX المحسوبين بين قراءتين.","Capacity is separate from RX/TX measured between two samples."),fontSize=12.sp,color=Ui.Muted)
            }
        }
    }

}
