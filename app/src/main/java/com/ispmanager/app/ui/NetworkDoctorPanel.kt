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
    completedAt:Long,checkFailed:Boolean,connected:Boolean,onRefresh:()->Unit){
    var now by remember{mutableLongStateOf(SystemClock.elapsedRealtime())}
    LaunchedEffect(Unit){while(true){now=SystemClock.elapsedRealtime();delay(1000)}}
    val fresh=connected && completedAt>0 && now-completedAt in 0L..60_000L
    val result=remember(layout,evidence,groups){diagnoseNetwork(layout,evidence,groups)}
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
                Text("● "+phrase("استجاب","Responded")+" "+result.up,color=Ui.Good)
                Text("● "+phrase("لم يستجب","No reply")+" "+result.down,color=Ui.Bad)
                Text("? "+phrase("غير مؤكد","Unknown")+" "+result.unknown,color=Ui.Muted)
            }
            if(result.findings.isEmpty())Text(if(result.unknown>0)phrase("لا توجد نقطة عطل مؤكدة في القراءات المتاحة؛ بعض الأجهزة غير مفحوصة.",
                "No fault candidate in available readings; some devices are unverified.")
                else phrase("جميع الأجهزة المقروءة تستجيب.","All checked devices respond."),color=Ui.Good)
            LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)){
                items(result.findings,key={it.node.id}){finding->
                    Card(Modifier.fillMaxWidth()){
                        Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(5.dp)){
                            Text(finding.node.name,fontSize=18.sp,color=Ui.Bad)
                            Text(when(finding.reason){
                                DoctorReason.FIRST_UNREACHABLE->phrase("أول نقطة لا تستجيب في المسار المسجل","First unreachable point in configured path")
                                DoctorReason.DOWNSTREAM_REACHABLE->phrase("أجهزة بعد هذه النقطة تستجيب؛ قد تكون المشكلة في الإدارة أو مسار بديل.","Downstream devices respond; management access or an alternate path may explain this.")
                                DoctorReason.UPSTREAM_UNKNOWN->phrase("حالة جزء من المسار غير مؤكدة؛ لا يمكن عزل العطل.","Upstream evidence is incomplete; fault cannot be isolated.")
                            },fontSize=13.sp)
                            if(finding.affected>0)Text(phrase("أجهزة أخرى لا تستجيب أسفل المسار: ","Other nonresponding downstream devices: ")+finding.affected,fontSize=13.sp,color=Ui.Muted)
                            Text(doctorAdvice(finding.node.kind),fontSize=13.sp)
                        }
                    }
                }
            }
        }
    }
}
