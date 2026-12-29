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

@Composable
internal fun LocalSnmpV3Panel(targets:List<SnmpTarget>,enabled:Boolean,onLegacy:()->Unit,allowed:()->Boolean) {
    if(!enabled){
        Column(Modifier.fillMaxSize().padding(16.dp)){
            Text(phrase("متاح داخل الشبكة المحلية فقط، وليس VPN أو بيانات الهاتف.","Available only on the local network, not VPN or mobile data."),color=Ui.Muted)
        }
        return
    }
    val context=LocalContext.current
    val owner=LocalLifecycleOwner.current
    val currentAllowed by rememberUpdatedState(allowed)
    var host by remember{mutableStateOf("")}
    val selected=targets.firstOrNull{it.host==host}
    var menu by remember{mutableStateOf(false)}
    var user by remember{mutableStateOf("")}
    var auth by remember{mutableStateOf("")}
    var privacy by remember{mutableStateOf("")}
    var algorithm by remember{mutableStateOf(LocalSnmpAuth.SHA256)}
    var busy by remember{mutableStateOf(false)}
    var trigger by remember{mutableIntStateOf(0)}
    var result by remember{mutableStateOf<SnmpIdentity?>(null)}
    var failed by remember{mutableStateOf(false)}
    LaunchedEffect(trigger,enabled,owner){
        if(trigger==0 || !enabled || !busy || selected==null)return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED){
            if(!busy)return@repeatOnLifecycle
            try{
                val network=checkNotNull(localSnmpNetwork(context))
                val device=checkNotNull(selected)
                result=readLocalSnmpV3(context,device.host,user,auth,privacy,algorithm){
                    currentAllowed() && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                        localSnmpNetwork(context)==network
                }
                failed=false
            }catch(e:CancellationException){throw e}
            catch(_:Exception){result=null;failed=true}
            finally{busy=false;auth="";privacy=""}
        }
    }
    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)){
        Text(phrase("SNMPv3 المشفر","Encrypted SNMPv3"),fontSize=20.sp)
        Text(phrase("مصادقة وتشفير authPriv • AES-128 • قراءة فقط","Authenticated and encrypted authPriv • AES-128 • read only"),color=Ui.Muted,fontSize=13.sp)
        TextButton(onClick=onLegacy,enabled=!busy){Text(phrase("الأجهزة القديمة: اختيار SNMPv2c غير المشفر","Legacy devices: choose unencrypted SNMPv2c"))}
        Box{
            OutlinedButton(onClick={menu=true},enabled=!busy && targets.isNotEmpty(),modifier=Modifier.fillMaxWidth()){
                Text(selected?.let{it.name+" · "+it.host}?:phrase("اختر جهازاً مسجلاً","Select a registered device"))
            }
            DropdownMenu(expanded=menu,onDismissRequest={menu=false}){
                targets.forEach{t->DropdownMenuItem(text={Text(t.name+" · "+t.host)},onClick={host=t.host;menu=false;result=null;failed=false})}
            }
        }
        OutlinedTextField(user,{user=it.take(32)},label={Text(phrase("اسم مستخدم SNMPv3","SNMPv3 username"))},singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
        OutlinedTextField(auth,{auth=it.take(128)},label={Text(phrase("كلمة المصادقة","Authentication passphrase"))},visualTransformation=PasswordVisualTransformation(),singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
        OutlinedTextField(privacy,{privacy=it.take(128)},label={Text(phrase("كلمة التشفير","Privacy passphrase"))},visualTransformation=PasswordVisualTransformation(),singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
        Text(phrase("خوارزمية المصادقة","Authentication algorithm"))
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
            FilterChip(selected=algorithm==LocalSnmpAuth.SHA256,onClick={algorithm=LocalSnmpAuth.SHA256},enabled=!busy,label={Text("SHA-256")})
            FilterChip(selected=algorithm==LocalSnmpAuth.SHA1,onClick={algorithm=LocalSnmpAuth.SHA1},enabled=!busy,label={Text("SHA-1")})
        }
        Text(phrase("اختر SHA-1 فقط إذا كان الجهاز لا يدعم SHA-256. لا يوجد انتقال تلقائي إلى بروتوكول أضعف.","Choose SHA-1 only if the device lacks SHA-256. No automatic downgrade."),fontSize=12.sp,color=Ui.Muted)
        Button(onClick={busy=true;result=null;failed=false;trigger++},enabled=selected!=null && !busy && validSnmpV3Credentials(user,auth,privacy),modifier=Modifier.fillMaxWidth()){
            Text(phrase("قراءة آمنة للجهاز","Secure device read"))
        }
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(failed)Text(phrase("لم تنجح القراءة المشفرة. تحقق من المستخدم وكلمات المرور وخوارزميات الجهاز وإعدادات SNMPv3.","Encrypted read failed. Check the user, passwords, algorithms and SNMPv3 settings."),color=Ui.Bad)
        result?.let{r->
            Text(phrase("نجحت القراءة عبر SNMPv3","SNMPv3 read succeeded"),color=Ui.Good)
            Text(phrase("اسم الجهاز","Device name")+": "+r.name.ifBlank{"—"})
            Text(phrase("الوصف","Description")+": "+r.description.ifBlank{"—"})
            Text(phrase("مدة التشغيل","Uptime")+": "+(r.uptimeTicks?.let{"${it/100/3600}h ${it/100/60%60}m"}?:"—"))
        }
        Text(phrase("هذه المرحلة تقرأ هوية الجهاز فقط عبر v3. الفحص الموسع والمراقبة الدورية متاحان حالياً عبر v2c عند اختياره.","This stage reads device identity via v3 only. Extended diagnostics and monitoring currently use explicitly selected v2c."),fontSize=12.sp,color=Ui.Muted)
    }
}
