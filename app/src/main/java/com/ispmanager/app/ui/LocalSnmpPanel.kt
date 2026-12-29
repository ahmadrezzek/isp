package com.ispmanager.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
internal fun LocalSnmpPanel(targets:List<SnmpTarget>, local:Boolean, allowed:()->Boolean) {
    val context=LocalContext.current
    val owner=LocalLifecycleOwner.current
    val currentAllowed by rememberUpdatedState(allowed)
    var network by remember { mutableStateOf(localSnmpNetwork(context)) }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while(isActive) { network=localSnmpNetwork(context);delay(500) }
        }
    }
    val enabled=local && network!=null
    // A handover or leaving the panel invalidates credentials and results.
    key(network,local) {
        var target by remember { mutableStateOf<SnmpTarget?>(null) }
        var menu by remember { mutableStateOf(false) }
        var community by remember { mutableStateOf("") }
        var consent by remember { mutableStateOf(false) }
        var trigger by remember { mutableIntStateOf(0) }
        var busy by remember { mutableStateOf(false) }
        var result by remember { mutableStateOf<SnmpIdentity?>(null) }
        var error by remember { mutableStateOf(false) }
        val selected=targets.firstOrNull{it.host==target?.host}
        LaunchedEffect(trigger,enabled,selected,owner) {
            if(trigger==0 || !enabled || selected==null) return@LaunchedEffect
            if(!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@LaunchedEffect
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if(!busy) return@repeatOnLifecycle
                try {
                    val row=readLocalSnmp(context,selected.host,community) {
                        currentAllowed() && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                    }
                    result=row;error=false
                } catch(e:CancellationException){throw e}
                catch(_:Exception){result=null;error=true}
                finally{busy=false;community=""}
            }
        }
        Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text(phrase("فحص SNMP المحلي","Local SNMP check"),fontSize=20.sp)
            if(!enabled) {
                Text(phrase("يتاح SNMP فقط داخل الشبكة المحلية عبر Wi-Fi أو Ethernet، وليس VPN أو بيانات الهاتف.","SNMP is available only on the local Wi-Fi or Ethernet network, not VPN or mobile data."),color=Ui.Muted)
                return@Column
            }
            Text(phrase("SNMPv2c للقراءة فقط؛ كلمة Community غير مشفرة أثناء النقل. استخدم Community مخصصة للقراءة على شبكة موثوقة.","Read-only SNMPv2c; the community is unencrypted in transit. Use a dedicated read-only community on a trusted LAN."),color=Ui.Muted,fontSize=13.sp)
            Box {
                OutlinedButton(onClick={menu=true},enabled=!busy && targets.isNotEmpty(),modifier=Modifier.fillMaxWidth()){
                    Text(selected?.let{it.name+" · "+it.host} ?: phrase("اختر جهازاً مسجلاً","Select a registered device"))
                }
                DropdownMenu(expanded=menu,onDismissRequest={menu=false}){
                    targets.forEach{t->DropdownMenuItem(text={Text(t.name+" · "+t.host)},onClick={target=t;menu=false;result=null;error=false;trigger=0})}
                }
            }
            OutlinedTextField(community,{community=it.take(128)},label={Text("Community (read-only)")},
                visualTransformation=PasswordVisualTransformation(),singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
            Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
                Checkbox(consent,{consent=it},enabled=!busy)
                Text(phrase("أوافق على القراءة عبر SNMPv2c داخل الشبكة","Allow local SNMPv2c read"))
            }
            Button(onClick={busy=true;result=null;error=false;trigger++},enabled=selected!=null && community.isNotBlank() && consent && !busy,
                modifier=Modifier.fillMaxWidth()){Text(phrase("قراءة الجهاز","Read device"))}
            if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if(error) Text(phrase("لا توجد استجابة SNMP مؤكدة. افحص الإعدادات وصلاحية القراءة والاتصال.","No confirmed SNMP response. Check settings, read access and connectivity."),color=Ui.Bad)
            result?.let{
                Text(phrase("اسم الجهاز","Device name")+": "+it.name.ifBlank{"—"})
                Text(phrase("الوصف","Description")+": "+it.description.ifBlank{"—"})
                Text(phrase("مدة التشغيل","Uptime")+": "+(it.uptimeTicks?.let{t->"${t/100/3600}h ${t/100/60%60}m"}?:"—"))
            }
        }
    }
}
