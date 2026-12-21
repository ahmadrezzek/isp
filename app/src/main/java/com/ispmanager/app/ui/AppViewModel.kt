Warning: truncated output (original token count: 22121)
Total output lines: 1872

package com.ispmanager.app.ui

import com.ispmanager.app.data.TrafficText

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import com.ispmanager.app.data.AddonSnapshot
import com.ispmanager.app.data.AddonState
import com.ispmanager.app.data.Addons
import com.ispmanager.app.data.AlertEvent
import com.ispmanager.app.data.AppPrefs
import com.ispmanager.app.data.CommentCodec
import com.ispmanager.app.data.ConnectionStore
import com.ispmanager.app.data.accountFile
import com.ispmanager.app.data.Csv
import com.ispmanager.app.data.DishWatch
import com.ispmanager.app.data.EventLog
import com.ispmanager.app.data.I18n
import com.ispmanager.app.data.ImportRow
import com.ispmanager.app.data.Lang
import com.ispmanager.app.data.PayInfo
import com.ispmanager.app.data.PingResult
import com.ispmanager.app.data.Port
import com.ispmanager.app.data.Profile
import com.ispmanager.app.data.ResourceInfo
import com.ispmanager.app.data.RouterApi
import com.ispmanager.app.data.RouterConn
import com.ispmanager.app.data.RouterFile
import com.ispmanager.app.data.Sector
import com.ispmanager.app.data.SectorCodec
import com.ispmanager.app.data.Subscriber
import com.ispmanager.app.data.tr
import com.ispmanager.app.data.ActivityEntry
import com.ispmanager.app.data.ActivityLog
import com.ispmanager.app.data.QualitySample
import com.ispmanager.app.data.QualityStore
import com.ispmanager.app.data.SecurityInfo
import com.ispmanager.app.data.WidgetState
import com.ispmanager.app.data.PayKind
import com.ispmanager.app.data.rosSeconds
import com.ispmanager.app.data.durationAr
import com.ispmanager.app.data.secondsSince
import com.ispmanager.app.data.disconnectHint
import com.ispmanager.app.data.mbps
import com.ispmanager.app.data.payStatus
import com.ispmanager.app.service.StatusWidget
import com.ispmanager.app.data.ServerApi
import com.ispmanager.app.data.SetupHealth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Values typed in the add / edit subscriber form. */
data class SubForm(
    val name: String,
    val phone: String,
    val username: String,
    val password: String,
    val profile: String,
    val sector: String,
    val dishIp: String,
    val day: String,
    val fee: String,
    val paid: Boolean,
    val enabled: Boolean,
    val dishMac: String = "",
    val discount: String = ""
) {
    fun toInfo(existing: PayInfo?): PayInfo {
        val today = LocalDate.now()
        var info = PayInfo(
            name = name.trim(),
            phone = phone.trim(),
            day = day.trim().toIntOrNull()?.coerceIn(1, 28),
            fee = fee.trim().toDoubleOrNull(),
            sector = sector.trim().toIntOrNull(),
            dishIp = dishIp.trim(),
            months = existing?.months ?: emptyMap(),
            until = existing?.until,
            dishMac = CommentCodec.normalizeMac(dishMac),
            discount = discount.trim().toDoubleOrNull()?.takeIf { it > 0 }
        )
        if (existing == null) info = info.withMonth(today.year, today.monthValue, paid)
        return info
    }
}

/** What a subscriber looked like before an action, so the action can be undone. */
data class SubSnap(val id: String, val username: String, val disabled: Boolean, val profile: String, val comment: String, val online: Boolean)

data class UndoAction(val label: String, val snaps: List<SubSnap>)

/** One subscriber in the "top users right now" card. Speeds are bits per second. */
data class TopUser(val id: String, val label: String, val down: Long, val up: Long)

/** What the person chose in the card form. */
data class CardSpec(
    val profile: String,
    val count: Int,
    val prefix: String,
    /** Price in USD as text, empty when none. */
    val price: String = "",
    val nameLen: Int,
    /** 0 = digits, 1 = letters, 2 = letters and digits. */
    val nameMode: Int,
    /** 0 = same as the code, 1 = a separate password, 2 = none. */
    val passMode: Int,
    val passLen: Int,
    val passMode2: Int,
    val validityValue: Int,
    /** "h" or "d". */
    val validityUnit: String,
    val limitHours: Int?,
    val limitMb: Int?
) {
    private fun chars(mode: Int) = when (mode) { 0 -> "0123456789"; 1 -> "abcdefghjkmnpqrstuvwxyz"; else -> "23456789abcdefghjkmnpqrstuvwxyz" }
    fun nameChars() = chars(nameMode)
    fun passChars() = chars(passMode2)
    fun validity() = "$validityValue$validityUnit"
    fun limitUptime() = limitHours?.let { "${it}h" }.orEmpty()
    fun limitBytes() = limitMb?.let { (it.toLong() * 1048576L).toString() }.orEmpty()
}

/** The cards of one batch before they exist on the router: the chosen settings, the batch label and (name, password) pairs. */
data class CardDraft(val spec: CardSpec, val batch: String, val codes: List<Pair<String, String>>)

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val store = ConnectionStore(app)
    private val appPrefs = AppPrefs(app)
    private val eventLog = EventLog(app)

    private val activityLog = ActivityLog(app)
    private val qualityStore = QualityStore(app)
    private val sectorSecrets = com.ispmanager.app.data.SectorSecrets(app)
    private val sectorStore = com.ispmanager.app.data.SectorReportStore(app)
    val sectorReports = MutableStateFlow(sectorStore.all())
    /** Host of the sector being read over SSH, or null. */
    val sectorBusy = MutableStateFlow<String?>(null)
    private val widget = WidgetState(app)
    private val application = app

    val language = MutableStateFlow(appPrefs.language)
    val languageOverride = MutableStateFlow(appPrefs.languageOverride)
    val theme = MutableStateFlow(appPrefs.theme)
    val fontSize = MutableStateFlow(appPrefs.fontSize)
    val lockEnabled = MutableStateFlow(appPrefs.lockEnabled)
    val autoBackup = MutableStateFlow(appPrefs.autoBackup)
    val cutoffDays = MutableStateFlow(appPrefs.cutoffDays)
    val reminder = MutableStateFlow(appPrefs.reminder)
    val networkName = MutableStateFlow(appPrefs.networkName)
    val networkPhone = MutableStateFlow(appPrefs.networkPhone)
    val countryCode = MutableStateFlow(appPrefs.countryCode.also { Dialing.code = it })
    val undo = MutableStateFlow<UndoAction?>(null)
    val activity = MutableStateFlow<List<ActivityEntry>>(activityLog.all())
    val security = MutableStateFlow<SecurityInfo?>(null)
    val connections = MutableStateFlow(store.loadAll())
    val activeId = MutableStateFlow(store.loadActiveId())
    private fun salesFor(id:String?): com.ispmanager.app.data.SalesStore {
        val prefs=application.getSharedPreferences(application.accountFile("sales_v1"),0)
        if(id!=null && !prefs.contains("originalRouter")) prefs.edit().putString("originalRouter",id).apply()
        val original=prefs.getString("originalRouter",null)
        return com.ispmanager.app.data.SalesStore(application,if(id==original) null else id)
    }
    private var salesStore=salesFor(activeId.value)
    val sales = MutableStateFlow(salesStore.all())
    val subscribers = MutableStateFlow<List<Subscriber>>(emptyList())
    val profiles = MutableStateFlow<List<Profile>>(emptyList())
    val sectors = MutableStateFlow<List<Sector>>(emptyList())
    val dishes = MutableStateFlow<List<DishWatch>>(emptyList())
    val freeQueues = MutableStateFlow<List<com.ispmanager.app.data.FreeQueue>>(emptyList())
    val ports = MutableStateFlow<List<Port>>(emptyList())
    val portHistory = MutableStateFlow<Map<String, List<Pair<Long, Long>>>>(emptyMap())
    val portError = MutableStateFlow<String?>(null)
    val resource = MutableStateFlow<ResourceInfo?>(null)
    val backups = MutableStateFlow<List<RouterFile>>(emptyList())
    val events = MutableStateFlow<List<AlertEvent>>(emptyList())
    val loading = MutableStateFlow(false)
    val message = MutableStateFlow<String?>(null)

    /** WAN interface in use, and its last samples as (download, upload) bits per second. */
    val wanName = MutableStateFlow<String?>(null)
    val wanHistory = MutableStateFlow<List<Pair<Long, Long>>>(emptyList())
    val topUsers = MutableStateFlow<List<TopUser>>(emptyList())
    val dashError = MutableStateFlow<String?>(null)

    /** Live traffic of the subscriber page, as (download, upload) bits per second. */
    val subTraffic = MutableStateFlow<List<Pair<Long, Long>>>(emptyList())

    private var apiCache: Pair<RouterConn, RouterApi>? = null
    private var portTick = 0
    private var dashTick = 0

    /** True while the phone reaches the router through the VPN tunnel. */
    val outside = MutableStateFlow(appPrefs.outsideNetwork)

    init {
        I18n.current = appPrefs.language
        events.value = eventLog.all()
    }

    private val routePrefs=application.getSharedPreferences("connection-mode",0)
    val routeMode=MutableStateFlow(routePrefs.getInt("mode",0))
    val routeState=MutableStateFlow("Connecting…")
    val retryRoute=MutableStateFlow(0)
    fun changeRoute(mode:Int) {
        routePrefs.edit().putInt("mode",mode).apply()
        routeState.value="Connecting…"
        routeMode.value=mode
        retryRoute.value++
    }
    internal fun connectedApi()=api()

    /** Called once the way to reach the router is ready. */
    fun beginSession(outsideNetwork: Boolean) {
        dashError.value = null
        appPrefs.outsideNetwork = outsideNetwork
        outside.value = outsideNetwork
        apiCache = null
        if (activeConn() != null) {
            refresh()
            checkSetup()
        }
    }

    // ---- the router's ARAM-TEK setup, checked every time the app connects ------------------------

    private var setupChecking = false

    /**
     * Looks at what the router should have for ARAM-TEK (the tunnel, the heartbeat, the two backup schedulers) and
     * puts right what the app's user is allowed to. Only ARAM-TEK's own schedulers are touched, never the customers'
     * data. A router the server does not know, an unreachable server or router: nothing happens, the next connection tries again.
     */
    private fun checkSetup() {
        val a = api() ?: return
        if (setupChecking) return
        setupChecking = true
        viewModelScope.launch {
            try {
                val token = session.token ?: return@launch
                val rows = withContext(Dispatchers.IO) { ServerApi.routers(token) }
                if (rows.length() == 0) return@launch
                val host=activeConn()?.tunnelHost
                val row=(0 until rows.length()).map { rows.getJSONObject(it) }.singleOrNull {
                    if(host.isNullOrBlank()) rows.length()==1 else it.optString("tunnel_ip")==host
                } ?: return@launch
                val routerId = row.optInt("id")
                if (routerId == 0) return@launch
                // The account has one router. If this connection is another one (another serial), leave it alone.
                val serial = a.identity().serial
                val linkedSerial = if (row.isNull("serial")) "" else row.optString("serial")
                if (serial != null && linkedSerial.isNotBlank() && !serial.equals(linkedSerial, ignoreCase = true)) return@launch
                if (!a.matchesHubIdentity(row.optString("public_key"))) return@launch
                val specs = withContext(Dispatchers.IO) { ServerApi.schedulerSpecs(token, routerId) }
                val report = a.inspectSetup(specs)
                if (!report.tunnelThere) {
                    message.value = tr("The router's tunnel is missing, so the app cannot reach it from outside. Run the router setup again.")
                }
                if (!report.tunnelThere || report.problems.isEmpty()) return@launch
                val names = report.problems.joinToString(" · ") { SetupHealth.label(it.spec.name) }
                if (report.token == null) {
                    message.value = tr("The router's backup schedules are missing and cannot be restored from here: %s. Run the router setup again.", names)
                    return@launch
                }
                val fixed = a.repairSchedulers(report.problems, report.token)
                val text = fixed.joinToString(" · ") { SetupHealth.label(it) }
                message.value = tr("The router's setup was corrected: %s", text)
                logAct(tr("Corrected the router's setup: %s", text), "router.setup.repair", true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: com.ispmanager.app.data.RouterUnreachable) {
                // The router is not reachable right now; the next connection checks again.
            } catch (e: com.ispmanager.app.data.ServerException) {
                // The server is not reachable, or does not have this yet; the next connection checks again.
            } catch (e: Exception) {
                message.value = tr("Could not check the router's setup: %s", e.message ?: tr("Request failed"))
            } finally {
                setupChecking = false
            }
        }
    }

    /** Remembers the router's tunnel address without reloading anything. */
    fun setTunnelHost(id: String, ip: String) {
        val list = connections.value.map { if (it.id == id) it.copy(tunnelHost = ip) else it }
        connections.value = list
        store.saveAll(list)
        apiCache = null
    }

    // ---- language ------------------------------------------------------------

    fun setLanguage(l: Lang?) {
        appPrefs.languageOverride = l
        languageOverride.value = l
        refreshLanguage()
    }

    fun refreshLanguage() {
        val selected=appPrefs.language
        I18n.current=selected
        language.value=selected
    }

    fun setTheme(v: Int) { appPrefs.theme = v; theme.value = v }
    fun setFontSize(v: Int) { appPrefs.fontSize = v; fontSize.value = v }
    fun setLock(v: Boolean) { appPrefs.lockEnabled = v; lockEnabled.value = v }
    val salesReports = MutableStateFlow(appPrefs.salesReports)
    fun setSalesReports(v: Boolean) { appPrefs.salesReports = v; salesReports.value = v }
    fun setAutoBackup(v: Boolean) { appPrefs.autoBackup = v; autoBackup.value = v }
    fun setCutoffDays(v: Int) { appPrefs.cutoffDays = v; cutoffDays.value = v }
    fun setReminder(v: String) { appPrefs.reminder = v; reminder.value = v }
    fun setNetwork(name: String, phone: String) {
        appPrefs.networkName = name; networkName.value = name
        appPrefs.networkPhone = phone; networkPhone.value = phone
    }
    /** Calling code added to local numbers that start with 0. Digits only, no + or 00. Empty leaves numbers as typed. */
    fun setCountryCode(v: String) {
        val clean = normalizeDigits(v).filter { it.isDigit() }.take(4)
        appPrefs.countryCode = clean; countryCode.value = clean; Dialing.code = clean
    }
    fun printerAddress(): String = appPrefs.printerAddress
    fun setPrinterAddress(v: String) { appPrefs.printerAddress = v }

    // ---- activity log and undo ------------------------------------------------

    /**
     * Writes what the person did to the local log and sends it to the server in the background.
     * [action] is a short code, [router] says the router configuration changed (cards and broadband subscribers do not count).
     */
    fun logAct(text: String, action: String = "app.change", router: Boolean = false) {
        activityLog.add(text, action, router)
        activity.value = activityLog.all()
        syncActions()
    }

    fun clearActivity() {
        activityLog.clear()
        activity.value = activityLog.all()
    }

    private val session by lazy { com.ispmanager.app.data.Session(application) }
    private var syncing = false
    private var syncAgain = false

    init { syncActions() }

    /** Sends the actions the server does not have and pulls the ones the phone does not have. Failures are retried later. */
    fun syncActions() {
        if (syncing) { syncAgain = true; return }
        val token: String? = try { session.token } catch (e: Exception) { null }
        if (token == null) return
        syncing = true
        viewModelScope.launch {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.ispmanager.app.data.ActionSync.run(activityLog, token)
                }
                activity.value = activityLog.all()
            } catch (e: Exception) {
                // Offline or the server said no: the entries stay unsent and go out with the next action or the next start.
            } finally {
                syncing = false
                if (syncAgain) { syncAgain = false; syncActions() }
            }
        }
    }

    private fun snap(list: List<Subscriber>) =
        list.map { SubSnap(it.id, it.username, it.disabled, it.profile, it.rawComment, it.online) }

    private fun offerUndo(label: String, before: List<Subscriber>) {
        undo.value = UndoAction(label, snap(before))
    }

    fun dismissUndo() { undo.value = null }

    /** Puts the subscribers back as they were before the last action. */
    fun undoLast() {
        val u = undo.value ?: return
        undo.value = null
        exec(tr("Undone")) { a ->
            for (s in u.snaps) {
                try {
                    a.patchSecret(s.id, mapOf("disabled" to s.disabled.toString(), "profile" to s.profile, "comment" to s.comment))
                    if (s.online) a.kick(s.username)
                } catch (e: Exception) { /* skip this one */ }
            }
            logAct(tr("Undone: %s", u.label), "undo")
            load(a)
        }
    }

    // ---- grace period, overdue list --------------------------------------------

    fun extend(s: Subscriber, days: Int?) = exec(
        if (days == null) tr("Extension removed") else tr("Extended by %s days", days)
    ) { a ->
        offerUndo(tr("Extension for %s", s.label), listOf(s))
        val info = s.info.copy(until = days?.let { LocalDate.now().plusDays(it.toLong()) })
        a.patchSecret(s.id, mapOf("comment" to CommentCodec.encode(info)))
        logAct(if (days == null) tr("%s: extension removed", s.label) else tr("%s: extended by %s days", s.label, days), "sub.extend")
        load(a)
    }

    /** Subscribers who are late by more than the chosen days, with how many days late they are. */
    fun cutoffList(): List<Pair<Subscriber, Int>> {
        val today = LocalDate.now()
        val grace = cutoffDays.value
        return subscribers.value.filter { !it.disabled && payStatus(it.info).kind == PayKind.UNPAID }.mapNotNull { s ->
            val late = s.info.day?.let { today.dayOfMonth - it } ?: return@mapNotNull null
            if (late >= grace) s to late else null
        }.sortedByDescending { it.second }
    }

    // ---- usage, quality, security -----------------------------------------------

    fun quality(key: String) = qualityStore.get(key)

    fun runQuality(key: String, address: String, onDone: (String) -> Unit) {
        val a = api() ?: return onDone(tr("No router selected."))
        viewModelScope.launch {
            try {
                val r = a.ping(address, 10)
                qualityStore.add(key, QualitySample(System.currentTimeMillis(), r.avgMs, r.lossPercent))
                onDone("")
            } catch (e: Exception) {
                onDone(e.message ?: tr("Ping failed"))
            }
        }
    }

    // ---- complaint report -----------------------------------------------------------

    /** progress 0..1 while measuring; text is set when the report is ready. */
    data class ReportState(val running: Boolean, val progress: Float, val text: String = "", val error: String = "",val owner:String="")

    val report = MutableStateFlow<ReportState?>(null)
    private var reportJob: kotlinx.coroutines.Job? = null

    fun clearReport() {
        reportJob?.cancel()
        report.value = null
    }

    suspend fun serverTraffic(user:String):org.json.JSONObject? {
        val conn=activeConn() ?: return null
        val token=session.token ?: return null
        val host=conn.tunnelHost
        val serial=if(host.isNullOrBlank()) api()?.identity()?.serial else null
        return withContext(Dispatchers.IO) {
            val rows=ServerApi.routers(token)
            val row=(0 until rows.length()).map { rows.getJSONObject(it) }.singleOrNull { if(host.isNullOrBlank()) !serial.isNullOrBlank() && it.optString("serial").equals(serial,true) else it.optString("tunnel_ip")==host }
            if(row==null) null else ServerApi.traffic(token,row.getInt("id"),user)
        }
    }

    val collectPpp=MutableStateFlow<Boolean?>(null)
    fun readCollector() { collectPpp.value=null; val a=api()?:return
        viewModelScope.launch { collectPpp.value=runCatching { a.trafficEnabled() }.getOrNull() }
    }
    fun setCollector(on:Boolean)=exec(tr("Settings updated")) { a ->
        a.enableTraffic(on)
        collectPpp.value=a.trafficEnabled()
    }
    fun repairNow()=exec(tr("Settings updated")) { a ->
        val token=session.token ?: error(tr("Sign in again"))
        val rows=withContext(Dispatchers.IO){ServerApi.routers(token)}
        val host=activeConn()?.tunnelHost
        val row=(0 until rows.length()).map{rows.getJSONObject(it)}.singleOrNull{ !host.isNullOrBlank() && it.optString("tunnel_ip")==host }
            ?: error("Run the router setup wizard")
        val serial=a.identity().serial
        check(!serial.isNullOrBlank() && row.optString("serial").equals(serial,true)) { "Verify router identity in setup" }
        val specs=withContext(Dispatchers.IO){ServerApi.schedulerSpecs(token,row.getInt("id"))}
        val before=a.inspectSetup(specs)
        check(before.tunnelThere && before.token!=null) { "Run the router setup wizard" }
        check(a.matchesHubIdentity(row.optString("public_key"))) { "Verify WireGuard identity in setup" }
        a.ensureHubRoute(requireNotNull(host))
        a.ensureTunnelRule(if(a.connection().useHttps) a.connection().port else com.ispmanager.app.data.RouterSetup.REST_PORT,com.ispmanager.app.data.RouterSetup.TUNNEL_NET,com.ispmanager.app.data.RouterSetup.TUNNEL_IF)
        a.repairSchedulers(before.problems,before.token)
        a.ensureTempSweeper()
        a.migrateTags()
        collectPpp.value=a.trafficEnabled()
        check(a.inspectSetup(specs).healthy) { "Check router scheduler permissions" }
    }

    fun runReport(s: Subscriber) {
        val a=api() ?: return
        reportJob?.cancel()
        report.value=ReportState(true,0f)
        reportJob=viewModelScope.launch {
            try {
                val sector=sectors.value.firstOrNull { it.num==s.info.sector }
                val traffic=async { kotlinx.coroutines.withTimeoutOrNull(7500L) { runCatching { serverTraffic(s.username) }.getOrNull() } }
                val wan=async { runCatching {
                    val name=appPrefs.wanPort.ifBlank { a.defaultRouteInterface().orEmpty() }
                    if(name.isBlank()) null else a.trafficNow(listOf(name))[name]?.let {
                        val cap=capacity().toDoubleOrNull()?:0.0
                        name+"\n"+TrafficText.rates(it.first,it.second,true)+"\n"+(if(cap>0) (100*it.first/(cap*1e6)).toInt().toString()+"% من سعة التحميل" else "السعة غير محددة")
                    }
                }.getOrNull() }
                val checks=listOf("الإنترنت" to "8.8.8.8","البوابة" to "",
                    "السكتر" to sector?.host.orEmpty(),"الصحن" to s.info.dishIp,
                    "الحساب" to if(s.online) s.address else "").map { (label,ip) ->
                  …10121 tokens truncated….value = lanIdentity.value + (ip to com.ispmanager.app.data.DishSsh.identify(ip, creds))
                    lanErrors.value = lanErrors.value - ip
                    lanCreds = creds
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lanErrors.value = lanErrors.value + (ip to friendly(e))
                }
            }
            lanLoginBusy.value = null
        }
    }

    fun lanLoginSaved(): Pair<String, String>? = lanCreds?.let { it.user to it.password }

    fun clearLanSession() {
        lanCreds = null
        lanIdentity.value = emptyMap()
        lanErrors.value = emptyMap()
    }

    fun reloadSectorReports() { sectorReports.value = sectorStore.all() }

    fun setPaid(s: Subscriber, year: Int, month: Int, paid: Boolean) = exec(tr("Payment updated")) { a ->
        offerUndo(tr("Payment of %s", s.label), listOf(s))
        logAct(if (paid) tr("%s: month %s marked paid", s.label, month) else tr("%s: month %s marked unpaid", s.label, month), "sub.paid")
        a.patchSecret(s.id, mapOf("comment" to CommentCodec.encode(s.info.withMonth(year, month, paid))))
        recordPayment(s, year, month, paid)
        load(a)
    }

    fun setDisabled(s: Subscriber, disabled: Boolean) =
        exec(if (disabled) tr("Subscriber disabled") else tr("Subscriber enabled")) { a ->
            offerUndo(tr("Account of %s", s.label), listOf(s))
            logAct(if (disabled) tr("%s: disabled", s.label) else tr("%s: enabled", s.label), "sub.disable")
            a.patchSecret(s.id, mapOf("disabled" to disabled.toString()))
            if (disabled && s.online) a.kick(s.username)
            load(a)
        }

    fun changeProfile(s: Subscriber, profile: String) = exec(tr("Speed changed to %s", profile)) { a ->
        offerUndo(tr("Speed of %s", s.label), listOf(s))
        logAct(tr("%s: speed %s -> %s", s.label, s.profile, profile), "sub.speed")
        a.patchSecret(s.id, mapOf("profile" to profile))
        if (s.online) a.kick(s.username)
        load(a)
    }

    fun restartConnection(s: Subscriber) = exec(tr("Connection restarted")) { a ->
        a.kick(s.username)
        load(a)
    }

    fun deleteSubscriber(s: Subscriber, onDone: () -> Unit) = exec(tr("Subscriber deleted"), onDone) { a ->
        logAct(tr("%s: deleted", s.label), "sub.delete")
        if (s.online) a.kick(s.username)
        a.deleteSecret(s.id)
        syncDish(a, s.username, s.username, "")
        load(a)
    }

    /** Keeps the Netwatch entry of a subscriber's dish in step with the dish IP in the form. */
    private suspend fun syncDish(a: RouterApi, user: String, oldUser: String?, ip: String) {
        try {
            val existing = dishes.value.firstOrNull { it.user == (oldUser ?: user) }
            when {
                ip.isBlank() -> existing?.let { a.deleteDish(it.id) }
                existing == null -> a.addDish(ip, user)
                existing.host != ip || existing.user != user -> a.updateDish(existing.id, ip, user)
            }
        } catch (e: Exception) {
            message.value = tr("Saved, but dish monitoring failed: %s", e.message ?: "")
        }
    }

    /** Creates missing Netwatch entries for subscribers that already have a dish IP. */
    fun syncAllDishes() = exec { a ->
        var added = 0
        var updated = 0
        for (s in subscribers.value) {
            val ip = s.info.dishIp
            if (ip.isBlank()) continue
            val existing = dishes.value.firstOrNull { it.user == s.username }
            if (existing == null) { a.addDish(ip, s.username); added++ }
            else if (existing.host != ip) { a.updateDish(existing.id, ip, s.username); updated++ }
        }
        message.value = tr("Dish monitoring: %s added, %s updated.", added, updated)
        if (added + updated > 0) logAct(tr("Dish monitoring: %s added, %s updated.", added, updated), "dish.sync", true)
        load(a)
    }

    // ---- bulk actions ------------------------------------------------------

    private fun bulk(list: List<Subscriber>, label: String, onDone: () -> Unit, step: suspend (RouterApi, Subscriber) -> Unit) =
        exec(null, onDone) { a ->
            var done = 0
            var failed = 0
            offerUndo(label, list)
            logAct(tr("%s: %s subscribers", label, list.size), "sub.bulk")
            for (s in list) {
                try { step(a, s); done++ } catch (e: Exception) { failed++ }
            }
            message.value = tr("%s: %s done", label, done) + if (failed > 0) tr(", %s failed", failed) else ""
            load(a)
        }

    fun bulkDisable(list: List<Subscriber>, disabled: Boolean, onDone: () -> Unit) =
        bulk(list, if (disabled) tr("Disabled") else tr("Enabled"), onDone) { a, s ->
            a.patchSecret(s.id, mapOf("disabled" to disabled.toString()))
            if (disabled && s.online) a.kick(s.username)
        }

    fun bulkProfile(list: List<Subscriber>, profile: String, onDone: () -> Unit) =
        bulk(list, tr("Speed set to %s", profile), onDone) { a, s ->
            a.patchSecret(s.id, mapOf("profile" to profile))
            if (s.online) a.kick(s.username)
        }

    fun bulkPaid(list: List<Subscriber>, year: Int, month: Int, paid: Boolean, onDone: () -> Unit) =
        bulk(list, if (paid) tr("Marked paid") else tr("Marked unpaid"), onDone) { a, s ->
            a.patchSecret(s.id, mapOf("comment" to CommentCodec.encode(s.info.withMonth(year, month, paid))))
            recordPayment(s, year, month, paid)
        }

    fun bulkSector(list: List<Subscriber>, sector: Int, onDone: () -> Unit) =
        bulk(list, tr("Moved to Sector %s", sector), onDone) { a, s ->
            a.patchSecret(s.id, mapOf("comment" to CommentCodec.encode(s.info.copy(sector = sector))))
        }

    // ---- CSV import / export -----------------------------------------------

    fun exportCsv(): String = Csv.export(subscribers.value)

    fun importRows(rows: List<ImportRow>, skippedLines: Int, onDone: () -> Unit) = exec(null, onDone) { a ->
        val known = subscribers.value.map { it.username }.toMutableSet()
        val today = LocalDate.now()
        var created = 0
        var duplicate = 0
        var failed = 0
        for (r in rows) {
            if (r.username in known) { duplicate++; continue }
            try {
                var info = PayInfo(r.name, r.phone, r.day, r.fee, r.sector, r.dishIp, dishMac = r.dishMac)
                r.paid?.let { info = info.withMonth(today.year, today.monthValue, it) }
                a.addSecret(r.username, r.password, r.profile, CommentCodec.encode(info), false)
                known += r.username
                if (r.dishIp.isNotBlank()) {
                    try { a.addDish(r.dishIp, r.username) } catch (e: Exception) { /* dish entry can be synced later */ }
                }
                created++
            } catch (e: Exception) {
                failed++
            }
        }
        message.value = tr("Import: %s added, %s already existed, %s failed, %s lines skipped.", created, duplicate, failed, skippedLines)
        load(a)
    }

    // ---- ping from the router: the IP the subscriber is connected with ---------

    fun pingAccount(s: Subscriber, onResult: (PingResult?, String?) -> Unit) {
        val a = api() ?: return onResult(null, tr("No router selected."))
        if (s.address.isBlank()) return onResult(null, tr("The subscriber is offline, so there is no address to ping."))
        viewModelScope.launch {
            try {
                onResult(a.ping(s.address), null)
            } catch (e: Exception) {
                onResult(null, e.message ?: tr("Ping failed"))
            }
        }
    }

    /** Ping of the subscriber's dish IP (still used by the dish card). */
    fun ping(host: String, onResult: (PingResult?, String?) -> Unit) {
        val a = api() ?: return onResult(null, tr("No router selected."))
        viewModelScope.launch {
            try {
                onResult(a.ping(host), null)
            } catch (e: Exception) {
                onResult(null, e.message ?: tr("Ping failed"))
            }
        }
    }

    // ---- connection checks on the main screen ---------------------------------

    /** One check: average time and packet loss, or why it could not be read. */
    class MonitorReading(val avgMs: Double?, val lossPercent: Int?, val error: String? = null,val service:String?=null)

    val monitor = MutableStateFlow<Map<String, MonitorReading>>(emptyMap())

    /** The address of the router's default gateway, found on the router. Null while unknown. */
    val monitorGateway = MutableStateFlow<String?>(null)

    /** The fourth check: the name and the address the owner chose. Both empty when none is set. */
    val monitorCustom = MutableStateFlow(appPrefs.monitorLabel to appPrefs.monitorAddress)
    private var gatewayAt = 0L

    /** The server's address without the scheme, so the router can ping it. */
    fun serverHost(): String = try {
        java.net.URI(com.ispmanager.app.BuildConfig.SERVER_URL).host.orEmpty()
    } catch (e: Exception) {
        ""
    }

    fun setMonitorCustom(label: String, address: String) {
        appPrefs.monitorLabel = label.trim()
        appPrefs.monitorAddress = address.trim()
        monitorCustom.value = appPrefs.monitorLabel to appPrefs.monitorAddress
        monitor.value = monitor.value - "custom"
    }

    /** Pings the checks from the router, all at once. Called every few seconds while the main screen is open. */
    suspend fun tickMonitor() {
        val a = api() ?: return
        val now = System.currentTimeMillis()
        if (now - gatewayAt > 60_000 || (monitorGateway.value == null && now - gatewayAt > 15_000)) {
            gatewayAt = now
            try { monitorGateway.value = a.defaultGateway() } catch (e: Exception) { /* keep the last one */ }
        }
        val targets = mapOf(
            "google" to "8.8.8.8",
            "server" to serverHost(),
            "gateway" to monitorGateway.value.orEmpty(),
            "custom" to monitorCustom.value.second
        ).filterValues { it.isNotBlank() }
        val readings = kotlinx.coroutines.coroutineScope {
            targets.map { (key, address) ->
                async {
                    if(key=="server") return@async key to withContext(Dispatchers.IO) {
                        val start=System.nanoTime()
                        try {
                            val state=ServerApi.health()
                            MonitorReading((System.nanoTime()-start)/1e6,0,service=state)
                        } catch(e:com.ispmanager.app.data.ServerException) {
                            MonitorReading(null,100,service=when {
                                e.message=="database unavailable" -> "Database unavailable"
                                e.code>0 -> "Service unavailable"
                                else -> "Unreachable"
                            })
                        }
                    }
                    key to try {
                        val r = a.ping(address, 4)
                        MonitorReading(r.avgMs, r.lossPercent)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        MonitorReading(null, null, e.message ?: tr("Ping failed"))
                    }
                }
            }.awaitAll()
        }
        monitor.value = readings.toMap()
    }

    // ---- profiles ----------------------------------------------------------

    fun saveProfile(p: Profile) = exec(tr("Profile saved")) { a ->
        if (p.id.isBlank()) a.addProfile(p) else a.updateProfile(p)
        logAct(tr("Speed profile saved: %s", p.name), "speed.profile_save", true)
        load(a)
    }

    fun deleteProfile(p: Profile) = exec(tr("Profile deleted")) { a ->
        a.deleteProfile(p.id)
        logAct(tr("Speed profile removed: %s", p.name), "speed.profile_remove", true)
        load(a)
    }

    // ---- sectors -----------------------------------------------------------

    fun saveSector(
        id: String?, num: Int, host: String, name: String, location: String,
        band: String, brand: String, az: Int?, max: Int, interval: String,
        onDone: () -> Unit
    ) = exec(tr("Sector saved"), onDone) { a ->
        val comment = SectorCodec.encode(num, name, location, band, brand, az, max)
        if (id == null) a.addSector(host, interval, comment)
        else a.updateSector(id, host, interval, comment)
        load(a)
    }

    fun deleteSector(sector: Sector, onDone: () -> Unit) = exec(tr("Sector deleted"), onDone) { a ->
        a.deleteSector(sector.id)
        load(a)
    }

    // ---- dashboard: router health, WAN graph, top users -------------------------

    private suspend fun resolveWan(a: RouterApi): String? {
        val chosen = appPrefs.wanPort
        if (chosen.isNotBlank()) return chosen
        return try { a.defaultRouteInterface() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }
            ?: try { a.listPorts().firstOrNull { it.type == "ether" && it.running }?.name } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }
    }

    fun capacity()=application.getSharedPreferences(application.accountFile("line_mbps"),0).getString(activeId.value.orEmpty(),"").orEmpty()
    fun setCapacity(value:String) { application.getSharedPreferences(application.accountFile("line_mbps"),0).edit().putString(activeId.value.orEmpty(),value).apply() }
    fun chosenWan(): String = appPrefs.wanPort

    fun setWanPort(name: String) {
        appPrefs.wanPort = name
        wanName.value = null
        wanHistory.value = emptyList()
    }

    /** First load of the dashboard; after that call [tickDashboard] every couple of seconds. */
    suspend fun dashboardCards(): Pair<Int,Int>? = try {
        api()?.cardCounts()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) { null }

    suspend fun loadDashboard() {
        dashError.value = null
        wanHistory.value = emptyList()
        wanName.value = null
        dashTick = 0
        tickDashboard()
    }

    /** One sample every 2 seconds, so 450 samples are 15 minutes. */
    private val WAN_SAMPLES = 450

    suspend fun tickDashboard() {
        val a = api() ?: return
        try {
            if (wanName.value == null) wanName.value = resolveWan(a)
            val wan = wanName.value
            if (wan != null) {
                val t = a.trafficNow(listOf(wan))[wan]
                // On the WAN port, rx is what comes in from the provider (download).
                if (t != null) wanHistory.value = (wanHistory.value + (t.first to t.second)).takeLast(WAN_SAMPLES)
            }
            if (dashTick % 5 == 0) {
                resource.value = a.resources()
                updateTopUsers(a)
            }
            dashError.value = null
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (apiCache?.second !== a) return
            dashError.value = when ((e as? com.ispmanager.app.data.RouterException)?.code) {
                401 -> tr("Wrong username or password (401).")
                403 -> tr("This user has no permission for that action (403).")
                else -> if (language.value == Lang.AR) "تعذر تحديث بيانات الراوتر. سنحاول مجدداً تلقائياً."
                        else "Could not refresh router data. Retrying automatically."
            }
        }
        dashTick++
    }

    private suspend fun updateTopUsers(a: RouterApi) {
        val online = subscribers.value.filter { it.online }
        if (online.isEmpty()) { topUsers.value = emptyList(); return }
        try {
            val traffic = a.trafficNow(online.map { "<pppoe-${it.username}>" })
            topUsers.value = online.mapNotNull { s ->
                val t = traffic["<pppoe-${s.username}>"] ?: return@mapNotNull null
                // On a PPPoE server interface, tx goes to the subscriber (their download).
                TopUser(s.id, s.label, down = t.second, up = t.first)
            }.sortedByDescending { it.down + it.up }.filter { it.down + it.up > 0 }.take(5)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            topUsers.value = emptyList()
        }
    }

    // ---- live traffic of one subscriber --------------------------------------

    fun clearSubTraffic() {
        subTraffic.value = emptyList()
    }

    suspend fun tickSubTraffic(username: String) {
        val a = api() ?: return
        val name = "<pppoe-$username>"
        try {
            val t = a.trafficNow(listOf(name))[name] ?: return
            subTraffic.value = (subTraffic.value + (t.second to t.first)).takeLast(40)
        } catch (e: Exception) {
            // The session may have just ended; the next tick shows it.
        }
    }

    // ---- ports and router health ---------------------------------------------

    /** First load of the port list; after that call [tickPorts] every couple of seconds. */
    suspend fun loadPorts() {
        val a = api() ?: return
        try {
            ports.value = a.listPorts()
            portHistory.value = emptyMap()
            resource.value = a.resources()
            portError.value = null
        } catch (e: Exception) {
            portError.value = e.message ?: tr("Cannot read ports")
        }
        tickPorts()
    }

    suspend fun tickPorts() {
        val a = api() ?: return
        val current = ports.value
        if (current.isEmpty()) return
        try {
            val running = current.filter { it.running }.map { it.name }
            val traffic = a.trafficNow(running)
            val ether = a.ethernetStatus(current.filter { it.type == "ether" && it.running }.map { it.name })
            val history = portHistory.value.toMutableMap()
            ports.value = current.map { p ->
                val t = traffic[p.name]
                val e = ether[p.name]
                if (t != null) history[p.name] = ((history[p.name] ?: emptyList()) + (t.first to t.second)).takeLast(40)
                p.copy(
                    rate = e?.first ?: p.rate,
                    fullDuplex = e?.second ?: p.fullDuplex,
                    rxBps = t?.first ?: 0L,
                    txBps = t?.second ?: 0L
                )
            }
            portHistory.value = history
            if (++portTick % 5 == 0) resource.value = a.resources()
            portError.value = null
        } catch (e: Exception) {
            portError.value = e.message ?: tr("Cannot read ports")
        }
    }

    // ---- backup, events ------------------------------------------------------

    fun createBackup() = exec(tr("Backup saved on the router")) { a ->
        val name = "isp-app-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
        a.createBackup(name)
        backups.value = a.listBackupFiles()
    }

    fun loadBackups() = exec { a -> backups.value = a.listBackupFiles() }

    fun refreshEvents() {
        events.value = eventLog.all()
    }

    fun clearEvents() {
        eventLog.clear()
        events.value = emptyList()
    }

    // ---- devices opened for a while through the tunnel -----------------------------

    val tempOpenings = MutableStateFlow<List<com.ispmanager.app.data.TempOpening>>(emptyList())

    fun loadTempOpenings() {
        val a = api() ?: return
        viewModelScope.launch {
            try { tempOpenings.value = a.listTempOpenings() } catch (e: Exception) { /* the list stays as it was */ }
        }
    }

    /**
     * Opens a device inside the network to this phone's tunnel for a while, then gives the address to open in the browser.
     * Only meaningful outside the network, where the router is reached at its tunnel address.
     */
    fun openDevice(ip: String, port: Int, minutes: Int, onOpened: (String) -> Unit) {
        val host = activeConn()?.tunnelHost
        if (host.isNullOrBlank()) {
            message.value = tr("The router's tunnel address is not known yet. Connect from outside the network once.")
            return
        }
        var url: String? = null
        exec(tr("Opened for %s minutes", minutes), { url?.let(onOpened) }) { a ->
            val phone = session.vpnInfo?.let { org.json.JSONObject(it).optString("tunnel_ip") }.orEmpty()
            if (!outside.value || !phone.startsWith("10.99.200.") || a.connection().host != host)
                throw IllegalStateException(tr("Reconnect the phone VPN first."))
            val o = a.openDeviceTemporarily(ip.trim(), port, minutes, phone)
            logAct(tr("Opened %s for %s minutes", ip, minutes), "device.open", true)
            tempOpenings.value = a.listTempOpenings()
            url = (if (port == 443) "https" else "http") + "://" + host + ":" + o.listenPort + "/"
        }
    }

    fun closeOpening(token: String) = exec(tr("Closed")) { a ->
        val ip = tempOpenings.value.firstOrNull { it.token == token }?.deviceIp.orEmpty()
        a.closeTempOpening(token)
        logAct(tr("Closed the opening of %s", ip), "device.close", true)
        tempOpenings.value = a.listTempOpenings()
    }

    // ---- router connections ------------------------------------------------

    fun testConnection(draft: RouterConn, onResult: (ok: Boolean, text: String, fingerprint: String?) -> Unit) {
        viewModelScope.launch {
            try {
                // Test always starts with no pinned certificate so a changed one can be re-trusted.
                val api = RouterApi(draft.copy(certFingerprint = null))
                val info = api.systemSummary()
                onResult(true, info, api.seenFingerprint)
            } catch (e: Exception) {
                onResult(false, e.message ?: tr("Connection failed"), null)
            }
        }
    }

    private fun clearRouterData() {
        dashError.value = null
        salesStore=salesFor(activeId.value)
        sales.value=salesStore.all()
        hotspotInfo.value=null
        cardDraft.value=null
        ports.value=emptyList()
        addons.value=null
        apiCache = null
        subscribers.value = emptyList()
        profiles.value = emptyList()
        sectors.value = emptyList()
        dishes.value = emptyList()
        resource.value = null
        wanName.value = null
        wanHistory.value = emptyList()
        topUsers.value = emptyList()
    }

    fun saveConnection(c: RouterConn) {
        val list = connections.value.toMutableList()
        val index = list.indexOfFirst { it.id == c.id }
        if (index >= 0) list[index] = c else list += c
        connections.value = list
        store.saveAll(list)
        if (activeId.value == null || list.size == 1) {
            setActive(c.id)
        } else if (activeId.value == c.id) {
            apiCache = null
            routeState.value="Connecting…"
            retryRoute.value++
        }
    }

    fun setActive(id: String) {
        routeState.value="Connecting…"
        activeId.value = id
        store.saveActiveId(id)
        clearRouterData()
        retryRoute.value++
    }

    fun deleteConnection(id: String) {
        val list = connections.value.filter { it.id != id }
        connections.value = list
        store.saveAll(list)
        if (activeId.value == id) {
            val next = list.firstOrNull()?.id
            activeId.value = next
            store.saveActiveId(next)
            clearRouterData()
            routeState.value="Connecting…"
        }
    }
}
