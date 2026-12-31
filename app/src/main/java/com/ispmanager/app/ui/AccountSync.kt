package com.ispmanager.app.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.*
import kotlinx.coroutines.*
import org.json.JSONObject

private val portable=listOf("lang","theme","font","cutoff","reminder","net_name","net_phone","country","sales_reports","currency","exchange")
private fun baseKey(k:String)="cloud-base:$k"
private fun conflictKey(k:String)="cloud-conflict:$k"
private fun marker(k:String)="dirty:$k"
private fun value(obj:JSONObject,k:String):Any?=if(obj.has(k)&&!obj.isNull(k))obj.get(k) else null
private fun SharedPreferences.Editor.local(k:String,v:Any?):SharedPreferences.Editor=when(v){
    null->remove(k)
    is Int->putInt(k,v)
    is Boolean->putBoolean(k,v)
    is String->if(k=="lang"&&v.isEmpty())remove(k) else putString(k,v)
    else->error("Invalid cloud setting")
}
private fun localSetting(snapshot:Map<String,*>,k:String):Any?=
    if(k=="lang")snapshot[k] ?: if(snapshot[marker(k)]==true || snapshot.containsKey(baseKey(k)))"" else null else snapshot[k]
private fun sameEdit(p:SharedPreferences,old:Map<String,*>,k:String):Boolean {
    val now=p.all
    return now[k]==old[k] && now[marker(k)]==old[marker(k)] && now[baseKey(k)]==old[baseKey(k)]
}
private fun revision(r:JSONObject):Long=r.getLong("revision").also{require(it>=0)}
private data class SettingConflict(val key:String,val server:Any?,val packed:String)
private fun conflict(p:SharedPreferences,k:String):SettingConflict? =
    p.getString(conflictKey(k),null)?.let{SettingConflict(k,CloudMerge.unpack(it),it)}

private suspend fun syncSettings(p:SharedPreferences,token:String,current:()->Boolean) {
    val snapshot=p.all
    val first=withContext(Dispatchers.IO){ServerApi.cloud(token,"settings")}
    val rev=revision(first)
    if(!current())return
    val remote=first.optJSONObject("value")?:JSONObject()
    val patch=JSONObject()
    val apply=p.edit()
    val sentKeys=mutableListOf<String>()
    var changed=false
    for(k in portable){
        if(!sameEdit(p,snapshot,k))continue
        val base=snapshot[baseKey(k)] as? String
        val server=value(remote,k)
        val mine=localSetting(snapshot,k)
        val dirty=snapshot[marker(k)]==true
        when(CloudMerge.decide(dirty,mine,base!=null,CloudMerge.unpack(base),server)){
            CloudMerge.Decision.APPLY->{
                // Absence is not a command to reset legacy local settings before first sync.
                if(server!=null || base!=null || dirty)apply.local(k,server)
                apply.putString(baseKey(k),CloudMerge.pack(server)).remove(marker(k)).remove(conflictKey(k))
                changed=true
            }
            CloudMerge.Decision.SEND->{
                if(mine==null)continue
                patch.put(k,mine)
                sentKeys.add(k)
            }
            CloudMerge.Decision.CONFLICT->{
                apply.putString(conflictKey(k),CloudMerge.pack(server))
                changed=true
            }
        }
    }
    if(changed)check(apply.commit()){"Cloud settings not saved"}
    if(sentKeys.isEmpty()||!current())return
    val reply=withContext(Dispatchers.IO){ServerApi.cloud(token,"settings",patch,rev)}
    revision(reply)
    if(!current())return
    val updated=reply.getJSONObject("value")
    val edit=p.edit()
    for(k in sentKeys){
        val sent=patch.get(k)
        check(value(updated,k)==sent){"Cloud acknowledgement mismatch"}
        // If the user edited again during the request, retain the later draft, but record
        // the value that was actually acknowledged as its new verified baseline.
        if(p.all[baseKey(k)]!=snapshot[baseKey(k)])continue
        if(sameEdit(p,snapshot,k))edit.remove(marker(k)).remove(conflictKey(k))
        edit.putString(baseKey(k),CloudMerge.pack(sent))
    }
    check(edit.commit()){"Cloud settings acknowledgement not saved"}
}

private suspend fun syncNote(p:SharedPreferences,token:String,k:String,current:()->Boolean) {
    val snapshot=p.all
    if(snapshot[marker(k)]!=true)return
    val mine=snapshot[k] as? String ?: ""
    val base=snapshot[baseKey(k)] as? String
    val r=withContext(Dispatchers.IO){ServerApi.cloud(token,k)}
    val rev=revision(r)
    if(!current()||!sameEdit(p,snapshot,k))return
    val server=if(r.isNull("value"))"" else r.getString("value")
    // A missing note and an explicit deletion have the same effective value, but
    // the revision remains distinct on the server so a stale writer cannot resurrect it.
    val decision=CloudMerge.decide(true,mine,base!=null,CloudMerge.unpack(base),
        if(base==null&&r.isNull("value")&&rev==0L)null else server)
    when(decision){
        CloudMerge.Decision.CONFLICT->check(p.edit().putString(conflictKey(k),CloudMerge.pack(server)).commit())
        CloudMerge.Decision.APPLY->check(p.edit().putString(baseKey(k),CloudMerge.pack(server))
            .remove(marker(k)).remove(conflictKey(k)).commit())
        CloudMerge.Decision.SEND->{
            val reply=withContext(Dispatchers.IO){ServerApi.cloud(token,k,mine,rev)}
            revision(reply)
            val acknowledged=if(reply.isNull("value"))"" else reply.getString("value")
            check(acknowledged==mine){"Note acknowledgement mismatch"}
            if(!current()||p.all[baseKey(k)]!=snapshot[baseKey(k)])return
            val edit=p.edit().putString(baseKey(k),CloudMerge.pack(mine))
            if(sameEdit(p,snapshot,k))edit.remove(marker(k)).remove(conflictKey(k))
            check(edit.commit())
        }
    }
}

@Composable
internal fun AccountSync(vm:AppViewModel,settingsOpen:Boolean) {
    val ctx=LocalContext.current
    val token=LocalSupport.current.first ?: return
    val session=remember(token){Session(ctx)}
    val account=remember(token){session.accountId}
    val file=remember(token){ctx.accountFile("app_prefs")}
    val prefs=remember(token,file){ctx.getSharedPreferences(file,0)}
    fun current()=account>0&&session.accountId==account&&session.token==token&&ctx.accountFile("app_prefs")==file
    var pendingConflict by remember(token){mutableStateOf<SettingConflict?>(null)}
    var dismissed by remember(token,settingsOpen){mutableStateOf<String?>(null)}
    VisibleUpdates(token,prefs){
        var cursor=0
        while(currentCoroutineContext().isActive&&current()){
            try{
                syncSettings(prefs,token,::current)
                if(!current())return@VisibleUpdates
                vm.reloadCloudSettings()
                pendingConflict=portable.firstNotNullOfOrNull{conflict(prefs,it)}
            }catch(e:CancellationException){throw e}catch(_:Exception){}
            if(!current())return@VisibleUpdates
            vm.syncActions()
            val keys=prefs.all.keys.filter{it.startsWith("dirty:note-")}.sorted().map{it.removePrefix("dirty:")}
            if(keys.isNotEmpty()){
                val start=cursor%keys.size
                for(i in 0 until minOf(5,keys.size)){
                    if(!current())return@VisibleUpdates
                    try{syncNote(prefs,token,keys[(start+i)%keys.size],::current)}catch(e:CancellationException){throw e}catch(_:Exception){}
                }
                cursor=(start+minOf(5,keys.size))%keys.size
            }
            delay(10000)
        }
    }
    pendingConflict?.takeIf{dismissed!=it.key+it.packed}?.let { c->
        AlertDialog(onDismissRequest={dismissed=c.key+c.packed},
            title={Text(phrase("تعارض في إعدادات الحساب","Account settings conflict"))},
            text={Column{
                Text(phrase("تغير هذا الإعداد على هاتف آخر. اختر القيمة التي تريد الاحتفاظ بها.","This setting changed on another phone. Choose which value to keep."))
                Text(when(c.key){
                    "lang"->phrase("اللغة","Language")
                    "theme"->phrase("المظهر","Theme")
                    "font"->phrase("حجم الخط","Font size")
                    "cutoff"->phrase("مهلة الدفع","Payment grace period")
                    "reminder"->phrase("رسالة التذكير","Reminder")
                    "net_name"->phrase("اسم الشبكة","Network name")
                    "net_phone"->phrase("هاتف الشبكة","Network phone")
                    "country"->phrase("رمز الدولة","Country code")
                    "sales_reports"->phrase("تقارير المبيعات","Sales reports")
                    "exchange"->phrase("العملة الثانوية وسعر الصرف","Secondary currency and rate")
                    "currency"->phrase("العملة","Currency")
                    else->c.key
                })
                Text(phrase("على هذا الهاتف: ","On this phone: ")+(localSetting(prefs.all,c.key)?.toString()?: "—"))
                Text(phrase("على الخادم: ","On server: ")+(c.server?.toString()?:"—"))
            }},
            confirmButton={TextButton(onClick={
                if(current()&&prefs.getString(conflictKey(c.key),null)==c.packed){
                    prefs.edit().putString(baseKey(c.key),c.packed).putBoolean(marker(c.key),true).remove(conflictKey(c.key)).commit()
                }
                pendingConflict=null
            }){Text(phrase("احتفظ بإعدادي","Keep mine"))}},
            dismissButton={TextButton(onClick={
                if(current()&&prefs.getString(conflictKey(c.key),null)==c.packed){
                    prefs.edit().local(c.key,c.server).putString(baseKey(c.key),c.packed).remove(marker(c.key)).remove(conflictKey(c.key)).commit()
                    vm.reloadCloudSettings()
                }
                pendingConflict=null
            }){Text(phrase("استخدم إعداد الخادم","Use server value"))}})
    }
}

@Composable
internal fun SubscriberNote(vm:AppViewModel,user:String){
    val ctx=LocalContext.current
    val token=LocalSupport.current.first ?: return
    val id by vm.activeId.collectAsStateWithLifecycle()
    val routers by vm.connections.collectAsStateWithLifecycle()
    val router=routers.firstOrNull{it.id==id} ?: return
    val session=remember(token){Session(ctx)}
    val account=remember(token){session.accountId}
    val file=remember(token){ctx.accountFile("app_prefs")}
    val prefs=remember(token,file){ctx.getSharedPreferences(file,0)}
    fun current()=account>0&&session.accountId==account&&session.token==token&&ctx.accountFile("app_prefs")==file
    val k=remember(token,router,user){
        val identity=router.certFingerprint?.replace(":","")?.lowercase()?.ifBlank{null} ?: router.id
        "note-"+java.security.MessageDigest.getInstance("SHA-256").digest((identity+"|"+user).toByteArray()).joinToString(""){"%02x".format(it)}
    }
    key(token,k){
        var note by remember{mutableStateOf(prefs.getString(k,"").orEmpty())}
        var pending by remember{mutableStateOf(prefs.getBoolean(marker(k),false))}
        var conflict by remember{mutableStateOf(prefs.getString(conflictKey(k),null))}
        var unavailable by remember{mutableStateOf(false)}
        DisposableEffect(prefs,k){
            val listener=SharedPreferences.OnSharedPreferenceChangeListener { _,name ->
                if(name==k)note=prefs.getString(k,"").orEmpty()
                if(name==marker(k))pending=prefs.getBoolean(marker(k),false)
                if(name==conflictKey(k))conflict=prefs.getString(conflictKey(k),null)
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose{prefs.unregisterOnSharedPreferenceChangeListener(listener)}
        }
        VisibleUpdates(token,k){
            while(currentCoroutineContext().isActive&&current()){
                if(!prefs.getBoolean(marker(k),false)){
                    val snapshot=prefs.all
                    try{
                        val r=withContext(Dispatchers.IO){ServerApi.cloud(token,k)}
                        revision(r)
                        if(current()&&sameEdit(prefs,snapshot,k)){
                            val server=if(r.isNull("value"))"" else r.getString("value")
                            val base=snapshot[baseKey(k)] as? String
                            if(base==null&&snapshot[k] is String&&snapshot[k]!=server){
                                // Preserve a legacy local value until the two copies are compared.
                                prefs.edit().putBoolean(marker(k),true).commit()
                            }else{
                                prefs.edit().putString(k,server).putString(baseKey(k),CloudMerge.pack(server)).commit()
                            }
                            unavailable=false
                        }
                    }catch(e:CancellationException){throw e}catch(_:Exception){unavailable=true}
                }
                delay(10000)
            }
        }
        SectionCard(phrase("ملاحظة المشترك","Subscriber note")){
            OutlinedTextField(value=note,onValueChange={v->
                if(v.length<=2000&&current()){
                    if(prefs.edit().putString(k,v).putBoolean(marker(k),true).commit()){
                        note=v
                        pending=true
                    }else unavailable=true
                }
            },modifier=Modifier.fillMaxWidth(),minLines=2,maxLines=6,
                placeholder={Text(phrase("مثلاً، بقي ثمن الكابل","Example: cable payment outstanding"))})
            conflict?.let{packed->
                Text(phrase("تغيرت الملاحظة على هاتف آخر. النسخة على الخادم:","This note changed on another phone. Server copy:"))
                Text(CloudMerge.unpack(packed)?.toString().orEmpty())
                TextButton(onClick={
                    if(current()&&prefs.getString(conflictKey(k),null)==packed)
                        prefs.edit().putString(baseKey(k),packed).remove(conflictKey(k)).commit()
                }){Text(phrase("احتفظ بملاحظتي","Keep mine"))}
                TextButton(onClick={
                    if(current()&&prefs.getString(conflictKey(k),null)==packed)
                        prefs.edit().putString(k,CloudMerge.unpack(packed)?.toString().orEmpty())
                            .putString(baseKey(k),packed).remove(marker(k)).remove(conflictKey(k)).commit()
                }){Text(phrase("استخدم نسخة الخادم","Use server copy"))}
            }
            if(pending)Text(phrase("محفوظة محلياً، بانتظار المزامنة","Saved locally, sync pending"))
            else if(unavailable)Text(phrase("تعذر التحقق من نسخة الخادم","Could not check server copy"))
            else Text(phrase("لا توجد تغييرات محلية معلقة","No pending local changes"))
        }
    }
}
