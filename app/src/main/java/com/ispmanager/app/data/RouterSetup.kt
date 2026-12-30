package com.ispmanager.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.SecureRandom
import java.time.Instant
import java.util.Locale
import java.util.UUID

/** The steps of the router setup, in the order they run. */
enum class SetupStep(val title: String) {
    Connect("Connect to the router"),
    User("Create the app's limited user"),
    Link("Link the router to your account"),
    Access("Turn on the secure access"),
    Check("Check that the app can connect"),
}

enum class StepState { Waiting, Running, Done, Warning, Failed }

/** The setup stopped because it needs one more thing from the person. */
class SetupNeeds(val kind: Kind, message: String) : Exception(message) {
    enum class Kind { PlainHttp, Serial }
}

/** The setup stopped for a reason the person has to fix on the router or at the owner. */
class SetupFailure(message: String) : Exception(message)

/** What the person typed. [adminPassword] is used during the setup only: it is never stored or logged. */
class SetupInput(
    val host: String,
    val adminUser: String,
    val adminPassword: String,
    val routerName: String,
    /** Used only when the router has no serial number of its own. */
    val serial: String,
    /** One-time consent for HTTP and API. The person has agreed to use it once. */
    val allowPlainHttp: Boolean,
    val policy: SetupPolicy = SetupPolicy(),
    val httpsPort:Int?=null,
    val savedPin:String?=null,
    val savedPort:Int?=null,
    val method:SetupMethod=SetupMethod.Auto,
    val sshFingerprint:String?=null,
) {
    internal fun withDefaultPort()=SetupInput(host,adminUser,adminPassword,routerName,serial,allowPlainHttp,policy,
        null,savedPin,savedPort,method,sshFingerprint)
}

/**
 * First-time setup of a router, done by the app itself over the router's REST API with the admin login the
 * person types once. It creates a limited user for the app, links the router to the account on the server, and
 * turns on the secure web service so the app (inside the network, and through the tunnel from outside) can use it.
 *
 * Every step can be repeated: it finds what is already there and updates it. The admin password never leaves
 * this object: the connection that is returned and saved holds only the limited user's login.
 */
object RouterSetup {
    const val APP_USER = "ispapp"
    const val GROUP = "isp-app"
    const val CERT = "aramtek-rest"
    /** Fallback for routers without an active secure service. */
    const val REST_PORT = 8443
    /** Must match the hub's WireGuard network (the same value the enrollment script uses). */
    const val TUNNEL_NET = "10.99.0.0/16"
    const val TUNNEL_IF = "wg-isp"

    /** The temporary opening and cleanup scripts both require policy. */
    val BASE_POLICIES = setOf("read", "write", "test", "api", "rest-api", "sensitive", "ftp", "policy")

    /** A random password for the limited user: 24 letters and digits. It is never shown. */
    fun randomPassword(): String {
        val chars = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = SecureRandom()
        return buildString { repeat(24) { append(chars[rnd.nextInt(chars.length)]) } }
    }

    /** "7.15.3 (stable)" is at least 7.13: true. Unknown text: false. */
    fun versionAtLeast(version: String, major: Int, minor: Int): Boolean {
        val m = Regex("""^\s*(\d+)\.(\d+)""").find(version) ?: return false
        val a = m.groupValues[1].toInt()
        val b = m.groupValues[2].toInt()
        return a > major || (a == major && b >= minor)
    }

    private fun text(o: JSONObject, key: String): String = if (o.isNull(key)) "" else o.optString(key)

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    /** Runs one router step. An answer with an error is reported with [what] in front; a router that vanished is passed on as it is. */
    private suspend fun <T> within(what: String, block: suspend () -> T): T =
        try {
            block()
        } catch (e: RouterUnreachable) {
            throw e
        } catch (e: RouterException) {
            throw SetupFailure(what + ": " + (e.message ?: ""))
        }

    /** Finds a way in with the admin login: the secure service first, an unencrypted one only if the person agreed. */
    internal suspend fun connect(input:SetupInput, register:((SetupBridge)->Unit)?=null):RouterApi {
        val attempts=mutableListOf<String>()
        suspend fun attempt(https:Boolean,port:Int):RouterApi? {
            val known=if(https && port==input.savedPort) input.savedPin else null
            val conn=RouterConn(id="setup",name="",host=input.host.trim(),port=port,
                username=input.adminUser.trim(),password=input.adminPassword,useHttps=https,certFingerprint=known)
            val api=RouterApi(conn,readSeconds=120,connectSeconds=input.policy.timeout.toLong(),allowPlainHttp=input.allowPlainHttp)
            attempts.add((if(https)"HTTPS" else "HTTP")+":$port")
            try {
                api.verifySetupResource()
                return api
            } catch(e:VerifyHttps){throw e}
            catch(e:RouterTlsFailure){throw e}
            catch(e:RouterException) {
                if(known!=null && api.seenFingerprint?.equals(known,ignoreCase=true)==false)
                    throw SetupFailure(tr("Router certificate mismatch."))
                when(e.code) {
                    500 -> throw SetupFailure("REST /system/resource [500] · "+tr("Request failed"))
                    401 -> throw SetupFailure(tr("Wrong username or password (401)."))
                    403 -> if(https && input.method==SetupMethod.Auto && register!=null && input.allowPlainHttp) return null else throw SetupFailure(tr("This login has no permission for the setup. Use the admin login of the router."))
                }
                return null
            } catch(e:org.json.JSONException) { return null }
        }
        val method=input.method
        if(method==SetupMethod.Auto || method==SetupMethod.HTTPS) {
            for(p in setupHttpsPorts(input.httpsPort)) attempt(true,p)?.let { return it }
        }
        if(method!=SetupMethod.HTTPS) {
            if(!privateSetupHost(input.host)) throw SetupFailure(tr("HTTPS unavailable. Connect to the private LAN and check www-ssl in WinBox."))
            if(!input.allowPlainHttp) throw SetupNeeds(SetupNeeds.Kind.PlainHttp,tr("Allow unencrypted setup only on a trusted network or VPN."))
            if(method==SetupMethod.Auto || method==SetupMethod.HTTP)
                attempt(false,if(method==SetupMethod.HTTP)input.httpsPort?:80 else 80)?.let { return it }
            if(register!=null) for(protocol in listOf(SetupMethod.API,SetupMethod.SSH)) {
                if(method!=SetupMethod.Auto && method!=protocol)continue
                val options=if(method==SetupMethod.Auto)input.withDefaultPort() else input
                attempts.add("$protocol:"+(options.httpsPort?:if(protocol==SetupMethod.API)8728 else 22))
                val control=try {
                    withContext(kotlinx.coroutines.NonCancellable+Dispatchers.IO) {
                        SetupBridge(if(protocol==SetupMethod.API)apiService(options) else sshService(options)).also(register)
                    }
                } catch(e:java.net.ConnectException) { continue }
                  catch(e:java.net.SocketTimeoutException) { continue }
                  catch(e:VerifySsh) { throw e }
                  catch(e:SetupFailure) { throw e }
                  catch(e:Exception) { throw SetupFailure("$protocol · "+tr("Check the port, login and service permissions.")) }
                val bridge=control
                val port=try { io { bridge.start(setupSource(input.host)) } }
                    catch(e:SetupFailure) { throw e }
                    catch(e:Exception) { throw SetupFailure("$protocol · "+tr("Cannot prepare www. Check service permissions.")) }
                attempt(false,port)?.let { return it }
                break
            }
        }
        throw SetupFailure(tr("Could not reach the router.")+" "+attempts.joinToString(" · "))
    }

    private suspend fun limitedProblem(conn: RouterConn,allowPlainHttp:Boolean): String? =
        try {
            val api = RouterApi(conn, readSeconds = 60, connectSeconds = 6,allowPlainHttp=allowPlainHttp)
            api.systemSummary()
            if (api.runSelfTest().isEmpty()) tr("The router did not confirm the app's test script.") else null
        } catch (e: RouterException) {
            e.message ?: tr("Request failed")
        }

    /**
     * Runs the whole setup. [report] is told about each step as it starts and ends.
     * Returns the connection to save: the limited user, the secure port, the pinned certificate and the tunnel address.
     */
    suspend fun run(input: SetupInput, session: Session, repair:Boolean=true, approveRest:suspend ()->Boolean={false}, approveRoot:suspend ()->Boolean={false}, retryTrust:suspend ()->Boolean={false}, report: (SetupStep, StepState, String) -> Unit): RouterConn {
        val token = session.token ?: throw SetupFailure(tr("Sign in again"))
        var step = SetupStep.Connect
        var temporary:SetupBridge?=null
        try {
            // 1. Connect with the admin login and read what the router is.
            report(step, StepState.Running, "")
            val adminApi = connect(input) { temporary=it }
            val ident = adminApi.identity()
            if (!versionAtLeast(ident.version,7,13))
                throw SetupFailure(tr("Linking needs RouterOS 7.13 or newer. This router has %s. Update it first.",ident.version))
            adminApi.checkSetupAccount(I18n.current==Lang.AR)
            if(!adminApi.connection().useHttps){
                val path="/ip/service/webserver"
                suspend fun secure():String {
                    return adminApi.setupRead(path).optString("rest-secure")
                }
                val value=try { secure() } catch(e:RouterException){
                    if(e.code==404 || (e.code==400 && e.message.orEmpty().contains("no such command",true))) "" else throw e
                }
                if(value in listOf("false","no","0")){
                    if(!approveRest())throw SetupFailure("rest-secure disabled")
                    try {
                        adminApi.call("POST","$path/set",JSONObject().put("rest-secure","yes"))
                        if(secure() !in listOf("true","yes","1"))throw SetupFailure("rest-secure disabled")
                    } catch(e:RouterException){throw SetupFailure("rest-secure: "+e.code)}
                }
            }
            try {
                RootTrust.check(adminApi,ident.version,retryTrust,approveRoot)
            } catch(e:RouterException) {
                val ar=I18n.current==Lang.AR
                if(e is RouterUnreachable)throw SetupFailure(fetchMessage(FetchIssue.LINK,0,ar))
                val reason=when {
                    e.code==401 -> tr("Wrong username or password (401).")
                    e.code==403 -> if(ar)"لا يملك حساب الإعداد صلاحية فحص الساعة أو الشهادات." else "Setup account denied access to clock or certificate operations."
                    RootTrust.missing(e.message.orEmpty()) -> fetchMessage(FetchIssue.TLS,e.code,ar)
                    else -> if(ar)"تعذّر إكمال فحص الساعة والشهادات." else "Clock and certificate checks could not complete."
                }
                throw SetupFailure(e.endpoint+" ["+e.code+"] · "+reason)
            }
            report(step, StepState.Done, "${ident.model} · v${ident.version} · REST ${adminApi.connection().port}")

            val serial = (ident.serial ?: input.serial.trim()).uppercase(Locale.ROOT)
            if (serial.isBlank()) {
                throw SetupNeeds(SetupNeeds.Kind.Serial, tr("This router has no serial number of its own. Type its serial (or any name you use for it)."))
            }
            val name = input.routerName.trim().ifBlank { ident.model }
            val before = io { ServerApi.routers(token) }
            var row: JSONObject? = (0 until before.length()).map { before.getJSONObject(it) }
                .singleOrNull { text(it,"serial").equals(serial,true) }
            if(row?.optString("licence_state") in listOf("expired","disabled"))
                throw SetupFailure(tr("Renew the licence for this router"))
            io { ServerApi.requireSignedEnrollment(token,session.publicKeyPem) }
            val restPort=RouterLifecycle.checkNetwork(adminApi,row?.let { text(it,"public_key") }.orEmpty(),
                row?.let { text(it,"tunnel_ip") }.orEmpty())
            val repairing=RouterLifecycle.prepare(adminApi,session,serial,registered=row!=null,allowRepair=repair)
            val routerId = row?.optInt("id") ?: io { ServerApi.addRouter(token, serial, name) }
            val routerFingerprint = within(tr("Could not make the router's certificate")) { adminApi.ensureCertificate(CERT) }
            val pin=routerFingerprint?.takeIf { it.matches(Regex("[a-fA-F0-9]{64}")) }
                ?.chunked(2)?.joinToString(":")?.uppercase(Locale.US)
                ?: throw SetupFailure(tr("Missing SHA-256 certificate fingerprint."))
            if (!ident.serial.isNullOrBlank() && session.knownBoard(pin)?.let { it!=serial }==true)
                throw SetupFailure(tr("Certificate already known for another router on this phone."))
            val oldKey=row?.let { text(it,"public_key") }.orEmpty()
            io { ServerApi.checkCertificate(token,routerId,oldKey,pin,true) }
            // 2. A limited user for the app. Its password is random and never uploaded in plaintext.
            step = SetupStep.User
            report(step, StepState.Running, "")
            val appPassword = randomPassword()
            within(tr("Could not create the app's user")) {
                adminApi.ensureGroup(GROUP, BASE_POLICIES)
                adminApi.ensureUser(APP_USER, GROUP, appPassword)
            }
            val adminConn = adminApi.connection()
            val limited = adminConn.copy(username = APP_USER, password = appPassword)
            val problem = limitedProblem(limited,input.allowPlainHttp)
            if (problem != null) throw SetupFailure(tr("The app user cannot run scripts: %s", problem))
            within(tr("Cannot prepare temporary VPN access")) {
                RouterApi(limited, 30, 6,allowPlainHttp=input.allowPlainHttp).ensureTempSweeper()
            }
            report(step, StepState.Done, APP_USER)


            // 3. Link the router to the account on the server and enrol it (this creates the tunnel interface).
            step = SetupStep.Link
            report(step, StepState.Running, "")

            val seenAt = row?.let { text(it, "last_seen") }.orEmpty()
            val keyBefore = row?.let { text(it, "public_key") }.orEmpty()
            val online = seenAt.isNotBlank() && try {
                Instant.now().epochSecond - Instant.parse(seenAt).epochSecond < 300
            } catch (e: Exception) { false }
            // The router reports to the server over the internet, so it can be online without its tunnel interface.
            val tunnelThere = online && within(tr("Could not read the router's interfaces")) { adminApi.matchesHubIdentity(keyBefore) }
            // The heartbeat can run while the backup schedulers are missing (a router set up by an older script) or hold
            // code the router refuses. The server says what they should be. An old server that does not say: skip this check.
            var schedulerProblems = emptyList<SchedulerProblem>()
            var corrected: String? = null
            if (online && tunnelThere) {
                val specs = try { io { ServerApi.schedulerSpecs(token, routerId) } } catch (e: ServerException) { null }
                if (specs != null) {
                    val found = within(tr("Could not read the router's schedulers")) { adminApi.inspectSetup(specs) }
                    schedulerProblems = found.problems
                    if (schedulerProblems.isNotEmpty() && found.token != null) {
                        // The router's own token is in the heartbeat: put the schedulers right with it. No new tunnel key.
                        val fixed = within(tr("Could not correct the router's schedulers")) { adminApi.repairSchedulers(schedulerProblems, found.token) }
                        corrected = fixed.joinToString(" · ") { SetupHealth.label(it) }
                        schedulerProblems = emptyList()
                    }
                }
            }
            if (online && tunnelThere && schedulerProblems.isEmpty()) {
                report(step, StepState.Done, if (corrected == null) tr("Already linked and online") else tr("Already linked and online. Corrected: %s", corrected))
            } else {
                if (online && tunnelThere) report(step, StepState.Running, tr("The router has no usable backup schedules. Linking again."))
                else if (online) report(step, StepState.Running, tr("The tunnel interface is missing. Linking again."))
                if (!versionAtLeast(ident.version, 7, 13)) {
                    throw SetupFailure(tr("Linking needs RouterOS 7.13 or newer. This router has %s. Update it first.", ident.version))
                }
                val script = io { ServerApi.routerScript(token, routerId, session.publicKeyPem) }
                adminApi.runTemporaryScript("aramtek-enroll-"+UUID.randomUUID().toString().take(12),script,enrollment=true)
                var linked = false
                var round = 0
                while (!linked && round < 30) {
                    val list = io { ServerApi.routers(token) }
                    for (i in 0 until list.length()) {
                        val r = list.getJSONObject(i)
                        if (r.optInt("id") != routerId) continue
                        row = r
                        if (text(r, "public_key").isNotBlank() &&
                            (text(r, "public_key") != keyBefore || text(r, "last_seen") != seenAt)
                        ) linked = true
                    }
                    if (!linked) { round++; delay(2000) }
                }
                if (!linked) {
                    throw SetupFailure(tr("The router did not report to the server. Check that it has internet and the right date and time, then try again."))
                }
                // The new schedulers must be what the server wants. If not, the server is older than this app.
                val after = try { io { ServerApi.schedulerSpecs(token, routerId) } } catch (e: ServerException) { null }
                val left = if (after == null) emptyList<SchedulerProblem>() else within(tr("Could not read the router's schedulers")) { adminApi.inspectSetup(after).problems }
                if (left.isEmpty()) {
                    report(step, StepState.Done, tr("Linked to your account"))
                } else {
                    report(
                        step, StepState.Warning,
                        tr("Linked, but these are not as the server wants them: %s. Ask the owner to update the server, then run the setup again.", left.joinToString(" · ") { SetupHealth.label(it.spec.name) })
                    )
                }
            }
            val tunnelIp = row?.let { text(it, "tunnel_ip") }.orEmpty().ifBlank { null }

            if (!adminApi.matchesHubIdentity(row?.let { text(it,"public_key") }.orEmpty()))
                throw SetupFailure(tr("WireGuard public key mismatch"))
            within(tr("Cannot verify the WireGuard return route")) {
                adminApi.ensureHubRoute(tunnelIp ?: throw SetupFailure(tr("Missing tunnel address")))
            }
            adminApi.ensureTempSweeper()
            // 4. The secure web service with its own certificate, and a rule that lets the tunnel reach it.
            step = SetupStep.Access
            report(step, StepState.Running, "")
            if(!repairing) session.baseline(serial)?.let {
                session.saveBaseline(serial,JSONObject(it).put("port",restPort.toString()).toString())
            }
            within(tr("Could not add the firewall rule for the tunnel")) { adminApi.ensureTunnelRule(restPort, TUNNEL_NET, TUNNEL_IF) }
            try {
                within(tr("Could not turn on the secure web service")) { adminApi.enableRestOverTls(CERT, restPort) }
            } catch (e: RouterUnreachable) {
                // When this connection was the secure service itself, it restarts under us. The next step shows whether it worked.
                if (!adminConn.useHttps) throw e
            }
            report(step, StepState.Done, tr("Port %s, own certificate", restPort))

            // 5. Log in as the app's user on the secure port, exactly as the app will from now on.
            step = SetupStep.Check
            report(step, StepState.Running, "")
            val finalConn = RouterConn(
                id = UUID.randomUUID().toString(), name = name, host = input.host.trim(), port = restPort,
                username = APP_USER, password = appPassword, useHttps = true, certFingerprint = pin, tunnelHost = tunnelIp
            )
            var seen: String? = null
            var lastError = ""
            var tries = 0
            while (seen == null && tries < input.policy.retries) {
                tries++
                val api = RouterApi(finalConn, readSeconds = 30, connectSeconds = 6)
                try {
                    api.systemSummary()
                    seen = api.seenFingerprint
                } catch (e: RouterException) {
                    lastError = e.message.orEmpty()
                    delay(1500)
                }
            }
            if (seen == null) throw SetupFailure(tr("The app's user could not connect on port %s: %s", restPort, lastError))
            if (!pin.equals(seen,ignoreCase=true)) throw SetupFailure(tr("Router certificate mismatch."))
            val finalKey=row?.let { text(it,"public_key") }.orEmpty()
            io { ServerApi.checkCertificate(token,routerId,finalKey,pin,false) }
            report(step, StepState.Done, tr("Connected, certificate verified"))
            if(!ident.serial.isNullOrBlank()) session.rememberBoard(seen,serial)
            return finalConn.copy(certFingerprint = seen)
        } catch(e:VerifyHttps) {
            if(step!=SetupStep.Connect)throw SetupFailure(tr("Router certificate mismatch."))
            report(step,StepState.Warning,"HTTPS")
            throw e
        } catch(e:VerifySsh) {
            report(step,StepState.Warning,"SSH")
            throw e
        } catch (e: SetupNeeds) {
            report(step, StepState.Failed, e.message.orEmpty())
            throw e
        } catch (e: SetupFailure) {
            report(step, StepState.Failed, e.message.orEmpty())
            throw e
        } catch (e: ServerException) {
            val msg = tr(e.message ?: "Could not reach the server")
            report(step, StepState.Failed, msg)
            throw SetupFailure(msg)
        } catch (e: RouterException) {
            val msg = if(step==SetupStep.Connect && e.code>0) e.endpoint+" ["+e.code+"] · "+tr("Request failed") else e.message ?: tr("Request failed")
            report(step, StepState.Failed, msg)
            throw SetupFailure(msg)
        } finally {
            temporary?.let { bridge ->
                withContext(kotlinx.coroutines.NonCancellable+Dispatchers.IO) { bridge.close() }
            }
        }
    }
}
