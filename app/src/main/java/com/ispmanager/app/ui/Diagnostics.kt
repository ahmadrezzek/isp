package com.ispmanager.app.ui

import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.*
import kotlinx.coroutines.*

@Composable
internal fun Diagnostics(vm:AppViewModel) {
    val ctx=LocalContext.current
    val language by vm.language.collectAsStateWithLifecycle()
    val id by vm.activeId.collectAsStateWithLifecycle()
    val route by vm.routeState.collectAsStateWithLifecycle()
    val mode by vm.routeMode.collectAsStateWithLifecycle()
    val ar=language==Lang.AR
    fun label(a:String,b:String)=if(ar)a else b
    val title=label("تشخيص الاتصال","Diagnostics")
    var show by remember(id){mutableStateOf(false)}
    TextButton(onClick={show=true}){Text(title)}
    if(!show)return
    val checks=remember(id,route,mode,language){mutableStateListOf<Pair<String,Boolean?>>()}
    LaunchedEffect(id,route,mode,language) {
        val c=vm.activeConn()
        val api=vm.connectedApi()
        suspend fun check(name:String,block:suspend ()->Boolean?) {
            val result=try { withContext(Dispatchers.IO){block()} }
                catch(e:CancellationException){throw e} catch(_:Exception){false}
            checks.add(name to result)
        }
        check(label("الإنترنت","Internet")){
            val cm=ctx.getSystemService(ConnectivityManager::class.java)
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)==true
        }
        check("ARAM-TEK"){ServerApi.health()=="Healthy"}
        check(label("الترخيص المحلي","Cached licence")){
            c?.let { Session(ctx).permits(it.tunnelHost) }
        }
        check(label("الشبكة المحلية","Local router")){
            when {
                route=="Local network" -> true
                c==null || mode==2 || c.host.isBlank() || c.host==c.tunnelHost ||
                    !c.useHttps || c.certFingerprint.isNullOrBlank() -> null
                else -> {
                    val session=Session(ctx)
                    val serial=session.knownBoard(c.certFingerprint.orEmpty())
                    if(serial.isNullOrBlank() || !session.permits(c.tunnelHost)) null
                    else serial.equals(RouterApi(c,4,2).identity().serial,true)
                }
            }
        }
        check(label("نفق VPN نشط","VPN active")){if(PhoneVpn.isUp(ctx)) true else if(mode==2 || route=="Connected via VPN") false else null}
        check(label("استجابة الراوتر","Router response")){api?.resources()?.let{true}}
        check(label("صلاحية قراءة الباقات","Profile read permission")){api?.listProfiles()?.let{true}}
    }
    fun line(entry:Pair<String,Boolean?>)=entry.first+" · "+when(entry.second){
        true->label("ناجح","OK")
        false->label("تعذر التحقق","Failed")
        null->label("لم يُفحص","Not tested")
    }
    AlertDialog(onDismissRequest={show=false},title={Text(title)},text={
        Column(Modifier.verticalScroll(rememberScrollState())){
            checks.forEach { Text(line(it),color=when(it.second){true->Ui.Good;false->Ui.Bad;null->Ui.Muted}) }
            if(checks.size<7)Text("…")
        }
    },confirmButton={
        TextButton(enabled=checks.size==7,onClick={
            val share=Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,
                "ARAM-TEK\n"+checks.joinToString("\n"){line(it)})
            try { ctx.startActivity(Intent.createChooser(share,title)) }
            catch(_:android.content.ActivityNotFoundException){vm.message.value=tr("Request failed")}
        }){Text(label("مشاركة التقرير مع الدعم","Share with support"))}
    },dismissButton={TextButton(onClick={show=false}){Text(label("إغلاق","Close"))}})
}
