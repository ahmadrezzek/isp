package com.ispmanager.app.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.*
import kotlinx.coroutines.*
import org.json.JSONObject

private val portable=listOf("lang","theme","font","cutoff","reminder","net_name","net_phone","country","sales_reports","currency")

@Composable
internal fun AccountSync(vm:AppViewModel) {
    val ctx=LocalContext.current
    val token=LocalSupport.current.first ?: return
    val session=remember(token){Session(ctx)}
    val prefs=remember(token){ctx.getSharedPreferences(ctx.accountFile("app_prefs"),0)}
    VisibleUpdates(token,prefs){
        var fetched=false
        while(currentCoroutineContext().isActive && session.token==token){
            try {
                val snapshot=prefs.all
                val dirty=portable.filter{snapshot["dirty:"+it]==true}
                if(!fetched || dirty.isNotEmpty()){
                    val changes=JSONObject()
                    dirty.forEach{changes.put(it,snapshot[it] ?: "")}
                    val reply=withContext(Dispatchers.IO){
                        ServerApi.cloud(token,"settings",changes.takeIf{dirty.isNotEmpty()})
                    }
                    if(session.token!=token)return@VisibleUpdates
                    val remote=reply.optJSONObject("value") ?: JSONObject()
                    val edit=prefs.edit()
                    for(k in portable){
                        if(prefs.all[k]!=snapshot[k])continue
                        if(!remote.has(k)){
                            if(snapshot.containsKey(k))edit.putBoolean("dirty:"+k,true)
                            continue
                        }
                        when(val v=remote.get(k)){
                            is Int->edit.putInt(k,v)
                            is Boolean->edit.putBoolean(k,v)
                            is String->if(k=="lang" && v.isEmpty())edit.remove(k) else edit.putString(k,v)
                        }
                        edit.remove("dirty:"+k)
                    }
                    edit.apply()
                    vm.reloadCloudSettings()
                    fetched=true
                }
                for(marker in prefs.all.keys.filter{it.startsWith("dirty:note-")}){
                    val key=marker.removePrefix("dirty:")
                    val note=prefs.getString(key,"").orEmpty()
                    if(session.token!=token)return@VisibleUpdates
                    withContext(Dispatchers.IO){ServerApi.cloud(token,key,note)}
                    if(session.token==token && prefs.getString(key,"")==note)prefs.edit().remove(marker).apply()
                }
            }catch(e:CancellationException){throw e}
             catch(_:Exception){delay(12000)}
            delay(3000)
        }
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
    val prefs=remember(token){ctx.getSharedPreferences(ctx.accountFile("app_prefs"),0)}
    val k=remember(token,router,user){
        val identity=router.certFingerprint?.replace(":","")?.lowercase()?.ifBlank{null} ?: router.id
        "note-"+java.security.MessageDigest.getInstance("SHA-256").digest((identity+"|"+user).toByteArray()).joinToString(""){"%02x".format(it)}
    }
    key(token,k){
        val marker="dirty:"+k
        var note by remember{mutableStateOf(prefs.getString(k,"").orEmpty())}
        var pending by remember{mutableStateOf(prefs.contains(marker))}
        var unavailable by remember{mutableStateOf(false)}
        var edited by remember{mutableStateOf(false)}
        DisposableEffect(prefs,k){
            val listener=SharedPreferences.OnSharedPreferenceChangeListener { _,name ->
                if(name==marker)pending=prefs.contains(marker)
            }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            onDispose{prefs.unregisterOnSharedPreferenceChangeListener(listener)}
        }
        VisibleUpdates(token,k){
            while(!edited && !prefs.contains(marker)){
                try{
                    val r=withContext(Dispatchers.IO){ServerApi.cloud(token,k)}
                    if(!edited && !prefs.contains(marker) && session.token==token){
                        note=if(r.isNull("value"))"" else r.getString("value")
                        prefs.edit().putString(k,note).apply()
                        unavailable=false
                    }
                    break
                }catch(e:CancellationException){throw e}
                 catch(_:Exception){unavailable=true;delay(15000)}
            }
        }
        SectionCard(phrase("ملاحظة المشترك","Subscriber note")){
            OutlinedTextField(value=note,onValueChange={value->
                if(value.length<=2000 && session.token==token){
                    edited=true
                    note=value
                    pending=true
                    unavailable=false
                    prefs.edit().putString(k,value).putBoolean(marker,true).apply()
                }
            },modifier=Modifier.fillMaxWidth(),minLines=2,maxLines=6,
                placeholder={Text(phrase("مثلاً، بقي ثمن الكابل","Example: cable payment outstanding"))})
            if(pending)Text(phrase("محفوظة محلياً، بانتظار المزامنة","Saved locally, sync pending"))
            else if(unavailable)Text(phrase("تعذر التحقق من نسخة الخادم","Could not check server copy"))
            else if(edited)Text(phrase("تمت المزامنة","Synced"))
        }
    }
}
