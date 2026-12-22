package com.ispmanager.app.ui

import kotlinx.coroutines.launch
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.BackupGate
import com.ispmanager.app.data.RestoreOutcome
import com.ispmanager.app.data.requestRestore
import com.ispmanager.app.data.stagedBackupMatches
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

private data class ServerBackup(val router:Int,val copy:Long,val serial:String,val time: Long?, val kind: String, val sizeBytes: Long, val source: String, val note: String)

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
        ServerBackup(row.getInt("id"),b.getLong("id"),row.getString("serial"),
            runCatching { Instant.parse(b.optString("created_at")).toEpochMilli() }.getOrNull(),
            b.optString("kind"), b.optLong("size"), b.optString("source"), b.optString("note")
        )
    }
    val checked = if (answer.isNull("checked_at")) null else runCatching { Instant.parse(answer.optString("checked_at")).toEpochMilli() }.getOrNull()
    return BackupList(rows, checked)
}

private fun sourceText(source: String) = when (source) {
    "app" -> tr("Changed from the app")
    "external" -> tr("Changed outside the app (WinBox or another tool)")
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
    androidx.compose.runtime.key(id,router?.tunnelHost){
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
                            Text(sourceText(b.source), color = if (b.source == "external") Ui.Warn else Ui.Muted, fontSize = 13.sp)
                            if (b.note.isNotBlank()) Text(b.note, fontSize = 13.sp)
                            if(b.kind=="backup") RestoreCopy(vm,b,session)
                        }
                    }
                }
            }
            OutlinedButton(onClick = { reload++ }, modifier = Modifier.fillMaxWidth()) { Text("Refresh") }
        }
    }
}

@Composable
private fun RestoreCopy(vm:AppViewModel,b:ServerBackup,session:Session){
    val scope=rememberCoroutineScope()
    val selected=remember(b){vm.activeConn()}
    val owner=remember(b){session.token}
    var confirm by remember(b.copy){mutableStateOf(false)}
    var busy by remember(b.copy){mutableStateOf(false)}
    var result by remember(b.copy){mutableStateOf("")}
    OutlinedButton(enabled=!busy,onClick={confirm=true}){ Text(phrase("استرجاع النسخة","Restore backup")) }
    if(result.isNotEmpty())Text(result)
    if(confirm)ConfirmDialog(phrase("استعادة الراوتر","Restore router")+" "+b.serial,
        "#"+b.copy+" · "+java.util.Date(b.time?:0L)+"\n"+phrase("تستبدل الإعدادات وكلمات المرور ويُعاد تشغيل الراوتر. احفظ نسخة حالية وتأكد من تطابق إصدار النظام وإمكانية الدخول محلياً.","Replaces settings and passwords and restarts the router. Save a current copy, check the OS version and have local access."),
        phrase("استبدال وإعادة تشغيل","Replace and reboot"),true,{
            confirm=false;busy=true
            scope.launch{
                result=""
                val file="aram-restore-"+b.copy+"-"+java.util.UUID.randomUUID().toString().take(8)+".backup"
                try{
                    val started=BackupGate.exclusive {
                        val api=checkNotNull(vm.connectedApi())
                        fun current()=selected!=null && vm.activeConn()==selected && vm.connectedApi()===api && owner!=null && owner==session.token
                        check(current())
                        check(api.identity().serial==b.serial&&b.serial.isNotBlank())
                        check(current())
                        val token=checkNotNull(owner)
                        val d=withContext(Dispatchers.IO){ServerApi.prepareRestore(token,b.router,b.copy)}
                        check(current() && d.getString("serial")==b.serial)
                        val ticket=d.getString("ticket")
                        check(ticket.matches(Regex("[a-f0-9]{64}")))
                        result=phrase("نقل النسخة عبر النفق…","Transferring over VPN…")
                        api.call("POST","/tool/fetch",JSONObject().put("url","http://10.99.0.1:8080/routers/${b.router}/backups/${b.copy}/restore").put("http-header-field","X-Restore: $ticket").put("dst-path",file).put("http-max-redirect-count","0"))
                        check(current())
                        val saved=JSONArray(api.call("GET","/file?name=$file&.proplist=name,size"))
                        check(stagedBackupMatches(saved,file,b.sizeBytes))
                        check(current() && api.identity().serial==b.serial)
                        val outcome=requestRestore(::current){
                            api.call("POST","/system/backup/load",JSONObject().put("name",file).put("password",""))
                        }
                        result=when(outcome){
                            RestoreOutcome.ACCEPTED -> phrase("قبل الراوتر الطلب. تحقق من الإعدادات بعد عودة الاتصال.","Request accepted. Verify settings after reconnecting.")
                            RestoreOutcome.REJECTED -> phrase("رفض الراوتر الاستعادة. راجع سجل الراوتر والملف في WinBox.","Router rejected restore. Check its log and the file in WinBox.")
                            RestoreOutcome.UNKNOWN -> phrase("تعذر تأكيد نتيجة الاستعادة. تحقّق من الراوتر قبل إعادة المحاولة.","Restore outcome unknown. Check the router before retrying.")
                        }+" "+file
                    }
                    if(!started)result=phrase("توجد عملية نسخ أو استعادة قيد التنفيذ.","A backup or restore is already running.")
                }catch(e:kotlinx.coroutines.CancellationException){throw e}
                catch(e:Exception){
                    result=if(e is ServerException&&e.code==409)phrase("تعذّر إثبات جهاز النسخة الأصلية. اختر نسخة حديثة.","Original serial unknown. Choose a recent copy.")
                    else phrase("تعذرت الاستعادة. تحقق من النفق والصلاحيات والرقم التسلسلي. افحص الملفات واحذف أي نسخة متبقية.","Restore failed. Check tunnel, permissions and serial. Remove any leftover file.")+" "+file
                }finally{
                    busy=false
                }
            }
        },{confirm=false})
}
