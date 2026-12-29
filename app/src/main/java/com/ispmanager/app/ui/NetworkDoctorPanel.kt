package com.ispmanager.app.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ispmanager.app.data.*
import kotlinx.coroutines.delay

@Composable
private fun doctorAdvice(kind:MapKind):String=when(kind){
    MapKind.ROOT->phrase("تحقق من مسار الاتصال بالراوتر وصلاحيات القراءة.","Check router access and read permissions.")
    MapKind.TX->phrase("افحص منفذ التغذية والكابل والطاقة وعنوان إدارة المرسل.","Check the uplink port, cable, power and transmitter management IP.")
    MapKind.RX->phrase("افحص طاقة المستقبل ومحاذاة الصحون والربط اللاسلكي وعنوان الإدارة.","Check receiver power, alignment, wireless link and management IP.")
    MapKind.TOWER->phrase("افحص السويتش أو الجهاز المستقل والطاقة والكابل داخل البرج.","Check the independent tower device or switch, power and cable.")
    MapKind.SECTOR->phrase("افحص طاقة السكتر ومنفذه وعنوان الإدارة وNetwatch.","Check sector power, port, management IP and Netwatch.")
    MapKind.RECEIVER->phrase("افحص طاقة صحن المشترك وإشارته وNetwatch.","Check subscriber dish power, signal and Netwatch.")
}

@Composable
internal fun NetworkDoctorPanel(layout:MapLayout,evidence:Map<String,DoctorReach>,groups:Set<String>,
    completedAt:Long,checkFailed:Boolean,connected:Boolean,onRefresh:()->Unit,snmpRows:List<DoctorSnmpEvidence> = emptyList(),networkHandle:Long?=null,nodeHosts:Map<String,String> = emptyMap()){
    var now by remember{mutableLongStateOf(SystemClock.elapsedRealtime())}
    LaunchedEffect(Unit){while(true){now=SystemClock.elapsedRealtime();delay(1000)}}
    val fresh=connected && completedAt>0 && now-completedAt in 0L..60_000L
    val result=remember(layout,evidence,groups){diagnoseNetwork(layout,evidence,groups)}
    val health=currentDoctorSnmp(snmpRows,now,networkHandle)
    val conflicts=doctorSnmpConflicts(evidence,nodeHosts,health)
    // A recent direct response contradicts certainty about an outage, but is not the same test as Ping.
    val combined=evidence.mapValues{(id,reach)->if(id in conflicts)DoctorReach.UNKNOWN else reach}
    val combinedResult=remember(layout,combined,groups){diagnoseNetwork(layout,combined,groups)}
    Column(Modifier.fillMaxSize().padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
        Text("Network Doctor",fontSize=21.sp)
        Text(phrase("تحليل للقراءات الحالية من Ping وNetwatch والمسارات المسجلة. لا يثبت السبب الفيزيائي للعطل ولا يغير إعدادات الشبكة.",
            "Analyzes Ping, Netwatch and configured paths. Does not prove the physical cause or change settings."),fontSize=12.sp,color=Ui.Muted)
        OutlinedButton(onClick=onRefresh,enabled=connected,modifier=Modifier.fillMaxWidth()){Text(phrase("إعادة الفحص","Refresh checks"))}
        if(!fresh){
            val message=when{
                !connected->phrase("مسار الراوتر غير متاح؛ لا يمكن تحديد سبب الانقطاع.","Router route unavailable; cause cannot be determined.")
                checkFailed->phrase("تعذرت قراءة الراوتر؛ تحقق من الاتصال والصلاحيات.","Router read failed; check connectivity and permissions.")
                completedAt>0->phrase("القراءات قديمة، أعد الفحص.","Readings are stale; refresh.")
                else->phrase("بانتظار اكتمال دورة الفحص.","Waiting for a complete check.")
            }
            Text(message,color=Ui.Muted)
        }else{
            Text(phrase("عمر القراءة: ","Snapshot age: ")+((now-completedAt)/1000)+" s",fontSize=12.sp,color=Ui.Muted)
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
                Text("● "+phrase("استجاب","Responded")+" "+combinedResult.up,color=Ui.Good)
                Text("● "+phrase("لم يستجب","No reply")+" "+combinedResult.down,color=Ui.Bad)
                Text("? "+phrase("غير مؤكد","Unknown")+" "+combinedResult.unknown,color=Ui.Muted)
            }
            if(conflicts.isNotEmpty())Text(phrase("تعارض بين Ping/Netwatch وSNMP: الجهاز استجاب حديثاً محلياً؛ لا يمكن الجزم بانقطاعه.",
                "Ping/Netwatch conflicts with a recent local SNMP reply; outage is not confirmed."),color=Ui.Muted)
            if(combinedResult.findings.isEmpty())Text(if(combinedResult.unknown>0)phrase("لا توجد نقطة عطل مؤكدة في القراءات المتاحة؛ بعض الأجهزة غير مفحوصة.",
                "No fault candidate in available readings; some devices are unverified.")
                else phrase("جميع الأجهزة المقروءة تستجيب.","All checked devices respond."),color=Ui.Good)
            LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)){
                if(health.isNotEmpty())item{
                    Text(phrase("أدلة SNMP المحلية الحديثة","Recent local SNMP evidence"),fontSize=17.sp)
                }
                items(health,key={"snmp:"+it.target.host}){reading->
                    Card(Modifier.fillMaxWidth()){
                        Column(Modifier.padding(10.dp)){
                            Text(reading.target.name+" · "+reading.target.host)
                            Text(if(reading.encrypted)"SNMPv3" else "SNMPv2c",color=Ui.Muted,fontSize=12.sp)
                            val diag=reading.report.diagnostics
                            val signal=diag?.radios?.mapNotNull{it.signalDbm}?.minOrNull()
                            val temp=diag?.temperatureC
                            Text(phrase("الإشارة الأضعف: ","Weakest signal: ")+(signal?.let{"$it dBm"}?:"—")+" · "+phrase("الحرارة: ","Temp: ")+(temp?.let{"$it °C"}?:"—"),fontSize=13.sp)
                            if(signal!=null && signal<=-75)Text(phrase("إشارة منخفضة؛ تحقق من الربط والمحاذاة.","Low signal; check the link and alignment."),color=Ui.Bad)
                            if(temp!=null && temp>=65)Text(phrase("حرارة مرتفعة وفق حد إرشادي؛ تحقق من مواصفات الجهاز.","High temperature against advisory threshold; check device specifications."),color=Ui.Bad)
                            val down=reading.report.ports.filter{it.admin==1 && (it.operational==2 || it.operational==7)}
                            if(down.isNotEmpty())Text(phrase("واجهات مفعلة لا تعمل: ","Enabled interfaces down: ")+down.joinToString{it.name},fontSize=12.sp)
                            Text(phrase("هذه أدلة إضافية وليست إثباتاً لسبب العطل.","Additional evidence, not proof of the fault cause."),fontSize=12.sp,color=Ui.Muted)
                        }
                    }
                }
                items(combinedResult.findings,key={it.node.id}){finding->
                    Card(Modifier.fillMaxWidth()){
                        Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(5.dp)){
                            Text(finding.node.name,fontSize=18.sp,color=Ui.Bad)
                            Text(when(finding.reason){
                                DoctorReason.FIRST_UNREACHABLE->phrase("أول نقطة لا تستجيب في المسار المسجل","First unreachable point in configured path")
                                DoctorReason.DOWNSTREAM_REACHABLE->phrase("أجهزة بعد هذه النقطة تستجيب؛ قد تكون المشكلة في الإدارة أو مسار بديل.","Downstream devices respond; management access or an alternate path may explain this.")
                                DoctorReason.UPSTREAM_UNKNOWN->phrase("حالة جزء من المسار غير مؤكدة؛ لا يمكن عزل العطل.","Upstream evidence is incomplete; fault cannot be isolated.")
                            },fontSize=13.sp)
                            if(finding.affected>0)Text(phrase("أجهزة أخرى لا تستجيب أسفل المسار: ","Other nonresponding downstream devices: ")+finding.affected,fontSize=13.sp,color=Ui.Muted)
                            health.firstOrNull{it.target.host==nodeHosts[finding.node.id]}?.let{reading->
                                Text(phrase("يوجد رد SNMP حديث من هذا العنوان؛ أعد مقارنة زمن القياس.","Recent SNMP response from this address; compare sample times."),fontSize=12.sp,color=Ui.Muted)
                            }
                            Text(doctorAdvice(finding.node.kind),fontSize=13.sp)
                        }
                    }
                }
            }
        }
    }
}
