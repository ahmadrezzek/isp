package com.ispmanager.app.ui

import kotlinx.coroutines.launch
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.RestoreOutcome
import com.ispmanager.app.data.RestoreJournal
import com.ispmanager.app.data.RestoreIntent
import com.ispmanager.app.data.RestorePlan
import com.ispmanager.app.data.backupVersion
import androidx.compose.runtime.rememberCoroutineScope
import org.json.JSONObject
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ispmanager.app.data.ServerApi
import com.ispmanager.app.data.ServerException
import com.ispmanager.app.data.Session
import com.ispmanager.app.data.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.time.Instant

private data class ServerBackup(val router:Int,val copy:Long,val serial:String,val time: Long?, val kind: String, val sizeBytes: Long, val source: String, val note: String,val version:String,val currentSerial:String)

private class BackupList(val rows: List<ServerBackup>, val checkedAt: Long?)

/** Blocking. The copies the server holds of the account's router (the router sends them by itself). */
private fun loadBackups(token: String, tunnel:String?): BackupList {
    if(tunnel.isNullOrBlank())throw ServerException(tr("Select a linked router"))
    val routers = ServerApi.routers(token)
    if (routers.length() == 0) return BackupList(emptyList(), null)
    val row=(0 until routers.length()).map { routers.getJSONObject(it) }.singleOrNull {
        it.optString("tunnel_ip")==tunnel
    } ?: throw ServerException(tr("Select a linked router"))
    val answer = ServerApi.routerBackups(token,row.getInt("id"))
    val arr = answer.optJSONArray("backups") ?: JSONArray()
    val rows = (0 until arr.length()).map { i ->
        val b = arr.getJSONObject(i)
        ServerBackup(row.getInt("id"),b.getLong("id"),b.optString("origin_serial").takeUnless{b.isNull("origin_serial")}.orEmpty(),
            runCatching { Instant.parse(b.optString("created_at")).toEpochMilli() }.getOrNull(),
            b.optString("kind"), b.optLong("size"), b.optString("source"), b.optString("note"),b.optString("ros_version").takeUnless{b.isNull("ros_version")}.orEmpty(),row.optString("serial")
        )
    }
    val checked = if (answer.isNull("checked_at")) null else runCatching { Instant.parse(answer.optString("checked_at")).toEpochMilli() }.getOrNull()
    return BackupList(rows, checked)
}

private fun sourceText(source: String) = when (source) {
    "app" -> phrase("توجد ملاحظة مرتبطة بتغييرات الإعداد","Reported configuration change")
    "external" -> phrase("تغيير دون مصدر مؤكد","Change without confirmed source")
    "first" -> tr("First copy")
    "manual" -> tr("Requested by hand")
    else -> tr("Daily copy")
}

/** The router backups kept on the server, with what was done before each one. */
@Composable
fun ServerBackupsScreen(vm:AppViewModel,onBack: () -> Unit) {
    val id by vm.activeId.collectAsStateWithLifecycle()
    val connections by vm.connections.collectAsStateWithLifecycle()
    val router=connections.singleOrNull{it.id==id}
    androidx.compose.runtime.key(router){
        BackupContent(vm,router?.tunnelHost,onBack)
    }
}

@Composable
private fun BackupContent(vm:AppViewModel,tunnel:String?,onBack:()->Unit){
    val context = LocalContext.current
    val session = remember { Session(context) }
    var list by remember { mutableStateOf<BackupList?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    val journal=remember {vm.activeConn()?.let{RestoreJournal(context,it.id)}}
    var journalRead by remember { mutableStateOf(runCatching{journal?.read()}) }
    var restoreInProgress by remember {mutableStateOf(false)}
    var reviewConfirm by remember{mutableStateOf(false)}
    val pending=journalRead.getOrNull()

    LaunchedEffect(reload) {
        val token = session.token
        if (token == null) { error = tr("Sign in again"); return@LaunchedEffect }
        error = null
        list=null
        if(tunnel.isNullOrBlank()){error=tr("Select a linked router");return@LaunchedEffect}
        try {
            val loaded=withContext(Dispatchers.IO) { loadBackups(token,tunnel) }
            if(session.token==token && vm.activeConn()?.tunnelHost==tunnel)list=loaded
            else error=tr("Select a linked router")
        } catch (e: ServerException) {
            error = tr(e.message ?: "Could not reach the server")
        } catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){
            error=tr("Could not reach the server")
        }
    }

    Column(Modifier.fillMaxSize()) {
        Bar("Backups on the server", onBack = onBack)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("The router sends its settings to the server by itself: once a day and whenever something changes in it. Each copy says what was done before it.", color = Ui.Muted, fontSize = 12.sp)
            error?.let { Text(it, color = Ui.Bad) }
            if(pending!=null || journalRead.isFailure)SectionCard {
                Text(phrase("استعادة سابقة تحتاج مراجعة","Previous restore needs review"),color=Ui.Warn,fontWeight=FontWeight.Bold)
                if(pending!=null){
                    Text(pending.serial+" · "+pending.version+" · #"+pending.copy)
                    Text(phrase("ملف الاستعادة: ","Restore file: ")+pending.file)
                    Text(phrase("نسخة الأمان: ","Safety copy: ")+pending.safety)
                    Text(when(pending.state){
                        "ACCEPTED"->phrase("قُبل الطلب؛ لا يعني ذلك اكتمال الاستعادة.","Request accepted; completion not confirmed.")
                        "REJECTED"->phrase("رفض الراوتر الطلب.","Router rejected the request.")
                        else->phrase("النتيجة غير مؤكدة. افحص الراوتر قبل أي محاولة جديدة.","Outcome unknown. Check router before retrying.")
                    },color=Ui.Warn)
                }
                OutlinedButton(enabled=!restoreInProgress,onClick={reviewConfirm=true}){Text(phrase("راجعت الراوتر محلياً","I checked the router locally"))}
            }
            if(reviewConfirm)ConfirmDialog(phrase("تأكيد مراجعة حالة الراوتر","Confirm router status review"),
                phrase("أزل قفل الاستعادة فقط بعد التأكد من الجهاز والإعدادات والملفات في WinBox. لا تحذف هذه العملية أي ملف.","Clear the restore guard only after checking the device, settings and files in WinBox. No file is deleted."),
                phrase("تمت المراجعة","Reviewed"),true,{
                    reviewConfirm=false
                    try{journal?.acknowledge();journalRead=runCatching{journal?.read()}}catch(e:Exception){journalRead=Result.failure(e)}
                },{reviewConfirm=false})
            val l = list
            when {
                l == null && error == null -> CircularProgressIndicator()
                l != null -> {
                    l.checkedAt?.let { Text(tr("The router last checked in with the server %s.", ago(it)), color = Ui.Muted, fontSize = 12.sp) }
                    if (l.rows.isEmpty()) Text("No copies yet. They appear after the router is linked and has sent its settings.", color = Ui.Muted)
                    l.rows.forEach { b ->
                        SectionCard {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(b.time?.let { ago(it) } ?: "-", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                Text((if (b.kind == "backup") "BACKUP" else "RSC") + "  " + com.ispmanager.app.data.TrafficText.volume(b.sizeBytes), color = Ui.Muted, fontSize = 12.sp)
                            }
                            Text(if(b.serial.isBlank()) phrase("الرقم التسلسلي الأصلي غير مؤكد","Unknown original serial") else b.serial, color=if(b.serial==b.currentSerial) Ui.Muted else Ui.Warn,fontSize=12.sp)
                            Text(sourceText(b.source), color = if (b.source == "external") Ui.Warn else Ui.Muted, fontSize = 13.sp)
                            if (b.note.isNotBlank()) Text(b.note, fontSize = 13.sp)
                            if(b.kind=="backup"){
                                if(backupVersion(b.version))Text("RouterOS "+b.version,color=Ui.Muted,fontSize=12.sp)
                                else Text(phrase("إصدار RouterOS الأصلي غير مؤكد؛ الاستعادة التلقائية غير متاحة لهذه النسخة.","Original RouterOS version is unknown; automatic restore is unavailable."),color=Ui.Warn,fontSize=12.sp)
                                if(journal!=null && pending==null && journalRead.isSuccess && backupVersion(b.version) && b.serial.isNotBlank() && b.serial==b.currentSerial)
                                    RestoreCopy(vm,b,session,journal,restoreInProgress,{restoreInProgress=it},{journalRead=runCatching{journal.read()}})
                            }
                        }
                    }
                }
            }
            OutlinedButton(onClick = { reload++ }, modifier = Modifier.fillMaxWidth()) { Text("Refresh") }
        }
    }
}

@Composable
private fun RestoreCopy(vm:AppViewModel,b:ServerBackup,session:Session,journal:RestoreJournal,otherBusy:Boolean,
    onBusy:(Boolean)->Unit,review:()->Unit){
    val scope=rememberCoroutineScope()
    val selected=remember(b){vm.activeConn()}
    val owner=remember(b){session.token}
    var confirm by remember(b.copy){mutableStateOf(false)}
    var busy by remember(b.copy){mutableStateOf(false)}
    var result by remember(b.copy){mutableStateOf("")}
    OutlinedButton(enabled=!busy && !otherBusy,onClick={confirm=true}){Text(phrase("استرجاع النسخة","Restore backup"))}
    if(result.isNotEmpty())Text(result)
    if(confirm)ConfirmDialog(phrase("استعادة الراوتر","Restore router")+" "+b.serial,
        "#"+b.copy+" · RouterOS "+b.version+"\n"+phrase(
          "تستبدل الإعدادات وكلمات المرور ويُعاد تشغيل الراوتر. ستحفظ نسخة أمان أولاً، ثم يُتحقق من جميع بايتات النسخة. تأكد من إمكانية الدخول محلياً.",
          "This replaces settings and passwords and restarts the router. A safety copy is saved first and all backup bytes are verified. Ensure local access."),
        phrase("استبدال وإعادة تشغيل","Replace and reboot"),true,{
            confirm=false;busy=true;onBusy(true)
            scope.launch{
                result=""
                val file="aram-restore-"+b.copy+"-"+java.util.UUID.randomUUID().toString().replace("-","").take(16)+".backup"
                val safety="isp-before-restore-"+java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))+
                    "-"+java.util.UUID.randomUUID().toString().replace("-","").take(12)
                var stage=0
                try{
                    val api=checkNotNull(vm.connectedApi())
                    fun current()=selected!=null && vm.activeConn()==selected && vm.connectedApi()===api && owner!=null && owner==session.token
                    val started=vm.withRouterRestore(api){
                        check(current() && journal.read()==null){"Review previous restore or target"}
                        val identity=api.identity()
                        require(identity.serial==b.serial && b.serial.isNotBlank() && identity.version==b.version && backupVersion(b.version)){"Router identity or version changed"}
                        require(b.sizeBytes in 1L..134217728L)
                        result=phrase("إنشاء نسخة أمان على الراوتر…","Saving safety backup on the router…")
                        val saved=api.createBackup(safety)
                        check(current() && com.ispmanager.app.data.exactBackupPair(saved,safety)!=null)
                        stage=1
                        val token=checkNotNull(owner)
                        val manifest=withContext(Dispatchers.IO){ServerApi.prepareRestore(token,b.router,b.copy,identity.version)}
                        check(current())
                        val plan=RestorePlan.parse(manifest,b.router,b.copy,b.serial,identity.version,b.sizeBytes)
                        result=phrase("نقل النسخة والتحقق من بصمتها…","Transferring and verifying the backup…")
                        stage=2
                        val staged=api.stageRestoreFile(file,plan,::current){done->
                            result=phrase("التحقق من النسخة: ","Verifying backup: ")+(done*100/plan.size)+"%"
                        }
                        check(current())
                        val live=api.identity()
                        check(live.serial==b.serial && live.version==b.version && current())
                        val confirmation=withContext(Dispatchers.IO){ServerApi.validateRestore(token,plan)}
                        check(current() && plan.matchesValidation(confirmation)){"Restore manifest changed"}
                        val intent=RestoreIntent(b.serial,b.version,b.copy,file,safety)
                        // Survives activity dismissal, lost replies and process death. Never replay the reboot.
                        journal.begin(intent)
                        stage=3
                        val outcome=api.loadVerifiedBackup(staged,::current)
                        journal.outcome(intent,outcome)
                        result=when(outcome){
                            RestoreOutcome.ACCEPTED->phrase("قُبل الطلب. تحقق من الإعدادات بعد عودة الاتصال.","Request accepted. Verify settings after reconnecting.")
                            RestoreOutcome.REJECTED->phrase("رفض الراوتر الاستعادة. راجع السجل والملف.","Router rejected restore. Check its log and file.")
                            RestoreOutcome.UNKNOWN->phrase("تعذّر تأكيد نتيجة الاستعادة. افحص الراوتر قبل إعادة المحاولة.","Restore outcome unknown. Check the router before retrying.")
                        }
                    }
                    if(!started)result=phrase("توجد عملية نسخ أو استعادة قيد التنفيذ.","A backup or restore is already running.")
                }catch(e:kotlinx.coroutines.CancellationException){throw e}
                catch(e:Exception){
                    result=when {
                        stage>=3->phrase("توجد محاولة استعادة تحتاج مراجعة محلية. لن يُعاد طلب التشغيل تلقائياً.","Restore intent requires local review. No automatic reboot retry.")
                        e is ServerException && e.code==409->phrase("تعذّر تأكيد النسخة أو الرقم التسلسلي أو إصدار RouterOS. لم يُرسل طلب الاستعادة.","Backup, serial or RouterOS version could not be confirmed. No restore was sent.")
                        stage>=2->phrase("تعذّر إثبات سلامة الملف المنقول. لم يُرسل طلب إعادة تشغيل.","Transferred file could not be verified. No reboot was requested.")
                        else->phrase("تعذّر إنشاء نسخة الأمان أو التحقق من الراوتر. لم تُنفّذ الاستعادة.","Safety copy or router identity could not be confirmed. No restore was sent.")
                    }+"\n"+safety+" · "+file
                }finally{busy=false;onBusy(false);review()}
            }
        },{confirm=false})
}
