package com.ispmanager.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Switch
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import android.provider.Settings
import android.content.Intent
import android.net.Uri
import android.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun WanOptions(vm:AppViewModel) {
    val context=LocalContext.current
    val prefs=remember { context.getSharedPreferences("wan_overlay",0) }
    var show by remember { mutableStateOf(prefs.getBoolean("show",false)) }
    var both by remember { mutableStateOf(prefs.getBoolean("both",true)) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var pending by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    DisposableEffect(owner, context) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME && (pending || show)) {
                show = Settings.canDrawOverlays(context)
                prefs.edit().putBoolean("show",show).apply()
                pending = false
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    Row(verticalAlignment=Alignment.CenterVertically){
        Text("Draggable WAN indicator",modifier=Modifier.weight(1f))
        Switch(checked=show,onCheckedChange={ on ->
            if(on && !Settings.canDrawOverlays(context)) {
                pending = true
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + context.packageName)))
                }.recoverCatching {
                    context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                }.onFailure {
                    pending = false
                    vm.message.value = it.message
                }
            } else { show=on; prefs.edit().putBoolean("show",on).apply() }
        })
    }
    if(show) {
        Row(verticalAlignment=Alignment.CenterVertically){
            Text("Show upload too",modifier=Modifier.weight(1f))
            Switch(checked=both,onCheckedChange={both=it;prefs.edit().putBoolean("both",it).apply()})
        }
        @Composable fun choices(key:String,title:String,values:List<Int>,labels:List<String>){
            var choice by remember(key){mutableStateOf(prefs.getInt(key,values.first()))}
            Text(title)
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                values.forEachIndexed { i,n -> FilterPill(labels[i],choice==n){choice=n;prefs.edit().putInt(key,n).apply()} }
            }
        }
        choices("font","Font size",listOf(13,16,20),listOf("13","16","20"))
        choices("opacity","Background opacity",listOf(160,65,230),listOf("63%","25%","90%"))
        choices("color","Text color",listOf(Color.WHITE,Color.CYAN,Color.GREEN),listOf("⚪","🔵","🟢"))
        Text("Drag the indicator to move it. It uses the live WAN service.",color=Ui.Muted)
    }
}

@Composable
internal fun CollectorOptions(vm:AppViewModel){
    val id by vm.activeId.collectAsStateWithLifecycle()
    val on by vm.collectPpp.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    LaunchedEffect(id){vm.readCollector()}
    SectionCard("Broadband statistics"){
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text("Collect PPPoE usage for 30 days",modifier=Modifier.weight(1f))
            Switch(checked=on==true,enabled=on!=null && !loading,onCheckedChange={vm.setCollector(it)})
        }
        var cap by remember(id) { mutableStateOf(vm.capacity()) }
        androidx.compose.material3.OutlinedTextField(cap,{ value ->
            if(value.length<=8 && value.all{it in '0'..'9'}){cap=value;vm.setCapacity(value)}
        },label={Text("WAN download capacity (Mbps)")},singleLine=true)
        if(on==null) Text("Check the router setup",color=Ui.Warn)
        OutlinedButton(onClick={vm.repairNow()},enabled=!loading,modifier=Modifier.fillMaxWidth()){Text("Update and repair router settings")}
    }
}
