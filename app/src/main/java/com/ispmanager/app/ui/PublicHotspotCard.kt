package com.ispmanager.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.PublicHotspot
import com.ispmanager.app.data.RouterApi
import com.ispmanager.app.data.tr
import kotlinx.coroutines.*

@Composable
internal fun PublicHotspotCard(vm:AppViewModel) {
    val route by vm.routeState.collectAsStateWithLifecycle()
    val id by vm.activeId.collectAsStateWithLifecycle()
    // A "return" (even a labeled "return@key") straight out of this composable lambda, inlined by the Compose
    // compiler, once made D8 crash with "Method name ... in class '$$$$$NON_LOCAL_RETURN$$$$$' cannot be
    // represented in dex format" — a known trap with early returns inside composable inline lambdas. So there
    // is no return here at all: the body only runs when there is a router to show it for.
    key(id,route) {
        val api=vm.connectedApi()
        if (api!=null) PublicHotspotCardBody(vm,api)
    }
}

@Composable
private fun PublicHotspotCardBody(vm:AppViewModel,api:RouterApi) {
    run {
        var state by remember { mutableStateOf<PublicHotspot.State?>(null) }
        var selected by remember { mutableStateOf<PublicHotspot.State?>(null) }
        var duration by remember { mutableStateOf("15") }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf(false) }
        val scope=rememberCoroutineScope()
        VisibleUpdates(api,busy) {
            while(!busy) {
                state=try { PublicHotspot.read(api).also{error=false} } catch(e:CancellationException){throw e} catch(_:Exception){error=true;null}
                delay(15000)
            }
        }
        val current=state
        val open=current?.token!=null
        SectionCard {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)){
                    Text("Public hotspot")
                    Text(when {
                        current==null && error -> "Check hotspot status"
                        current==null -> "Checking the router..."
                        open && (current.count>0 || current.managed==0) -> "Check hotspot status"
                        open -> "On"
                        current.count==0 -> "No enabled hotspot servers"
                        else -> "Off"
                    },color=if(open) Ui.Warn else Ui.Muted)
                }
                Switch(checked=open,enabled=!busy && current!=null && (open || current.count>0),
                    onCheckedChange={selected=current;duration="15"})
            }
            if(error && current!=null) Text("Check hotspot status",color=Ui.Bad)
        }
        selected?.let { before ->
            val closing=before.token!=null
            val minutes=if(closing) -1 else duration.toIntOrNull()
            AlertDialog(onDismissRequest={selected=null},title={Text("Public hotspot")},text={
                DialogBody {
                    Text(if(closing) "Require cards again?" else "Anyone may get internet without a card. Existing sessions may disconnect.")
                    if(!closing) {
                        Row {
                            for(n in listOf(15,30,60)) TextButton(onClick={duration=n.toString()}) {Text("$n")}
                        }
                        OutlinedTextField(value=duration,onValueChange={v->if(v.length<=4 && v.all{it in '0'..'9'}) duration=v},
                            keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),singleLine=true,
                            label={Text("Minutes (1–1440)")})
                        TextButton(onClick={duration="0"}){Text("Until manually stopped")}
                        if(minutes==0) Text("No automatic closing",color=Ui.Warn)
                    }
                }
            },confirmButton={
                TextButton(enabled=minutes!=null && (closing || minutes in 0..1440),onClick={
                    selected=null
                    busy=true
                    error=false
                    scope.launch {
                        try {
                            check(vm.connectedApi()===api)
                            PublicHotspot.change(api,before,requireNotNull(minutes))
                        } catch(e:CancellationException){throw e} catch(_:Exception){error=true}
                        finally {state=null;busy=false}
                    }
                }) {Text(if(closing) "Turn off" else "Turn on")}
            },dismissButton={TextButton(onClick={selected=null}){Text("Cancel")}})
        }
    }
}
