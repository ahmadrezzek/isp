package com.ispmanager.app.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.RouterConn
import com.ispmanager.app.data.REST_SESSION_LIMIT
import java.util.UUID

@Composable
fun RouterScreen(vm: AppViewModel, onConnected: () -> Unit, onBack: (() -> Unit)? = null) {
    val conns by vm.connections.collectAsStateWithLifecycle()
    val activeId by vm.activeId.collectAsStateWithLifecycle()
    // null = showing the list, otherwise the draft being edited
    var draft by remember { mutableStateOf<RouterConn?>(if (conns.isEmpty()) newDraft() else null) }

    var removal by remember {mutableStateOf<RouterConn?>(null)}
    val chosen=removal
    if(chosen!=null){
        androidx.activity.compose.BackHandler {removal=null}
        SetupWizardScreen(vm,onDone={removal=null;onConnected()},onManual={removal=null},removal=chosen)
        return
    }
    Column(Modifier.fillMaxSize()) {
        Bar(
            title = if (draft == null) "Routers" else "Connection settings",
            onBack = if (draft != null && conns.isNotEmpty()) ({ draft = null }) else onBack
        )
        val d = draft
        if (d == null) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                RouterSelector(vm)
                val selected=conns.singleOrNull {it.id==activeId}
                if(selected!=null && selected.username=="ispapp" && selected.useHttps && !selected.certFingerprint.isNullOrBlank()){
                    val busy by vm.loading.collectAsStateWithLifecycle()
                    var confirmLimit by remember(selected) { mutableStateOf(false) }
                    val limit = REST_SESSION_LIMIT
                    val title = phrase("رفع حد جلسات www-ssl إلى $limit", "Raise www-ssl session limit to $limit")
                    OutlinedButton(onClick = { confirmLimit = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text(title)
                    }
                    if (confirmLimit) ConfirmDialog(
                        title,
                        selected.name + " · " + selected.host + "\n" + phrase(
                            "يشمل الحد كل مستخدمي الخدمة. إذا كان الحد الحالي $limit أو أكثر فسيبقى كما هو.",
                            "This applies to all users of this service. Limits of $limit or more will be kept."
                        ),
                        phrase("تطبيق", "Apply"),
                        onConfirm = { confirmLimit = false; vm.raiseSessionLimit(selected) },
                        onDismiss = { confirmLimit = false }
                    )
                    OutlinedButton(onClick={removal=selected},modifier=Modifier.fillMaxWidth()){
                        Text(phrase("إزالة ARAM-TEK من ","Remove ARAM-TEK from ")+selected.name+" · "+selected.host,color=Ui.Bad)
                    }
                }
                conns.forEach { c ->
                    Surface(
                        color = Ui.Card,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, if (c.id == activeId) Ui.Primary else Ui.Line, RoundedCornerShape(14.dp))
                    ) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(
                                Modifier.weight(1f).clickable {
                                    vm.setActive(c.id)
                                    onConnected()
                                }
                            ) {
                                Text(c.name.ifBlank { c.host }, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                                Text("${c.host}:${c.port} · ${c.username}", color = Ui.Muted, fontSize = 12.sp)
                                if (c.id == activeId) Text("In use", color = Ui.Primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                            TextButton(onClick = { draft = c }) { Text("Edit") }
                        }
                    }
                }
                Button(onClick = { draft = newDraft() }, modifier = Modifier.fillMaxWidth()) { Text("Add router") }
            }
        } else {
            DraftForm(
                initial = d,
                vm = vm,
                canCancel = conns.isNotEmpty(),
                onCancel = { draft = null },
                onSaved = {
                    draft = null
                    onConnected()
                },
                onDeleted = { draft = null }
            )
        }
    }
}

private fun newDraft() = RouterConn(
    id = UUID.randomUUID().toString(),
    name = "",
    host = "",
    port = 8443,
    username = "",
    password = "",
    useHttps = true,
    certFingerprint = null
)

@Composable
private fun DraftForm(
    initial: RouterConn,
    vm: AppViewModel,
    canCancel: Boolean,
    onCancel: () -> Unit,
    onSaved: () -> Unit,
    onDeleted: () -> Unit
) {
    var name by remember { mutableStateOf(initial.name) }
    var host by remember { mutableStateOf(initial.host) }
    var port by remember { mutableStateOf(initial.port.toString()) }
    var user by remember { mutableStateOf(initial.username) }
    var pass by remember { mutableStateOf(initial.password) }
    var https by remember { mutableStateOf(initial.useHttps) }
    var fingerprint by remember { mutableStateOf(initial.certFingerprint) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var pendingFingerprint by remember { mutableStateOf<String?>(null) }
    var httpAccepted by remember { mutableStateOf(false) }
    fun resetIdentity(){fingerprint=null;pendingFingerprint=null;httpAccepted=false;result=null}
    val validPort=port.trim().toIntOrNull()?.let { it in 1..65535 }==true
    val allowedHttp=!https && httpAccepted && com.ispmanager.app.data.privateSetupHost(host)
    val endpointReady=host.isNotBlank() && user.isNotBlank() && validPort && (https || allowedHttp)
    val exists = vm.connections.value.any { it.id == initial.id }

    fun build() = RouterConn(
        id = initial.id,
        name = name.trim(),
        host = host.trim(),
        port = port.trim().toIntOrNull() ?: if (https) 8443 else 80,
        username = user.trim(),
        password = pass,
        useHttps = https,
        certFingerprint = if (https) fingerprint else null,
        tunnelHost = initial.tunnelHost
    )

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        SectionCard {
            OutlinedTextField(name, { name = it }, label = { Text("Name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                host, { val next=normalizeDigits(it); if(next!=host){host=next;resetIdentity()} },
                enabled=!testing,
                label = { Text("Router address (IP or name)") },
                singleLine = true,
                textStyle = numberStyle(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                port, { val next=normalizeDigits(it); if(next!=port){port=next;resetIdentity()} },
                enabled=!testing,
                textStyle = numberStyle(),
                label = { Text("Port") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(user, { user = it }, enabled=!testing,label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                pass, { pass = it },
                enabled=!testing,
                label = { Text("Password") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Use HTTPS (recommended)", fontSize = 15.sp)
                    if (!https) Text(phrase("يسمح بـ HTTP للاختبار المؤقت فقط. يلزم HTTPS لحفظ الاتصال.", "HTTP is for temporary testing only. HTTPS is required to save."), color = Ui.Bad, fontSize = 12.sp)
                }
                Switch(checked = https, enabled=!testing,onCheckedChange = { https = it; resetIdentity(); if (it && port == "80") port = "8443" })
            }
        }

        if(!https) Row(verticalAlignment=Alignment.CenterVertically){
            androidx.compose.material3.Checkbox(checked=httpAccepted,onCheckedChange={httpAccepted=it},enabled=!testing)
            Text(phrase("أوافق على HTTP غير المشفر داخل شبكة خاصة موثوقة.","I approve unencrypted HTTP on a trusted private network."),color=Ui.Warn,fontSize=12.sp)
        }
        pendingFingerprint?.let { candidate ->
            androidx.compose.material3.AlertDialog(onDismissRequest={pendingFingerprint=null},
                title={Text(phrase("التحقق من شهادة HTTPS","Verify HTTPS certificate"))},
                text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
                    Text(host+":"+port)
                    Text(candidate,fontSize=12.sp)
                    fingerprint?.let{Text(phrase("البصمة السابقة: ","Previous pin: ")+it,color=Ui.Warn,fontSize=12.sp)}
                    Text(phrase("طابق البصمة مع شهادة الراوتر من مصدر موثوق قبل الموافقة. لم تُرسل كلمة المرور.","Compare this pin with the router certificate using a trusted source before approving. No password was sent."))
                }},confirmButton={TextButton(onClick={fingerprint=candidate;pendingFingerprint=null;result=null}){Text(phrase("تحققت من البصمة","I verified the pin"))}},
                dismissButton={TextButton(onClick={pendingFingerprint=null}){Text("Cancel")}})
        }

        result?.let { (ok, text) ->
            Surface(color = if (ok) Ui.GoodBg else Ui.BadBg, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(if (ok) "Connected" else "Failed", fontWeight = FontWeight.Bold, color = if (ok) Ui.Good else Ui.Bad)
                    Text(text, fontSize = 13.sp)
                    if (ok && https && fingerprint != null) {
                        Text("Certificate SHA-256 saved:", color = Ui.Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
                        Text(fingerprint.orEmpty(), fontSize = 10.sp)
                    }
                }
            }
        }

        OutlinedButton(
            enabled = !testing && endpointReady && pendingFingerprint==null,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                testing = true
                result = null
                vm.testConnection(build(),allowedHttp) { ok, text, fp ->
                    testing = false
                    result = ok to text
                    if (ok && https) fingerprint = fp
                    else if (!ok && https && fp!=null) pendingFingerprint=fp
                }
            }
        ) { Text(if (testing) "Testing..." else "Test connection") }

        Button(
            enabled = !testing && endpointReady && pendingFingerprint==null && https && !fingerprint.isNullOrBlank(),
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                vm.saveConnection(build())
                onSaved()
            }
        ) { Text("Save") }

        if (canCancel) TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
        if (exists) {
            TextButton(
                onClick = { vm.deleteConnection(initial.id); onDeleted() },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Delete this router", color = Ui.Bad) }
        }
    }
}
