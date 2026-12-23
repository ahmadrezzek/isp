package com.ispmanager.app.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ispmanager.app.BuildConfig
import com.ispmanager.app.data.*
import com.ispmanager.app.service.MonitorService
import kotlinx.coroutines.*
import org.json.JSONObject

@Composable
internal fun ReleasePrompt(){
    val ctx=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var update by remember { mutableStateOf<JSONObject?>(null) }

    LaunchedEffect(lifecycle){
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED){
            run {
                val r=withContext(Dispatchers.IO){runCatching{ServerApi.latestRelease()}.getOrNull()}
                update=r?.takeIf {it.optLong("version_code")>BuildConfig.VERSION_CODE.toLong()}
            }
            awaitCancellation()
        }
    }
    update?.let { r ->
        AlertDialog(onDismissRequest={update=null},
            title={Text(phrase("تحديث متاح","Update available")+" "+r.optString("version_name"))},
            text={Text(r.optString("notes").take(1800),modifier=Modifier.verticalScroll(rememberScrollState()))},
            confirmButton={TextButton(onClick={
                runCatching {ctx.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://aramtek.tech/download/app.apk").buildUpon().appendQueryParameter("sha256",r.getString("sha256")).build()))}
                    .onSuccess {update=null}
                    .onFailure {Toast.makeText(ctx,"https://aramtek.tech",Toast.LENGTH_LONG).show()}
            }) {Text(phrase("تحديث الآن","Update now"))}},
            dismissButton={TextButton(onClick={update=null}){Text(phrase("لاحقًا","Later"))}})
    }
}

@Composable
internal fun RestoreRouters(vm:AppViewModel,connections:List<RouterConn>,ready:()->Unit,home:()->Unit){
    val ctx=LocalContext.current
    val session=remember {Session(ctx)}
    val token=LocalSupport.current.first
    val key=session.vaultKey
    var notice by remember(token){mutableStateOf("")}
    var offered by remember(token){mutableStateOf(false)}
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle,token,key,connections){
        if(token==null || key==null || connections.isEmpty())return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED){
            // Let the wizard finish its immediate upload before retrying.
            for(wait in listOf(15000L,45000L,120000L)){
                delay(wait)
                if(session.token!=token) break
                if(connections.none{session.pendingSync(it)})continue
                for(c in connections){
                    if(!session.pendingSync(c))continue
                    try {
                        withContext(Dispatchers.IO){
                            val row=ServerApi.syncRows(token).single{RouterVault.matches(it,c)}
                            val serial=row.getString("serial")
                            val reachable=listOf(c,c.forMode(true)).distinct().any { target ->
                                ensureActive()
                                runCatching {RouterApi(target,5,3).identity().serial.equals(serial,true)}.getOrDefault(false)
                            }
                            ensureActive()
                            check(reachable && session.token==token && session.pendingSync(c) && vm.connections.value.contains(c))
                            ServerApi.syncSave(token,RouterVault.seal(key,row,c))
                        }
                        if(session.token==token && vm.connections.value.contains(c)){
                            session.markSync(c,false)
                            Toast.makeText(ctx,phrase("تمت المزامنة","Synced")+" · "+c.name,Toast.LENGTH_SHORT).show()
                        }
                    } catch(e:CancellationException){throw e}
                      catch(_:Exception){ /* Keep the pending flag across restarts. */ }
                }
            }
        }
    }
    LaunchedEffect(token,connections){
        if(token==null){ready();return@LaunchedEffect}
        if(key==null){
            if(!offered)notice=phrase("لتفعيل المزامنة، سجّل الخروج ثم ادخل مجدداً على هذا الهاتف.","Sign out and sign back in on this phone to enable sync.")
            offered=true
            ready()
            return@LaunchedEffect
        }
        try {
            val rows=withContext(Dispatchers.IO){ServerApi.syncRows(token)}
            if(token!=session.token)return@LaunchedEffect
            val first=connections.isEmpty()
            var added=false
            var missing=false
            var failed=false
            for(row in rows){
                val local=vm.connections.value.firstOrNull {it.tunnelHost==row.getString("tunnel_ip")}
                if(local!=null){
                    if(row.getString("payload").isEmpty() && RouterVault.matches(row,local)){
                        session.markSync(local,true)
                    }
                    continue
                }
                if(row.getString("payload").isEmpty()){missing=true;continue}
                val c=runCatching{RouterVault.open(key,row)}.getOrNull()
                if(c==null){failed=true;continue}
                val pin=requireNotNull(c.certFingerprint)
                val serial=row.getString("serial")
                if(session.knownBoard(pin)?.equals(serial,true)==false){failed=true;continue}
                session.rememberBoard(pin,serial)
                vm.saveConnection(c)
                added=true
            }
            if(first && added)home()
            if(missing || failed)notice=phrase("تعذرت استعادة بعض الراوترات. زامنها من الهاتف الأصلي قبل تكرار الإعداد.","Some routers need sync from the original phone before setup.")
        } catch(e:CancellationException){throw e}
          catch(_:Exception){if(connections.isEmpty())notice=phrase("تعذر التحقق من الراوترات المحفوظة. تحقق من الاتصال وأعد فتح التطبيق.","Could not check saved routers. Check the connection and reopen the app.")}
        finally { if(isActive)ready() }
    }
    if(notice.isNotEmpty())AlertDialog(onDismissRequest={notice=""},text={DialogBody { Text(notice) } },
        confirmButton={TextButton(onClick={notice=""}){Text(phrase("فهمت","OK"))}})
}

@Composable
internal fun PhoneOptions(vm:AppViewModel){
    val ctx=LocalContext.current
    val scope=rememberCoroutineScope()
    val session=remember {Session(ctx)}
    var busy by remember {mutableStateOf(false)}
    var result by remember {mutableStateOf("")}
    ToneCard()
    SectionCard(phrase("مزامنة الراوترات","Sync routers")){
        Text(phrase("احفظ نسخة مشفرة من اتصال ispapp على الخادم لأجهزتك الأخرى. ستُستبدل النسخة السابقة للاتصالات التي تعمل على هذا الهاتف. لا تشمل كلمة مرور المدير.","Save encrypted ispapp connections for your other devices. Working connections replace previous copies. Admin passwords are excluded."))
        TextButton(enabled=!busy,onClick={
            val token=session.token
            val key=session.vaultKey
            if(key==null || token==null) result=phrase("سجّل الخروج ثم ادخل مجدداً.","Sign out and back in.")
            else scope.launch {
                busy=true
                val skipped=mutableListOf<String>()
                var count=0
                val list=vm.connections.value
                try {
                    withContext(Dispatchers.IO){
                        val rows=ServerApi.syncRows(token)
                        for(c in list){
                            ensureActive()
                            if(session.token!=token)break
                            val row=rows.singleOrNull{RouterVault.matches(it,c)}
                            if(row==null){
                                skipped.add(c.name.ifBlank{c.host})
                                continue
                            }
                            try {
                                val serial=row.getString("serial")
                                val checked=listOf(c,c.forMode(true)).distinct().any { target ->
                                    ensureActive()
                                    runCatching {RouterApi(target,5,3).identity().serial.equals(serial,true)}.getOrDefault(false)
                                }
                                ensureActive()
                                check(checked && session.token==token && vm.connections.value.contains(c))
                                ServerApi.syncSave(token,RouterVault.seal(key,row,c))
                                if(session.token==token && vm.connections.value.contains(c))session.markSync(c,false)
                                count++
                            } catch(e:CancellationException){throw e}
                              catch(_:Exception){
                                if(session.token==token && vm.connections.value.contains(c))session.markSync(c,true)
                                skipped.add(c.name.ifBlank{c.host})
                            }
                        }
                    }
                    result=phrase("تمت مزامنة $count من ${list.size}.","Synced $count of ${list.size}.")+
                        if(skipped.isEmpty()) "" else "\n"+phrase("لم تتم مزامنة ","Not synced · ")+skipped.joinToString()
                } catch(e:CancellationException){throw e}
                  catch(_:Exception){result=phrase("توقفت المزامنة بعد $count. حاول مجدداً.","Sync stopped after $count. Try again.")}
                finally {busy=false}
            }
        }){Text(if(busy)"…" else phrase("مزامنة جميع الراوترات","Sync all routers"))}
        if(result.isNotEmpty())Text(result)
    }
}
