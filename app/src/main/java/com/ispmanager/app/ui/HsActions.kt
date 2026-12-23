package com.ispmanager.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.ispmanager.app.data.*
import kotlinx.coroutines.launch

@Composable
internal fun HsActions(vm:AppViewModel,api:RouterApi,selected:List<HsEntry>,sessions:Boolean,
    outside:Boolean,done:()->Unit,close:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val single=selected.singleOrNull()
    var action by remember { mutableStateOf("") }
    var input by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val fields=listOf("Change username","Change password","Change profile","Data limit (MB)","Bind MAC","New validity","Extend validity","Temporary speed")
    val actions=buildList<String> {
        if(sessions) addAll(listOf("Disconnect","Temporary speed"))
        if(single!=null) addAll(listOf("Change username","Change password","Bind MAC"))
        addAll(listOf("Change profile","New validity","Extend validity","Data limit (MB)","Unbind MAC","Disable","Enable","Reset usage","Renew as new","Share / print"))
        if(!sessions) add("Delete")
    }
    AlertDialog(onDismissRequest={if(!working)close()},title={Text(single?.name?:tr("%s cards selected",selected.size))},
        text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if(action.isBlank()){
                    if(single!=null) {
                        Text(listOf(single.profile,single.address,single.mac,single.validity).filter{it.isNotBlank()}.joinToString(" · "))
                    }
                    for(item in actions) TextButton(onClick={
                        action=item
                        input=when(item){
                            "Bind MAC"->single?.mac.orEmpty()
                            "Change username"->single?.name.orEmpty()
                            "New validity"->single?.validity.orEmpty()
                            "Temporary speed"->"15"
                            else->""
                        }
                    }){Text(item,color=if(item=="Delete") Ui.Bad else Ui.Primary)}
                }else{
                    Text(tr(action)+" × "+selected.size)
                    if(action in fields) OutlinedTextField(input,{input=it},singleLine=true,
                        visualTransformation=if(action=="Change password") PasswordVisualTransformation() else VisualTransformation.None,
                        label={ Text(when(action){
                            "Extend validity","New validity" -> "30h / 30d"
                            "Temporary speed" -> "5 / 15 / 30 / 60 min"
                            else -> action
                        }) })
                    if(action=="Change profile") {
                        vm.hotspotInfo.value?.profiles?.forEach { p-> TextButton(onClick={input=p.name}) {Text(p.name)} }
                    }
                    if(action=="Renew as new") Text("Resets first login and usage",color=Ui.Warn)
                    if(action=="Change profile") Text("Active sessions will disconnect",color=Ui.Warn)
                    if(action=="Share / print") Text("PDF includes card credentials",color=Ui.Warn)
                    if(error.isNotBlank()) Text(error,color=Ui.Bad)
                }
            }
        },
        confirmButton={
            if(action.isNotBlank()) TextButton(enabled=!working && error.isEmpty(),onClick={
                working=true
                scope.launch {
                    val faces=mutableListOf<CardFace>()
                    var count=0
                    try {
                        for(r in selected){
                            if(outside && !PhoneVpn.isUp(context)) throw IllegalStateException(tr("Waiting for the secure tunnel"))
                            check(vm.activeConn()?.forMode(vm.outside.value)==api.connection() &&
                                vm.routeState.value in setOf("Local network","Connected via VPN"))
                            val c=api.manageHs(r,sessions,action,input){vm.recordCardBeforeMutation(api,it)}
                            if(c!=null) faces+=CardFace(vm.networkName.value,c.name,c.password,c.validity,c.price,c.profile,vm.networkPhone.value)
                            count++
                        }
                        if(faces.isNotEmpty()) {
                            check(vm.activeConn()?.forMode(vm.outside.value)==api.connection())
                            shareCardsPdf(context,faces,CardTemplate(context).spec(api.connection().id))
                        }
                        done()
                    } catch(e:kotlinx.coroutines.CancellationException){throw e}
                    catch(e:Exception){error="$count / "+selected.size+" · "+(e.message?:tr("Request failed"))}
                    finally {working=false}
                }
            }) { Text(if(working)"Loading..." else "Confirm") }
        },
        dismissButton={TextButton(enabled=!working,onClick={ if(error.isNotEmpty()) done() else if(action.isEmpty())close() else action="" }){Text("Close")}}
    )
}
