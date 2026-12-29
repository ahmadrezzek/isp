package com.ispmanager.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ispmanager.app.data.*
import kotlinx.coroutines.*

private data class WatchRow(val device:SnmpTarget,val reading:SnmpWatchReading,val state:SnmpWatchState,val time:Long)
private data class WatchEvent(val device:String,val change:SnmpWatchChange,val time:Long)

@Composable
private fun issueLabel(issue:SnmpWatchIssue):String=when(issue){
    SnmpWatchIssue.NO_RESPONSE -> phrase("لا توجد استجابة SNMP","No SNMP response")
    SnmpWatchIssue.WEAK_SIGNAL -> phrase("إشارة ضعيفة","Weak signal")
    SnmpWatchIssue.HIGH_TEMPERATURE -> phrase("حرارة مرتفعة","High temperature")
}
private fun watchTime(time:Long)=java.text.SimpleDateFormat("HH:mm:ss",java.util.Locale.getDefault()).format(java.util.Date(time))

@Composable
internal fun LocalSnmpWatchPanel(targets:List<SnmpTarget>,enabled:Boolean,encrypted:Boolean,onBack:()->Unit,onEvidence:(DoctorSnmpEvidence)->Unit,allowed:()->Boolean) {
    if(!enabled){
        Column(Modifier.fillMaxSize().padding(16.dp)){
            TextButton(onClick=onBack){Text(phrase("عودة إلى الفني","Back to technician"))}
            Text(phrase("الاتصال المحلي غير متاح","Local network unavailable"),color=Ui.Bad)
        }
        return
    }
    val context=LocalContext.current
    val owner=LocalLifecycleOwner.current
    val currentAllowed by rememberUpdatedState(allowed)
    var selected by remember{mutableStateOf(setOf<String>())}
    var community by remember{mutableStateOf("")}
    var user by remember{mutableStateOf("")}
    var auth by remember{mutableStateOf("")}
    var privacy by remember{mutableStateOf("")}
    var algorithm by remember{mutableStateOf(LocalSnmpAuth.SHA256)}
    val credentialsValid=if(encrypted)validSnmpV3Credentials(user,auth,privacy) else community.isNotBlank() && community.toByteArray().size<=128
    var consent by remember{mutableStateOf(false)}
    var weak by remember{mutableStateOf("-75")}
    var hot by remember{mutableStateOf("65")}
    var interval by remember{mutableIntStateOf(60)}
    var running by remember{mutableStateOf(false)}
    var rows by remember{mutableStateOf<List<WatchRow>>(emptyList())}
    var events by remember{mutableStateOf<List<WatchEvent>>(emptyList())}
    var status by remember{mutableStateOf("")}
    val weakValue=weak.toIntOrNull()?.takeIf{it in -110..-40}
    val hotValue=hot.toIntOrNull()?.takeIf{it in 35..100}
    val devices=targets.filter{it.host in selected}.take(4)
    LaunchedEffect(running,enabled,owner) {
        if(!running || !enabled)return@LaunchedEffect
        val sessionNetwork=localSnmpNetwork(context)
        val limits=SnmpWatchLimits(checkNotNull(weakValue),checkNotNull(hotValue))
        val snapshot=devices.toList()
        val credentials=if(encrypted)LocalSnmpCredentials.V3(user,auth,privacy,algorithm) else LocalSnmpCredentials.V2(community)
        // This job is deliberately not a service. Stopping the activity ends the session.
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if(!running)return@repeatOnLifecycle
            try {
                fun valid()=running && currentAllowed() && sessionNetwork!=null && localSnmpNetwork(context)==sessionNetwork &&
                    owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                val state=mutableMapOf<String,SnmpWatchState>()
                val readings=linkedMapOf<String,WatchRow>()
                while(isActive && valid()){
                    for(device in snapshot){
                        ensureActive()
                        if(!valid())throw CancellationException("LAN changed")
                        status=device.name
                        val report=try{
                            readSnmpSession(context,device.host,credentials,false,false,true,::valid)
                        }catch(e:CancellationException){throw e}
                        catch(_:Exception){null}
                        if(!valid())throw CancellationException("LAN changed")
                        if(report!=null)onEvidence(DoctorSnmpEvidence(device,report,android.os.SystemClock.elapsedRealtime(),encrypted,checkNotNull(sessionNetwork).networkHandle))
                        val reading=snmpWatchReading(report)
                        val step=snmpWatchStep(state[device.host]?:SnmpWatchState(),reading,limits)
                        state[device.host]=step.state
                        val now=System.currentTimeMillis()
                        readings[device.host]=WatchRow(device,reading,step.state,now)
                        rows=readings.values.toList()
                        events=(step.changes.map{WatchEvent(device.name,it,now)}.reversed()+events).take(50)
                    }
                    status=""
                    delay(interval*1000L)
                }
            }finally{
                running=false;community="";auth="";privacy="";status=""
            }
        }
    }
    Column(Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
        TextButton(onClick={running=false;community="";auth="";privacy="";onBack()}){Text(phrase("عودة إلى الفني","Back to technician"))}
        Text(phrase("مراقبة SNMP المحلية","Local SNMP monitoring"),fontSize=20.sp)
        Text(phrase("تعمل أثناء فتح هذه الشاشة داخل LAN فقط. التنبيه بعد قراءتين متتاليتين؛ الحدود قابلة للتعديل حسب نوع الجهاز.",
            "Runs only while this screen is open on the LAN. Alerts require two consecutive samples; adjust thresholds for the device."),fontSize=13.sp,color=Ui.Muted)
        if(!running){
            Text(phrase("اختر حتى 4 أجهزة تستخدم بيانات قراءة واحدة","Select up to 4 devices sharing read-only credentials"))
            Column(Modifier.heightIn(max=200.dp).verticalScroll(rememberScrollState())){
                targets.forEach{t->
                    Row(verticalAlignment=Alignment.CenterVertically){
                        Checkbox(t.host in selected,{yes->selected=if(yes)selected+t.host else selected-t.host},
                            enabled=t.host in selected || selected.size<4)
                        Text(t.name+" · "+t.host,fontSize=13.sp)
                    }
                }
            }
            if(encrypted){
                SnmpV3Fields(user,{user=it},auth,{auth=it},privacy,{privacy=it},algorithm,{algorithm=it},true)
            }else OutlinedTextField(community,{community=it.take(128)},label={Text("Community (read-only)")},
                visualTransformation=PasswordVisualTransformation(),singleLine=true,modifier=Modifier.fillMaxWidth())
            Text(if(encrypted)"SNMPv3 authPriv / AES-128" else phrase("SNMPv2c غير مشفر. استخدم شبكة موثوقة وصلاحية القراءة فقط.","SNMPv2c is unencrypted. Use a trusted LAN and read-only credentials."),fontSize=12.sp,color=Ui.Muted)
            Row(verticalAlignment=Alignment.CenterVertically){
                Checkbox(consent,{consent=it})
                Text(phrase("أوافق على القراءة الدورية المحلية","Allow periodic local reads"))
            }
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                OutlinedTextField(weak,{weak=it.take(4)},label={Text(phrase("إشارة dBm","Signal dBm"))},singleLine=true,isError=weakValue==null,modifier=Modifier.weight(1f))
                OutlinedTextField(hot,{hot=it.take(3)},label={Text(phrase("حرارة °C","Temp °C"))},singleLine=true,isError=hotValue==null,modifier=Modifier.weight(1f))
            }
            Text(phrase("الانتظار بين دورات الفحص","Pause between scan rounds"))
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                listOf(30,60,120).forEach{seconds->
                    FilterChip(selected=seconds==interval,onClick={interval=seconds},label={Text(seconds.toString()+" s")})
                }
            }
            Button(onClick={rows=emptyList();events=emptyList();running=true},
                enabled=devices.isNotEmpty() && credentialsValid && consent && weakValue!=null && hotValue!=null,
                modifier=Modifier.fillMaxWidth()){Text(phrase("بدء المراقبة","Start monitoring"))}
        }else{
            Button(onClick={running=false;community="";auth="";privacy=""},modifier=Modifier.fillMaxWidth()){Text(phrase("إيقاف المراقبة","Stop monitoring"))}
            Text(if(status.isBlank())phrase("انتظار الدورة التالية","Waiting for next round") else phrase("فحص: ","Reading: ")+status,color=Ui.Muted)
            if(status.isNotBlank())LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if(rows.isNotEmpty()){
            if(!running)Text(phrase("آخر قراءات الجلسة المتوقفة (ليست حية)","Last readings from stopped session (not live)"),color=Ui.Muted,fontSize=12.sp)
            rows.forEach{row->
                HorizontalDivider()
                Text(row.device.name+" · "+watchTime(row.time))
                Text(if(row.reading.responded)phrase("استجاب لـ SNMP","SNMP responded") else phrase("لا توجد استجابة SNMP","No SNMP response"),color=if(row.reading.responded)Ui.Good else Ui.Bad)
                Text(phrase("الإشارة الأضعف: ","Weakest signal: ")+(row.reading.signalDbm?.let{"$it dBm"}?:"—")+" · "+phrase("الحرارة: ","Temp: ")+(row.reading.temperatureC?.let{"$it °C"}?:"—"),fontSize=13.sp)
                if(row.reading.partial)Text(phrase("بعض القياسات غير متاحة","Some readings unavailable"),fontSize=12.sp,color=Ui.Muted)
                row.state.active.forEach{issue->Text("⚠ "+issueLabel(issue),color=Ui.Bad)}
            }
        }
        if(events.isNotEmpty()){
            HorizontalDivider()
            Text(phrase("تنبيهات هذه الجلسة","Session alerts"),fontSize=17.sp)
            events.forEach{event->
                Text(watchTime(event.time)+" · "+event.device+" · "+(if(event.change.raised)phrase("تنبيه: ","Alert: ") else phrase("عاد للطبيعي: ","Recovered: "))+issueLabel(event.change.issue),
                    color=if(event.change.raised)Ui.Bad else Ui.Good,fontSize=13.sp)
            }
        }
    }
}
