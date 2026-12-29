package com.ispmanager.app.ui

import android.content.Intent
import com.ispmanager.app.service.ActivationNotice
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import com.ispmanager.app.data.PhoneVpn
import com.ispmanager.app.service.MonitorService
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.ispmanager.app.BuildConfig
import com.ispmanager.app.data.LicenceCheck
import com.ispmanager.app.data.tr
import com.ispmanager.app.data.ServerApi
import com.ispmanager.app.data.ServerException
import com.ispmanager.app.data.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

internal val LocalLogout = androidx.compose.runtime.staticCompositionLocalOf<() -> Unit> { {} }
sealed interface GateState {
    data object Checking : GateState
    data object SignedOut : GateState
    data class Pending(val waText: String) : GateState
    data class Blocked(val message: String) : GateState
    data object AwaitingLicence : GateState
    data object SetupOnly : GateState
    data object Expired : GateState
    data object Granted : GateState
}

/** Shows the app only for a signed-in account with at least one valid licence. */
@Composable
fun AccountGate(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val session = remember { Session(context) }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<GateState>(GateState.Checking) }
    var round by remember { mutableIntStateOf(0) }

    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var warning by remember { mutableStateOf("") }
    var exiting by remember { mutableStateOf(false) }
    if(com.ispmanager.app.BuildConfig.HAS_FIREBASE && (state==GateState.Granted || state==GateState.SetupOnly)) {
        session.token?.let { PushRegistration(it) }
    }
    val logout:()->Unit={
        if(!exiting) {
            exiting=true
            state=GateState.Checking
            warning=""
            com.ispmanager.app.service.PushReceiver.reset(context)
            MonitorService.stop(context)
            (context as? androidx.fragment.app.FragmentActivity)?.viewModelStore?.clear()
            scope.launch {
                withContext(Dispatchers.IO) {
                    val old=session.token
                    session.clearSession()
                    runCatching { if(PhoneVpn.isUp(context)) PhoneVpn.down(context) }
                    if(old!=null) runCatching { ServerApi.logout(old) }
                }
                com.ispmanager.app.service.StatusWidget.refresh(context)
                state=GateState.SignedOut
                exiting=false
            }
        }
    }
    LaunchedEffect(round,exiting) {
        if(exiting)return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if(round>0 && session.token==null && state!=GateState.Checking)return@repeatOnLifecycle
            var shown=""
            while(isActive) {
                if(session.token==null) {
                    if(state==GateState.Checking) state=session.waitingMessage?.let { GateState.Pending(it) } ?: GateState.SignedOut
                    break
                }
                val waiting=state==GateState.AwaitingLicence
                val result=withContext(Dispatchers.IO){checkAccess(session,waiting)}
                ensureActive()
                if(exiting)break
                if(result==GateState.Expired || result==GateState.SignedOut){logout();break}
                com.ispmanager.app.data.I18n.current=com.ispmanager.app.data.AppPrefs(context).language
                state=result
                if(result==GateState.AwaitingLicence) {
                    delay(15000L)
                    continue
                }
                if(result!=GateState.Granted) break
                val licences=session.windows()
                val now=System.currentTimeMillis()
                val grace=licences.filter { it.paid<=now && now<minOf(it.end,it.offline) }
                val key=grace.joinToString { it.serial+it.end }
                if(key.isNotEmpty() && key!=shown) {
                    warning=grace.joinToString("\n"){it.serial+" · "+java.text.SimpleDateFormat("yyyy-MM-dd HH:mm",java.util.Locale.US).format(java.util.Date(it.end))}
                }
                if(key.isEmpty())warning=""
                shown=key
                val next=licences.flatMap{listOf(it.paid,it.end,it.offline)}.filter{it>now}.minOrNull() ?: now+60000L
                delay((next-now).coerceIn(250L,60000L))
            }
        }
    }

    val gateLang=com.ispmanager.app.data.I18n.current
    val gateDirection=if(gateLang==com.ispmanager.app.data.Lang.AR)
        androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr
    androidx.compose.runtime.CompositionLocalProvider(
        LocalLang provides gateLang,
        androidx.compose.ui.platform.LocalLayoutDirection provides gateDirection
    ) {
    when (val s = state) {
        GateState.Checking -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        GateState.SignedOut -> AuthScreen(
            session = session,
            onSignedIn = { state = GateState.Checking; round++ },
            onPending = { state = GateState.Pending(it) },
        )
        is GateState.Pending -> PendingScreen(
            waText = s.waText, session = session,
            onApproved = {
                android.widget.Toast.makeText(context,phrase("تم تفعيل حسابك","Account activated"),android.widget.Toast.LENGTH_LONG).show()
                state=GateState.Checking
                round++
            },
            onBack = { state = GateState.SignedOut },
        )
        GateState.AwaitingLicence -> BlockedScreen(
            title = phrase("تم تفعيل حسابك","Your account is activated"),
            message = phrase("بانتظار إضافة الترخيص من الإدارة. سنتحقق تلقائياً، ولا تحتاج لتسجيل الدخول مجدداً.",
                "Waiting for the owner to add a licence. We will check automatically without another sign-in."),
            onRetry = { state=GateState.Checking; round++ },
            onSignOut = logout
        )
        is GateState.Blocked -> BlockedScreen(
            message = s.message,
            onRetry = { state = GateState.Checking; round++ },
            onSignOut = logout
        )
        GateState.SetupOnly -> {
            val vm:AppViewModel=androidx.lifecycle.viewmodel.compose.viewModel()
            var manual by remember { mutableStateOf(false) }
            val retry:()->Unit={ state=GateState.Checking; round++; Unit }
            Column(Modifier.fillMaxSize()) {
                Text(tr("Your licence starts when the router first connects."),modifier=Modifier.padding(12.dp))
                androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth()) {
                    androidx.compose.material3.TextButton(onClick=retry) { Text("Try again") }
                    TextButton(onClick=logout){Text(tr("Sign out"))}
                }
                Box(Modifier.weight(1f)) {
                    if(manual) AddRouterScreen(onDone=retry)
                    else SetupWizardScreen(vm,onDone=retry,onManual={manual=true},onWinBox={manual=true})
                    session.token?.let {SupportCorner(it,true)}
                }
            }
        }
        GateState.Expired -> Unit
        GateState.Granted -> {
            androidx.compose.runtime.CompositionLocalProvider(LocalLogout provides logout, LocalSupport provides (session.token to warning.isEmpty())) { content() }
            if(warning.isNotEmpty()) androidx.compose.material3.AlertDialog(
                onDismissRequest={warning=""},
                title={Text(tr("Licence renewal required"))},
                text={DialogBody { Text(tr("Your licence expired. Renew before the 72-hour grace period ends. Local deadline by router:")+"\n"+warning) } },
                confirmButton={TextButton(onClick={warning=""}) { Text(tr("Continue")) }}
            )
        }
    }
    }
}

/** Runs on Dispatchers.IO. Online: fresh licence list. Offline: cached list within its grace period. */
private fun checkAccess(session: Session, waiting:Boolean): GateState {
    val token = session.token ?: return GateState.SignedOut
    return try {
        val pem = session.publicKeyPem ?: ServerApi.publicKey().also { session.publicKeyPem = it }
        val response = ServerApi.licenceResponse(token)
        if(session.token!=token)return GateState.SignedOut
        if(!session.cacheLicences(token,response)){session.invalidateLicences(token);return GateState.Blocked(tr("Connect to the internet to verify your licence."))}
        val list=response.getJSONArray("licences")
        when {
            list.length()!=0 -> grant(list,pem,session.accountId)
            response.optBoolean("setup_allowed") -> GateState.SetupOnly
            response.optBoolean("awaiting_licence") -> GateState.AwaitingLicence
            else -> grant(list,pem,session.accountId)
        }
    } catch (e: ServerException) {
        if(e.code!=0)session.invalidateLicences(token)
        when (e.code) {
            401 -> GateState.SignedOut
            0 -> if(waiting) GateState.AwaitingLicence else offline(session)
            else -> GateState.Blocked(tr(e.message ?: "Could not reach the server"))
        }
    } catch(e:kotlinx.coroutines.CancellationException){throw e}
    catch(_:Exception){session.invalidateLicences(token);GateState.Blocked(tr("Connect to the internet to verify your licence."))}
}

private fun offline(session: Session): GateState {
    val message = GateState.Blocked(tr("Connect to the internet to verify your licence."))
    val cached = session.licenceTokens ?: return message
    val pem = session.publicKeyPem ?: return message
    return try { grant(JSONArray(cached), pem,session.accountId) } catch (_: Exception) { message }
}

private fun grant(list: JSONArray, pem: String,accountId:Long): GateState {
    val now=System.currentTimeMillis()
    val rows=LicenceCheck.windows(list,pem,accountId)
    return when {
        rows.any { now<it.end && now<it.offline } -> GateState.Granted
        rows.isNotEmpty() && rows.all{ now>=it.end } -> GateState.Expired
        else -> GateState.Blocked(tr("No active licence on your account. Contact the owner to activate or renew it."))
    }
}

private fun activationText(email: String, fullName: String = "", networkName: String = "", phone: String = ""): String =
    buildString {
        append("طلب تفعيل حساب ARAM-TEK\n")
        if (fullName.isNotBlank()) append("الاسم: $fullName\n")
        if (networkName.isNotBlank()) append("اسم الشبكة: $networkName\n")
        append("البريد: $email\n")
        if (phone.isNotBlank()) append("الهاتف: $phone")
    }.trimEnd()

private fun openWhatsApp(context: android.content.Context, text: String) {
    val url = "https://wa.me/${BuildConfig.OWNER_WHATSAPP}?text=" +
        URLEncoder.encode(text, "UTF-8").replace("+", "%20")
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
}

@Composable
private fun AuthScreen(session: Session, onSignedIn: () -> Unit, onPending: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var signup by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var fullName by remember { mutableStateOf("") }
    var networkName by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }

    var lockedAddress by remember { mutableStateOf("") }
    var deadline by remember { mutableStateOf(0L) }
    var remaining by remember { mutableStateOf(0) }
    LaunchedEffect(deadline) {
        while (true) {
            remaining=((deadline-android.os.SystemClock.elapsedRealtime()+999)/1000).coerceAtLeast(0L).toInt()
            if(remaining==0)break
            delay(500)
        }
    }
    val locked=!signup && remaining>0 && email.trim().equals(lockedAddress,true)
    fun submit() {
        if(locked)return
        error = null
        if (email.isBlank() || password.isBlank() || (signup && (fullName.isBlank() || networkName.isBlank() || phone.isBlank()))) {
            error = tr("Fill in all fields")
            return
        }
        val address=email.trim()
        val secret=password
        val name=fullName.trim()
        val network=networkName.trim()
        val number=phone.trim()
        val creating=signup
        busy = true
        scope.launch {
            try {
                val message=if(creating) activationText(address,name,network,number) else activationText(address)
                val pending=withContext(Dispatchers.IO) {
                    val data=if(creating) ServerApi.signup(address,number,name,network,secret,session.clientId)
                        else ServerApi.login(address,secret,session.clientId,Build.MODEL ?: "phone")
                    val wait=creating || data.optBoolean("pending")
                    val ticket=data.optString("activation_ticket")
                    if(!wait || ticket.isNotBlank()) {
                        val key=runCatching { com.ispmanager.app.data.RouterVault.derive(address,secret) }.getOrNull()
                        if(wait) session.waitForApproval(ticket,message,key)
                        else session.completeLogin(data.getString("token"),key)
                    }
                    wait
                }
                password=""
                if(pending) onPending(message) else onSignedIn()
            } catch (e: ServerException) {
                if (!creating && e.code==429 && e.retrySeconds>0) {
                    lockedAddress=address
                    remaining=e.retrySeconds
                    deadline=android.os.SystemClock.elapsedRealtime()+remaining*1000L
                } else if (!creating && e.code == 403 && e.message?.contains("pending", ignoreCase = true) == true) {
                    onPending(activationText(address))
                } else if(e.code==403 && e.message?.startsWith("device limit reached")==true) {
                    error=tr("Device limit reached. Sign out on another phone or contact support.")
                } else {
                    error = tr(e.message ?: "Could not reach the server")
                }
            } finally {
                busy = false
            }
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("aram-tek", style = MaterialTheme.typography.headlineMedium)
        Text(if (signup) tr("Create account") else tr("Sign in"), style = MaterialTheme.typography.titleMedium)
        if (signup) {
            OutlinedTextField(fullName, { fullName = it }, label = { Text(tr("Full name")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(networkName, { networkName = it }, label = { Text(tr("Network name")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(phone, { phone = it }, label = { Text(tr("Phone (with country code)")) }, singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Phone), modifier = Modifier.fillMaxWidth())
        }
        OutlinedTextField(email, { email = it }, label = { Text(tr("Email")) }, singleLine = true,
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(password, { password = it }, label = { Text(tr("Password")) }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if(locked) Text("توقف تسجيل الدخول بعد خمس محاولات فاشلة. حاول مجدداً بعد "+String.format(java.util.Locale.US,"%02d:%02d",remaining/60,remaining%60),color=MaterialTheme.colorScheme.error)
        Button(onClick = { submit() }, enabled = !busy && !locked, modifier = Modifier.fillMaxWidth()) {
            Text(if (signup) tr("Create account") else tr("Sign in"))
        }
        TextButton(enabled = !busy, onClick = { signup = !signup; error = null }) {
            Text(if (signup) tr("Already have an account? Sign in") else tr("No account? Create one"))
        }
        TextButton(onClick={runCatching { context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://wa.me/"+BuildConfig.OWNER_WHATSAPP))) }}){Text("WhatsApp +963937017967")}
        Text("Powered by ARAM tek team",style=MaterialTheme.typography.bodySmall)
        if (busy) CircularProgressIndicator()
    }
}

private val approvalExchange=kotlinx.coroutines.sync.Mutex()

@Composable
private fun PendingScreen(waText:String, session:Session, onApproved:()->Unit, onBack:()->Unit) {
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val ticket=remember { session.waitingTicket }
    val signals=remember { kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED) }
    var busy by remember { mutableStateOf(false) }
    var expired by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val automatic=ticket!=null
    LaunchedEffect(lifecycle,ticket) {
        if(ticket==null)return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while(isActive && !expired) {
                busy=true
                try {
                    // Persist a one-use response even if rotation or WhatsApp pauses the UI.
                    val approved=withContext(Dispatchers.IO) {
                        approvalExchange.withLock {
                            val current=Session(context.applicationContext)
                            if(current.waitingTicket==ticket) {
                                val reply=ServerApi.activation(ticket,current.clientId,retryId=current.activationRetryId())
                                if(!reply.optBoolean("pending") && current.waitingTicket==ticket)
                                    current.completeLogin(reply.getString("token"))
                            }
                            current.token!=null
                        }
                    }
                    if(approved) {
                        ActivationNotice.stop(context)
                        onApproved()
                        break
                    }
                    status=phrase("لم تصل الموافقة بعد","Still waiting for approval")
                } catch(e:ServerException) {
                    status=when(e.code) {
                        401 -> {
                            expired=true
                            session.forgetWait()
                            ActivationNotice.stop(context)
                            phrase("انتهت صلاحية الطلب. سجّل الدخول للمتابعة.","Request expired. Sign in to continue.")
                        }
                        403 -> tr(e.message ?: "Access denied")
                        else -> phrase("تعذّر الاتصال. سنحاول مجدداً.","Connection failed. Retrying.")
                    }
                } catch(e:kotlinx.coroutines.CancellationException) {
                    throw e
                } catch(_:Exception) {
                    status=phrase("تعذّر التحقق. سنحاول مجدداً.","Unable to check. Retrying.")
                } finally { busy=false }
                if(!expired) kotlinx.coroutines.withTimeoutOrNull(15000L) { signals.receive() }
            }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text(tr("Your account is waiting for activation"),style=MaterialTheme.typography.titleMedium)
        if(automatic && !expired) {
            Text(phrase("أرسل طلب التفعيل عبر واتساب. بعد الموافقة سندخلك تلقائياً على هذا الهاتف عند فتح التطبيق خلال 72 ساعة من الطلب.",
                "Send the request on WhatsApp. After approval, open the app on this phone within 72 hours of requesting to sign in automatically."))
        } else if(!automatic) Text(tr("Send the activation request to the owner on WhatsApp. The account is activated after the owner confirms it, then sign in again."))
        if(!expired) Button(onClick={openWhatsApp(context,waText)},modifier=Modifier.fillMaxWidth()) {
            Text(tr("Send activation request on WhatsApp"))
        }
        if(automatic && !expired) {
            OutlinedButton(onClick={signals.trySend(Unit)},enabled=!busy,modifier=Modifier.fillMaxWidth()) {
                Text(if(busy) phrase("جارٍ التحقق…","Checking…") else phrase("التحقق الآن","Check now"))
            }
            ActivationNotice.Offer()
        }
        if(status.isNotBlank()) Text(status)
        OutlinedButton(enabled=!busy,onClick={
            session.forgetWait()
            ActivationNotice.stop(context)
            if(ticket!=null && !expired) ActivationNotice.cancelRequest(ticket,session.clientId)
            onBack()
        },modifier=Modifier.fillMaxWidth()) {
            Text(if(automatic && !expired) phrase("تغيير الحساب","Change account") else tr("Back to sign in"))
        }
    }
}

@Composable
private fun BlockedScreen(message: String, onRetry: () -> Unit, onSignOut: () -> Unit,
    title: String = tr("Your licence is not active")) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(message)
        Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text(tr("Check again")) }
        OutlinedButton(onClick = onSignOut, modifier = Modifier.fillMaxWidth()) { Text(tr("Sign out")) }
    }
}
