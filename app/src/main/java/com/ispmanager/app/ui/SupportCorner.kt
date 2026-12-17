package com.ispmanager.app.ui

import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ispmanager.app.data.*
import kotlinx.coroutines.*
import org.json.JSONObject

internal val LocalSupport = staticCompositionLocalOf<Pair<String?,Boolean>> { null to false }
internal fun phrase(ar:String,en:String)=if(I18n.current==Lang.AR)ar else en

@Composable
internal fun BoxScope.SupportCorner(token:String,showNotice:Boolean){
    val ctx=LocalContext.current
    val prefs=remember(token){ctx.getSharedPreferences(ctx.accountFile("news"),0)}
    var seen by remember(token){mutableStateOf(prefs.getLong("seen",0))}
    var data by remember(token){mutableStateOf(JSONObject())}
    var open by remember(token){mutableStateOf(false)}
    val request=com.ispmanager.app.MainActivity.supportRequested
    LaunchedEffect(request.value){ if(request.value){ open=true;request.value=false } }
    var draft by remember(token){mutableStateOf("")}
    var failed by remember{mutableStateOf(false)}
    var sending by remember{mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    val lifecycle=androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(token,open,sending){
        if(sending)return@LaunchedEffect
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED){
            while(isActive){
                try{data=withContext(Dispatchers.IO){ServerApi.support(token,open)};failed=false}
                catch(e:CancellationException){throw e}
                catch(e:Exception){failed=true}
                delay(if(open)8000L else 90000L)
            }
        }
    }
    val notice=data.optJSONObject("notice")
    if(showNotice&&!open&&notice!=null&&notice.optLong("stamp")>seen&&notice.optString("body").isNotBlank()){
        AlertDialog(onDismissRequest={},title={Text("aram-tek")},text={
            androidx.compose.material3.Text(notice.getString("body"),Modifier.verticalScroll(rememberScrollState()))
        },confirmButton={TextButton(onClick={seen=notice.getLong("stamp");prefs.edit().putLong("seen",seen).apply()}){Text(phrase("فهمت","Got it"))}})
    }
    FloatingActionButton(onClick={open=true},containerColor=Color(0xff087b69),contentColor=Color.White,
        modifier=Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end=12.dp,bottom=90.dp).size(50.dp)){
        Text(phrase("دعم","Help"),fontSize=13.sp)
    }
    if(open){
        val scroll=rememberScrollState()
        val messages=data.optJSONArray("messages")
        LaunchedEffect(messages?.let{it.optJSONObject(it.length()-1)?.optLong("stamp")}){scroll.scrollTo(scroll.maxValue)}
        AlertDialog(onDismissRequest={open=false},title={Text(phrase("الدعم الفني","Support"))},text={
            Column{
                Text(phrase("يتاح واتساب بعد 30 دقيقة دون رد. لا ترسل كلمات مرور.","WhatsApp unlocks after 30 minutes without a reply. Never send passwords."),fontSize=12.sp)
                Column(Modifier.weight(1f,false).heightIn(max=270.dp).verticalScroll(scroll)){
                    if(messages!=null)for(i in 0 until messages.length()){
                        val m=messages.getJSONObject(i)
                        val staff=m.getInt("staff")==1
                        androidx.compose.material3.Text((if(staff)"aram-tek" else phrase("أنت","You"))+" · "+java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(m.getLong("stamp")))+"\n"+m.getString("body"),Modifier.padding(vertical=6.dp),color=if(staff)Color(0xff098678) else MaterialTheme.colorScheme.onSurface)
                    }
                }
                if(failed)Text(phrase("تعذّر الاتصال بالدعم","Support unavailable"))
                if(data.optBoolean("whatsapp"))TextButton(onClick={
                    runCatching{ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse("https://wa.me/963937017967")))}
                }){Text("WhatsApp +963937017967")}
                OutlinedTextField(draft,{draft=it.take(1500)},enabled=!sending,maxLines=3,label={Text(phrase("رسالتك","Message"))})
                Text("Powered by ARAM tek team",fontSize=11.sp)
            }
        },dismissButton={TextButton(onClick={open=false}){Text(phrase("إغلاق","Close"))}},confirmButton={
            TextButton(enabled=draft.isNotBlank()&&!sending,onClick={
                val body=draft.trim()
                sending=true
                scope.launch{
                    try{data=withContext(Dispatchers.IO){ServerApi.support(token,true,body)};draft="";failed=false}
                    catch(e:CancellationException){throw e}
                    catch(e:Exception){failed=true}
                    finally{sending=false}
                }
            }){Text(phrase("إرسال","Send"))}
        })
    }
}
