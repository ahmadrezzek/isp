package com.ispmanager.app.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ispmanager.app.data.RemoteRemoval
import com.ispmanager.app.data.RouterLifecycle
import com.ispmanager.app.data.RemovalPlan
import com.ispmanager.app.data.RouterConn
import com.ispmanager.app.data.RouterSetup
import com.ispmanager.app.data.ServerApi
import com.ispmanager.app.data.SetupPolicy
import com.ispmanager.app.data.SetupMethod
import com.ispmanager.app.data.VerifySsh
import com.ispmanager.app.data.VerifyHttps
import com.ispmanager.app.data.setupReason
import com.ispmanager.app.data.SetupFailure
import com.ispmanager.app.data.SetupInput
import com.ispmanager.app.data.SetupNeeds
import com.ispmanager.app.data.SetupStep
import com.ispmanager.app.data.ServerException
import com.ispmanager.app.data.Session
import com.ispmanager.app.data.StepState
import com.ispmanager.app.data.tr
import kotlinx.coroutines.launch

/** The address of the router the phone is connected to by Wi-Fi or cable, as a first guess for the address field. */
private fun guessRouterAddress(context: Context): String {
    return try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return ""
        val caps = cm.getNetworkCapabilities(net)
        val local = caps != null &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        if (!local) return ""
        cm.getLinkProperties(net)?.routes
            ?.firstOrNull { it.isDefaultRoute && it.gateway is java.net.Inet4Address }
            ?.gateway?.hostAddress.orEmpty()
    } catch (e: Exception) {
        ""
    }
}

/**
 * Sets a router up from the app: the person types the router's admin login once, and the app creates its own
 * limited user, turns on the secure access and links the router to the account. The admin login is kept in
 * memory only while this screen is open; it is never saved.
 */
@Composable
fun SetupWizardScreen(vm: AppViewModel, onDone: () -> Unit, onManual: () -> Unit, onWinBox: () -> Unit = onManual, removal:RouterConn?=null) {
    val context = LocalContext.current
    val session = remember { Session(context) }
    val scope = rememberCoroutineScope()
    var host by remember { mutableStateOf(removal?.host ?: guessRouterAddress(context)) }
    var method by remember { mutableStateOf(SetupMethod.Auto) }
    var pendingKey by remember { mutableStateOf("") }
    var trustedKey by remember { mutableStateOf("") }
    var httpsPort by remember { mutableStateOf("") }
    var adminUser by remember { mutableStateOf("admin") }
    var adminPass by remember { mutableStateOf("") }
    var routerName by remember { mutableStateOf("") }
    var serial by remember { mutableStateOf("") }
    var allowHttp by remember { mutableStateOf(false) }
    var needsSerial by remember { mutableStateOf(false) }
    var needsHttp by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val states = remember { mutableStateMapOf<SetupStep, StepState>() }
    val notes = remember { mutableStateMapOf<SetupStep, String>() }

    var pendingHttps by remember { mutableStateOf<VerifyHttps?>(null) }
    var approvedHttps by remember { mutableStateOf<VerifyHttps?>(null) }
    val mode=if(removal==null)0 else 2
    var policy by remember { mutableStateOf(SetupPolicy()) }
    var share by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val token=session.token ?: return@LaunchedEffect
        policy=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { ServerApi.setupPolicy(token) }.getOrDefault(SetupPolicy())
        }
    }
    val setupLabel=phrase("إعداد أو إصلاح الراوتر","Set up or repair router")
    var plan by remember { mutableStateOf<RemovalPlan?>(null) }
    var confirmation by remember { mutableStateOf("") }
    var unlink by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("") }
    var restPrompt by remember { mutableStateOf<kotlinx.coroutines.CompletableDeferred<Boolean>?>(null) }
    var trustRetry by remember { mutableStateOf<kotlinx.coroutines.CompletableDeferred<Boolean>?>(null) }
    var rootPrompt by remember { mutableStateOf<kotlinx.coroutines.CompletableDeferred<Boolean>?>(null) }
    var confirmSetup by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var delegation by remember { mutableStateOf("") }
    val grantNames=mapOf("router" to "Authorize router removal", "account" to "Authorize account deletion", "revoke" to "Revoke authorization")
    fun start(applyRemoval:Boolean=false, grant:String="") {
        val saved=removal ?: vm.connections.value.filter { it.host==host.trim() && it.useHttps && !it.certFingerprint.isNullOrBlank() }
            .singleOrNull()
        val port=if(httpsPort.isBlank() && method==SetupMethod.Auto) saved?.port?.takeIf { it in 1..65535 } else httpsPort.toIntOrNull()
        if(httpsPort.isNotBlank() && (port==null || port !in 1..65535)) {
            error=tr("Enter a port from 1 to 65535."); return
        }
        if (!host.matches(Regex("[A-Za-z0-9_.-]+"))) { error = tr("Enter the router address."); return }
        error = null
        needsSerial = false
        needsHttp = false
        states.clear()
        notes.clear()
        running = true
        scope.launch {
            try {
                if (mode==2) {
                    val target=requireNotNull(removal)
                    val pin=requireNotNull(target.certFingerprint)
                    require(target.useHttps && host==target.host && pin.isNotBlank())
                    val removalToken=session.token
                    val removalAccount=session.accountId
                    val api=com.ispmanager.app.data.RouterApi(target.copy(username=adminUser.trim(),password=adminPass),
                        routeCurrent={session.token==removalToken && session.accountId==removalAccount})
                    api.systemSummary()
                    check(pin.equals(api.seenFingerprint,true))
                    if(!applyRemoval) {
                        val preview=RouterLifecycle.scan(api,session)
                        check(session.knownBoard(pin)?.equals(preview.serial,true)!=false)
                        plan=preview
                        confirmation=""; unlink=false
                    } else {
                        val p=requireNotNull(plan)
                        check(confirmation==p.serial)
                        plan=null
                        if(grant.isNotEmpty()) {
                            RemoteRemoval.delegate(api,session,p,grant)
                            result=tr(if(grant=="revoke") "Authorization revoked" else "Authorized for seven days. Check the owner panel after one minute.")+" · "+p.serial
                            adminPass=""; finished=true
                            return@launch
                        }
                        val auth=session.token
                        val cloud=if(!unlink && auth!=null && p.serverId!=null) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){
                            ServerApi.syncRows(auth).singleOrNull{it.getInt("id")==p.serverId && it.getString("public_key")==p.key}
                        } else null
                        RouterLifecycle.apply(api,session,p,unlink) { progress=it }
                        val cleared=unlink || (auth!=null && cloud!=null && runCatching {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){
                                ServerApi.syncSave(auth,org.json.JSONObject().put("id",p.serverId)
                                    .put("binding",cloud.getString("binding")).put("revision",cloud.getString("revision")).put("forget",true))
                            }
                        }.isSuccess)
                        session.markSync(target,false)
                        vm.connections.value.filter { it.id==target.id && it.host==p.host && it.username=="ispapp" &&
                            api.seenFingerprint!=null && it.certFingerprint==api.seenFingerprint }.forEach { vm.deleteConnection(it.id) }
                        result=tr("Removal steps completed")+" · "+p.serial+"\n"+
                            (if(unlink) tr("Server record removed") else if(cleared) phrase("أزيلت المزامنة وبقيت النسخ الاحتياطية","Sync cleared. Backups retained.") else phrase("لم يتم التحقق من حذف المزامنة","Sync deletion not verified"))+
                            (if(p.review.isEmpty()) "" else "\n"+tr("Review manually")+" · "+p.review.joinToString())
                        finished=true
                        adminPass=""
                    }
                    return@launch
                }
                val linkingToken=requireNotNull(session.token)
                val activePolicy=policy
                val operation=if(saved!=null)1 else 0
                val diagnosticToken=session.token?.takeIf { share && activePolicy.revision>0 }
                val attempt=java.util.UUID.randomUUID().toString().replace("-","")
                var sequence=0
                var previous:kotlinx.coroutines.Job?=null
                val conn: RouterConn = RouterSetup.run(
                    SetupInput(host, adminUser, adminPass, routerName, serial, allowHttp,activePolicy,port,approvedHttps?.takeIf{it.host==host.trim()}?.fingerprint?:saved?.certFingerprint,approvedHttps?.takeIf{it.host==host.trim()}?.port?:saved?.port,method,trustedKey), session, repair=true, approveRest={
                        val answer=kotlinx.coroutines.CompletableDeferred<Boolean>()
                        restPrompt=answer
                        try { answer.await() } finally { restPrompt=null }
                    }, retryTrust={
                        val answer=kotlinx.coroutines.CompletableDeferred<Boolean>()
                        trustRetry=answer
                        try { answer.await() } finally { trustRetry=null }
                    }, approveRoot={
                        val answer=kotlinx.coroutines.CompletableDeferred<Boolean>()
                        rootPrompt=answer
                        try { answer.await() } finally { rootPrompt=null }
                    }
                ) { step, state, note ->
                    states[step] = state
                    notes[step] = note
                    if(diagnosticToken!=null){
                        val reason=if(state==StepState.Failed) setupReason(note) else "none"
                        val seq=++sequence
                        val prior=previous
                        previous=scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            prior?.join()
                            runCatching { ServerApi.setupEvent(diagnosticToken,attempt,seq,activePolicy.revision,operation,step,state,reason) }
                        }
                    }
                }
                // Only now is anything kept on the phone, and only the limited user's login.
                // Running the wizard again for the same router replaces its saved connection instead of adding a second one.
                val same = vm.connections.value.firstOrNull { if (conn.tunnelHost != null) it.tunnelHost == conn.tunnelHost else it.tunnelHost == null && it.host == conn.host }
                val toSave = conn.copy(id = same?.id ?: conn.id)
                check(session.token==linkingToken)
                session.markSync(toSave,true)
                vm.saveConnection(toSave)
                if (vm.activeId.value != toSave.id) vm.setActive(toSave.id)
                vm.retryRoute.value++
                vm.logAct(tr("Router set up from the app"), "router.setup", true)
                adminPass = ""
                val uploaded=runCatching {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){
                        val vault=com.ispmanager.app.data.RouterVault
                        val key=requireNotNull(session.vaultKey)
                        val row=ServerApi.syncRows(linkingToken).single{vault.matches(it,toSave)}
                        check(session.token==linkingToken)
                        ServerApi.syncSave(linkingToken,vault.seal(key,row,toSave))
                    }
                }.isSuccess
                if(uploaded && session.token==linkingToken)session.markSync(toSave,false)
                result=when {
                    uploaded -> phrase("تمت المزامنة مع حسابك","Synced to your account")
                    session.vaultKey==null -> phrase("تم الربط. سجّل الخروج وادخل مجدداً لتفعيل المزامنة.","Linked. Sign out and back in to enable sync.")
                    else -> phrase("تم الربط. المزامنة معلّقة وستُعاد تلقائياً عند فتح التطبيق.","Linked. Sync pending. The app will retry on opening.")
                }
                finished = true
            } catch(e:VerifyHttps) {
                pendingHttps=e; approvedHttps=null
                error=phrase("تحقق من بصمة شهادة الراوتر قبل إعادة المحاولة.","Verify the router HTTPS certificate fingerprint before retrying.")
            } catch(e:VerifySsh) {
                pendingKey=e.fingerprint
                error=tr("Verify the SSH fingerprint before retrying.")
            } catch (e: SetupNeeds) {
                error = e.message
                if (e.kind == SetupNeeds.Kind.Serial) needsSerial = true else needsHttp = true
            } catch (e: SetupFailure) {
                error = e.message
            } catch (e: ServerException) {
                error = tr(e.message ?: "Could not reach the server")
            } catch (e: Exception) {
                error = tr("The setup stopped: %s", e.message ?: e.javaClass.simpleName)
            } finally {
                running = false
            }
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(if(removal==null)setupLabel else tr("Remove ARAM-TEK completely")+" · "+removal.name, fontSize = 26.sp, fontWeight = FontWeight.ExtraBold, color = Ui.Text)
        InlineSupport()
        if (!finished) {
            if(mode==2) Text("Use local admin access",color=Ui.Warn)
            else Text(
                "Connect the phone to the router's Wi-Fi or cable, then type the router's admin login once. The app creates its own limited user, turns on the secure access and links the router to your account. The admin password is used only for this setup and is never saved.",
                color = Ui.Muted, fontSize = 13.sp
            )
            if(mode!=2) Text("The policy permission includes user management. Keep this group exclusive to ispapp.", color = Ui.Warn, fontSize = 13.sp)
            SectionCard {
                OutlinedTextField(
                    host, { host = normalizeDigits(it).trim(); pendingHttps=null;approvedHttps=null;allowHttp=false; pendingKey=""; trustedKey=""; needsHttp=false }, label = { Text("Router address") },
                    singleLine = true, enabled = !running && removal==null, textStyle = numberStyle(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth()
                )
                if(mode!=2) {
                    for(group in SetupMethod.entries.chunked(3)) Row(Modifier.fillMaxWidth()) {
                        group.forEach { option ->
                            OutlinedButton(onClick={
                                method=option; httpsPort=""; pendingHttps=null;approvedHttps=null;allowHttp=false; pendingKey=""; trustedKey=""; error=null
                            },enabled=!running,modifier=Modifier.weight(1f)) {
                                Text((if(option==method)"✓ " else "")+tr(option.name))
                            }
                        }
                    }
                    if(method==SetupMethod.Auto) Text("HTTPS → HTTP → API → SSH",fontSize=13.sp)
                }
                OutlinedTextField(
                    httpsPort, { httpsPort=normalizeDigits(it).trim(); pendingHttps=null;approvedHttps=null;allowHttp=false; pendingKey=""; trustedKey=""; needsHttp=false; plan=null },
                    label={Text(when(method) {
                        SetupMethod.Auto -> tr("HTTPS port (auto: 8443, 443)")
                        SetupMethod.HTTPS -> "HTTPS (8443, 443)"
                        SetupMethod.HTTP -> "HTTP (80)"
                        SetupMethod.API -> "API (8728)"
                        SetupMethod.SSH -> "SSH (22)"
                    })}, singleLine=true, enabled=!running,
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),modifier=Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    adminUser, { adminUser = it }, label = { Text("Router administrator username (any name)") },
                    singleLine = true, enabled = !running, modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    adminPass, { adminPass = it }, label = { Text("Admin password") },
                    singleLine = true, enabled = !running, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    routerName, { routerName = it }, label = { Text("Router name (optional)") },
                    singleLine = true, enabled = !running, modifier = Modifier.fillMaxWidth()
                )
                pendingHttps?.let{candidate->
                    Text(candidate.host+":"+candidate.port+" · SHA-256",fontSize=13.sp)
                    Text(candidate.fingerprint,fontSize=12.sp)
                    candidate.previous?.let{Text(phrase("البصمة السابقة: ","Previous pin: ")+it,color=Ui.Warn,fontSize=12.sp)}
                    Text(phrase("طابق البصمة مع شهادة الراوتر من مصدر موثوق. لم تُرسل كلمة المرور.","Compare the pin with the router certificate using a trusted source. No password was sent."),fontSize=13.sp)
                    Row(verticalAlignment=Alignment.CenterVertically){
                        Checkbox(checked=approvedHttps==candidate,onCheckedChange={approvedHttps=if(it)candidate else null},enabled=!running)
                        Text(phrase("تحققت من بصمة HTTPS","I verified the HTTPS fingerprint"))
                    }
                }
                if (needsSerial) {
                    OutlinedTextField(
                        serial, { serial = it }, label = { Text("Router serial") },
                        singleLine = true, enabled = !running, modifier = Modifier.fillMaxWidth()
                    )
                }
                if (method!=SetupMethod.HTTPS && (mode!=2 || needsHttp)) {
                    if(mode!=2 && method!=SetupMethod.HTTP) Text("API or SSH can temporarily enable www for this phone. REST then uses HTTP.",fontSize=13.sp,color=Ui.Warn)
                    if(pendingKey.isNotBlank()) {
                        Text(pendingKey,fontSize=13.sp)
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Checkbox(checked=trustedKey==pendingKey,onCheckedChange={trustedKey=if(it)pendingKey else ""},enabled=!running)
                            Text("I verified the router SSH fingerprint.")
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = allowHttp, onCheckedChange = { allowHttp = it }, enabled = !running)
                        Text("I accept sending the admin password unencrypted on this trusted network or VPN.", fontSize = 13.sp)
                    }
                }
            }
            if(mode==2 && plan!=null) plan?.let { p ->
                SectionCard {
                    Text(p.model+" · "+p.host+" · "+p.serial,fontWeight=FontWeight.Bold)
                    Text(p.actions.groupingBy { it.path }.eachCount().entries.joinToString("\n") { it.key+" × "+it.value })
                    if(p.review.isNotEmpty()) Text(tr("Review manually")+" · "+p.review.joinToString(),color=Ui.Warn)
                    Text("Back up first. Removing expiry scripts stops automatic card expiry. Other settings may remain.",color=Ui.Bad)
                    if(p.serverId!=null && p.serverRevision!=null && p.review.isEmpty() && p.actions.none{it.path=="/ip/service"}) {
                        TextButton(onClick={unlink=!unlink},enabled=!running) {
                            Text((if(unlink) "☑ " else "☐ ")+tr("Delete server record and backups")+" #"+p.serverId,color=Ui.Bad)
                        }
                    } else Text(phrase("سيبقى سجل الراوتر ونسخه الاحتياطية","Router record and backups retained"))
                    OutlinedTextField(confirmation,{confirmation=it},enabled=!running,singleLine=true,label={Text(phrase("اكتب الرقم التسلسلي للتأكيد","Type the serial number to confirm"))})
                    Button(onClick={confirmDelete=true},enabled=!running && host==p.host && confirmation==p.serial &&
                        (p.actions.isNotEmpty() || unlink)) { Text("Remove ARAM-TEK completely") }
                }
                if(p.serverId!=null && p.key.isNotEmpty()) {
                    SectionCard("Remote removal authorization") {
                        Text("Seven days. The server owner can request deletion without this phone. Shared DNS, HTTPS and card expiry stay local. Back up first.",color=Ui.Warn)
                        val approved=p.actions.filter(RemoteRemoval::included)
                        Text(approved.groupingBy { it.path }.eachCount().entries.joinToString("\n") { it.key+" × "+it.value },fontSize=13.sp)
                        grantNames.forEach { (key,label) ->
                            OutlinedButton(onClick={delegation=key},enabled=!running && host==p.host &&
                                confirmation==p.serial,modifier=Modifier.fillMaxWidth()) {
                                Text(label,color=if(key=="account") Ui.Bad else Ui.Primary)
                            }
                        }
                    }
                    if(delegation.isNotEmpty()) ConfirmDialog(title=tr(grantNames.getValue(delegation)),
                        text=p.serial+" · "+tr(when(delegation){
                            "account" -> "The owner may delete this account, licences, backups and local plan within seven days."
                            "router" -> "The owner may remove this router, its backups and local plan within seven days."
                            else -> "Revoke authorization"
                        }), confirm=tr("Confirm"),danger=true,onConfirm={val g=delegation;delegation="";start(true,g)},onDismiss={delegation=""})
                }
                if(confirmDelete) ConfirmDialog(title=tr("Remove ARAM-TEK completely"),text=p.serial+" · "+
                    (if(unlink) tr("Delete server record and backups") else phrase("ستحذف نسخة الاتصال المتزامنة إن وجدت، وسيبقى السجل والنسخ الاحتياطية","Remove the synced connection if available. Keep record and backups.")),
                    confirm=tr("Remove"),danger=true,onConfirm={confirmDelete=false;start(true)},onDismiss={confirmDelete=false})
            }
            if(mode!=2){
                Text(phrase("بعد نجاح الربط أو الإصلاح، يُحفظ اتصال ispapp مشفّراً في حسابك لاستعادته على أجهزتك. لا تُرفع كلمة مرور المدير.","After setup or repair, your encrypted ispapp connection syncs automatically across your devices. The admin password is excluded."))
                Text(if(policy.revision==0) tr("Using local setup defaults") else
                    tr("Setup #%s · connect timeout %s s · final attempts %s",policy.revision,policy.timeout,policy.retries))
                if(policy.revision>0) Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically){
                    Checkbox(checked=share,onCheckedChange={share=it},enabled=!running)
                    Text(tr("Share setup stages and error categories with support under my account for 30 days. No passwords."))
                }
            }
            if(progress.isNotBlank()) Text(progress)
            restPrompt?.let { answer ->
                androidx.compose.material3.AlertDialog(onDismissRequest={answer.complete(false)},title={Text("REST HTTPS")},
                    text={ DialogBody { Text(phrase("الوصول الآمن معطل. هل تسمح بتفعيل rest-secure؟ تأكد أن جدار الحماية يحصر الوصول بشبكة الإدارة أو VPN.","Enable rest-secure? Confirm your firewall limits access to the management network or VPN.")) } },
                    confirmButton={TextButton(onClick={answer.complete(true)}){Text(phrase("تفعيل","Enable"))}},
                    dismissButton={TextButton(onClick={answer.complete(false)}){Text("Cancel")}})
            }
            trustRetry?.let { answer ->
                androidx.compose.material3.AlertDialog(onDismissRequest={answer.complete(false)},
                    title={Text(phrase("تعذّر التحقق من شهادة الخادم","Server certificate not trusted"))},
                    text={DialogBody { Text(phrase("الثقة بالجذور المدمجة معطلة. يمكن لمدير الراوتر مراجعة builtin-trust-anchors في WinBox. تفعيلها يوسّع الثقة لخدمات أخرى. لن يغيّر التطبيق هذا الإعداد. بعد المراجعة أعد الفحص أو انتقل لخيار الشهادة المنفردة.",
                        "Built-in roots are disabled. An administrator can review builtin-trust-anchors in WinBox. Enabling it expands trust for other services. The app will not change it. Retry after review or see the single certificate option.")) } },
                    confirmButton={TextButton(onClick={answer.complete(true)}){Text(phrase("إعادة الفحص","Retry check"))}},
                    dismissButton={TextButton(onClick={answer.complete(false)}){Text(phrase("خيار الشهادة","Certificate option"))}})
            }
            rootPrompt?.let { answer ->
                androidx.compose.material3.AlertDialog(onDismissRequest={answer.complete(false)},title={ Text("Trust ISRG Root X1 on this router?") },
                    text={ DialogBody { Text(tr("The router could not verify aramtek.tech. Install this public root for all router services that use its trust store? Existing certificates will be kept.")+"\nSHA-256\n"+com.ispmanager.app.data.RootTrust.digest) } },
                    confirmButton={ TextButton(onClick={answer.complete(true)}) { Text("Install certificate") } },
                    dismissButton={ TextButton(onClick={answer.complete(false)}) { Text("Cancel") } })
            }
            if(mode==0) Text(phrase(
                "يفحص التطبيق الراوتر تلقائياً. إذا وجد إعدادات ARAM-TEK المعروفة يصلحها، وإلا يبدأ إعداداً جديداً.",
                "The app checks your router and repairs recognized ARAM-TEK settings or starts a new setup."
            ))
            if(confirmSetup) ConfirmDialog(title=tr("Confirm router changes"),
                text=tr("Setup may create or repair the app user, HTTPS certificate, WireGuard tunnel, monitoring and backup schedules. Existing ARAM-TEK tunnel settings may be replaced. Continue?"),
                confirm=tr("Confirm"),onConfirm={confirmSetup=false;start()},onDismiss={confirmSetup=false})
            Button(onClick = { if(mode==2) start() else confirmSetup=true }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                Text(when {
                    mode==2 -> phrase("فحص دون تغييرات","Scan without changes")
                    running -> phrase("جارٍ إعداد الراوتر أو إصلاحه…","Setting up or repairing…")
                    else -> setupLabel
                })
            }
        }

        if (states.isNotEmpty()) {
            SectionCard {
                SetupStep.values().forEach { step ->
                    StepRow(tr(step.title), states[step] ?: StepState.Waiting, notes[step].orEmpty())
                }
            }
        }
        error?.let { Text(it, color = Ui.Bad, fontSize = 13.sp) }

        if (finished) {
            if(result.isNotBlank()) Text(result)
            if(mode!=2) Text("The router is ready. The app talks to it with its own limited user.", color = Ui.Good, fontSize = 14.sp)
            Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Continue") }
        } else {
            if(mode==0) TextButton(onClick=onWinBox,enabled=!running,modifier=Modifier.fillMaxWidth()){
                Text(tr("New installation via WinBox script"))
            }
            if(mode!=2) TextButton(onClick = onManual, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                Text("I prefer to enter the connection by hand")
            }
            if (states.isEmpty()) {
                Text(
                    "The router needs RouterOS 7 with the web service on (IP > Services). Linking needs RouterOS 7.13 or newer and an internet connection on the router.",
                    color = Ui.Muted, fontSize = 12.sp
                )
            }
        }
    }
}

@Composable
private fun StepRow(title: String, state: StepState, note: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        when (state) {
            StepState.Waiting -> Icon(Icons.Filled.RadioButtonUnchecked, null, tint = Ui.Muted, modifier = Modifier.size(22.dp))
            StepState.Running -> CircularProgressIndicator(Modifier.size(20.dp).padding(1.dp), strokeWidth = 2.dp)
            StepState.Done -> Icon(Icons.Filled.CheckCircle, null, tint = Ui.Good, modifier = Modifier.size(22.dp))
            StepState.Warning -> Icon(Icons.Filled.Warning, null, tint = Ui.Warn, modifier = Modifier.size(22.dp))
            StepState.Failed -> Icon(Icons.Filled.Error, null, tint = Ui.Bad, modifier = Modifier.size(22.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Ui.Text)
            if (note.isNotBlank() && state != StepState.Failed) {
                Text(note, fontSize = 12.sp, color = if (state == StepState.Warning) Ui.Warn else Ui.Muted)
            }
        }
    }
}
