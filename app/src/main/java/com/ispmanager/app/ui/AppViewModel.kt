package com.ispmanager.app.ui

import com.ispmanager.app.data.ArchiveBatch
import com.ispmanager.app.data.ArchiveBatchIO
import com.ispmanager.app.data.ArchiveStatus
import com.ispmanager.app.data.BillingArchive
import com.ispmanager.app.data.previewArchive
import com.ispmanager.app.data.runArchivePass
import com.ispmanager.app.data.ArchivePlan
import com.ispmanager.app.data.BillingArchiveStore
import com.ispmanager.app.data.readRouterSnapshot
import com.ispmanager.app.data.raiseRestSessionLimit
import com.ispmanager.app.data.TrafficText
import com.ispmanager.app.data.Exchange
import com.ispmanager.app.data.CollectionInput
import com.ispmanager.app.data.PartialMonth
import com.ispmanager.app.data.dollarCollection
import com.ispmanager.app.data.usdPrice
import com.ispmanager.app.data.routerBatch
import com.ispmanager.app.data.routerRead
import com.ispmanager.app.data.PaymentBook
import com.ispmanager.app.data.PaymentClient
import com.ispmanager.app.data.paymentSubject
import com.ispmanager.app.data.bookForWrite
import com.ispmanager.app.data.initialBook
import com.ispmanager.app.data.serverPlan
import com.ispmanager.app.data.expectedBook
import kotlinx.coroutines.sync.withLock
import com.ispmanager.app.data.PaymentResolution
import com.ispmanager.app.data.paymentResolution
import com.ispmanager.app.data.SalesStore
import com.ispmanager.app.data.SaleEntry
import com.ispmanager.app.data.subscriberEditComment
import com.ispmanager.app.data.validateBillingHistory
import com.ispmanager.app.data.billingIdentity
import com.ispmanager.app.data.withBillingIdentity
import com.ispmanager.app.data.broadbandKey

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
import com.ispmanager.app.data.DishAccess
import com.ispmanager.app.data.DishLan
import com.ispmanager.app.data.localDishAddress
import com.ispmanager.app.data.localSnmpNetwork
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
            day = day.trim().toIntOrNull(),
            fee = com.ispmanager.app.data.parsePrice(fee)?.amount,
            currency = com.ispmanager.app.data.parsePrice(fee)?.unit ?: "$",
            sector = sector.trim().toIntOrNull(),
            dishIp = dishIp.trim(),
            months = existing?.months ?: emptyMap(),
            billingFrom = existing?.billingFrom,
            until = existing?.until,
            dishMac = CommentCodec.normalizeMac(dishMac),
            discount = com.ispmanager.app.data.billingAmountOrNull(discount)?.takeIf { it > 0 }
        )
        if (existing == null) info = info.withMonth(today.year, today.monthValue, paid)
        return info
    }
}

/** What a subscriber looked like before an action, so the action can be undone. */
data class SubSnap(val id: String, val username: String, val disabled: Boolean, val profile: String, val comment: String, val online: Boolean)

private class BillingUnconfirmed(message:String):IllegalStateException(message)
data class PaymentBefore(val before:PaymentBook,val after:PaymentBook,val settled:Boolean)
data class UndoAction(val label: String, val snaps: List<SubSnap>,val payments:Map<String,PaymentBefore> = emptyMap(),val changes:Map<String,Map<String,String>> = emptyMap())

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
data class CardDraft(val spec: CardSpec, val batch: String, val codes: List<Pair<String, String>>,val routerKey:String)

internal enum class SubscriberReadIssue { Network, Other }

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val store = ConnectionStore(app)
    private val appPrefs = AppPrefs(app)
    private val networkPrefs=app.getSharedPreferences(app.accountFile("app_prefs"),0)
    internal val exchange = MutableStateFlow(Exchange.decode(networkPrefs.getString("exchange",null)))
    internal fun saveExchange(value: Exchange?): Boolean {
        val ok = networkPrefs.edit().putString("exchange",value?.encoded.orEmpty())
            .putBoolean("dirty:exchange",true).commit()
        if (ok) exchange.value = value
        else message.value = phrase("تعذّر حفظ سعر الصرف.","Could not save the exchange rate.")
        return ok
    }
    private var eventLog = EventLog(app,store.loadActiveId())

    private val activityLog = ActivityLog(app)
    private val qualityStore = QualityStore(app)
    private var sectorData=com.ispmanager.app.data.SectorData(app,store.loadActiveId(),store.loadAll().map{it.id})
    private val sectorSecrets get()=sectorData.secrets
    internal val sshApprovals=MutableStateFlow<List<com.ispmanager.app.data.SshApproval>>(emptyList())
    private fun requestSshApproval(e:Throwable,scope:com.ispmanager.app.data.SectorData){
        if(scope!==sectorData || e !is com.ispmanager.app.data.SshApprovalRequired)return
        val candidate=e.approval
        if(candidate !in sshApprovals.value)sshApprovals.value=(sshApprovals.value+candidate).take(256)
    }
    internal fun resolveSshApprovals(candidates:List<com.ispmanager.app.data.SshApproval>,approve:Boolean){
        val shown=candidates.filter{it in sshApprovals.value}
        sshApprovals.value=sshApprovals.value.filterNot{it in shown}
        if(!approve||shown.isEmpty())return
        val saved=shown.count{runCatching{sectorSecrets.approve(it)}.getOrDefault(false)}
        message.value=phrase("حُفظت $saved من ${shown.size} موافقات. اضغط إعادة الفحص.","Saved $saved of ${shown.size} approvals. Check again.")
    }
    internal fun resolveSshApproval(candidate:com.ispmanager.app.data.SshApproval,approve:Boolean){
        if(candidate !in sshApprovals.value)return
        sshApprovals.value=sshApprovals.value.filterNot{it==candidate}
        if(approve){
            val saved=runCatching{sectorSecrets.approve(candidate)}.getOrDefault(false)
            message.value=if(saved)phrase("حُفظت الموافقة. أعد العملية يدويًا.","Approval saved. Retry the operation manually.")
            else phrase("تغيرت بيانات الثقة أو تعذر حفظها. أعد الفحص.","Trust state changed or could not be saved. Check again.")
        }
    }

    private val sectorStore get()=sectorData.reports
    val sectorReports = MutableStateFlow(sectorStore.all())
    /** Host of the sector being read over SSH, or null. */
    val sectorBusy = MutableStateFlow<String?>(null)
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
    private fun salesFor(id:String?)=com.ispmanager.app.data.SalesStore.forRouter(application,id)
    private var salesStore=salesFor(activeId.value)
    val sales = MutableStateFlow(salesStore.all())
    val pendingBilling = MutableStateFlow(runCatching{salesStore.pendingPayment()?.username}.getOrNull())
    val salesLedgerIssue = MutableStateFlow(salesStore.hasLedgerIssue() || salesStore.unassignedLegacy)
    private fun updateBillingState(ledger:SalesStore) {
        if(ledger!==salesStore)return
        pendingBilling.value=runCatching{ledger.pendingPayment()?.username}.getOrNull()
        salesLedgerIssue.value=ledger.hasLedgerIssue() || ledger.unassignedLegacy
    }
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
    private var runningOperations=0
    val loading = MutableStateFlow(false)
    val message = MutableStateFlow<String?>(null)

    /** WAN interface in use, and its last samples as (download, upload) bits per second. */
    val wanName = MutableStateFlow<String?>(null)
    val wanHistory = MutableStateFlow<List<Pair<Long, Long>>>(emptyList())
    val wanCurrent = MutableStateFlow<Pair<Long,Long>?>(null)
    private var wanPoints=emptyList<Pair<Long,Pair<Long,Long>>>()
    private var wanResolvedAt=0L
    val topUsers = MutableStateFlow<List<TopUser>>(emptyList())
    val dashError = MutableStateFlow<String?>(null)

    /** Live traffic of the subscriber page, as (download, upload) bits per second. */
    val subTraffic = MutableStateFlow<List<Pair<Long, Long>>>(emptyList())
    val subTrafficCurrent = MutableStateFlow<Pair<Long,Long>?>(null)

    private var wanSampleAt=0L
    val routerLatencyMs=MutableStateFlow<Long?>(null)
    val lastRefresh=MutableStateFlow<Long?>(null)
    internal val subscriberReadIssue = MutableStateFlow<SubscriberReadIssue?>(null)
    val netwatchKnown=MutableStateFlow(false)
    private val loadLock=kotlinx.coroutines.sync.Mutex()
    private val operationLock=kotlinx.coroutines.sync.Mutex()
    private var refreshing:RouterApi?=null
    @Volatile private var apiCache: Pair<RouterConn, RouterApi>? = null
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
        routerLatencyMs.value=null
        appPrefs.outsideNetwork = outsideNetwork
        if (outsideNetwork) verifiedLan = null
        outside.value = outsideNetwork
        apiCache = null
        resetWan()
        netwatchKnown.value=false
        lastRefresh.value=null
        subscriberReadIssue.value = null
        monitor.value=emptyMap()
        monitorGateway.value=null
        gatewayAt=0L
        if (activeConn() != null) {
            refresh()
            checkSetup()
        }
    }

    // ---- the router's ARAM-TEK setup, checked every time the app connects ------------------------

    private var setupChecking:RouterApi? = null

    /**
     * Looks at what the router should have for ARAM-TEK (the tunnel, the heartbeat, the two backup schedulers) and
     * puts right what the app's user is allowed to. Only ARAM-TEK's own schedulers are touched, never the customers'
     * data. A router the server does not know, an unreachable server or router: nothing happens, the next connection tries again.
     */
    private fun checkSetup() {
        val a = api() ?: return
        if (setupChecking===a) return
        setupChecking = a
        val selected=activeConn() ?: return
        val generation=retryRoute.value
        fun current()=generation==retryRoute.value && selected==activeConn() && apiCache?.second===a && routeState.value in listOf("Local network","Connected via VPN")
        viewModelScope.launch {
            try {
                val token = session.token ?: return@launch
                val rows = withContext(Dispatchers.IO) { ServerApi.routers(token) }
                if (rows.length() == 0) return@launch
                if(!current() || session.token!=token)return@launch
                val host=selected.tunnelHost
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
                if(!current() || session.token!=token)return@launch
                val specs = withContext(Dispatchers.IO) { ServerApi.schedulerSpecs(token, routerId) }
                if(!current() || session.token!=token)return@launch
                val report = a.inspectSetup(specs)
                if(!current() || session.token!=token)return@launch
                if (!report.tunnelThere) {
                    message.value = tr("The router's tunnel is missing, so the app cannot reach it from outside. Run the router setup again.")
                }
                if (!report.tunnelThere || report.problems.isEmpty()) return@launch
                val names = report.problems.joinToString(" · ") { SetupHealth.label(it.spec.name) }
                if (report.token == null) {
                    message.value = tr("The router's backup schedules are missing and cannot be restored from here: %s. Run the router setup again.", names)
                    return@launch
                }
                if(!current() || session.token!=token)return@launch
                val fixed = a.repairSchedulers(report.problems, report.token)
                if(!current() || session.token!=token)return@launch
                val text = fixed.joinToString(" · ") { SetupHealth.label(it) }
                message.value = tr("The router's setup was corrected: %s", text)
                logAct(tr("Corrected the router's setup: %s", text), "router.setup.repair", true,a)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: com.ispmanager.app.data.RouterUnreachable) {
                // The router is not reachable right now; the next connection checks again.
            } catch (e: com.ispmanager.app.data.ServerException) {
                // The server is not reachable, or does not have this yet; the next connection checks again.
            } catch (e: Exception) {
                if(current()) message.value = tr("Could not check the router's setup: %s", e.message ?: tr("Request failed"))
            } finally {
                if(setupChecking===a)setupChecking=null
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

    fun reloadCloudSettings(){
        exchange.value=Exchange.decode(networkPrefs.getString("exchange",null))
        languageOverride.value=appPrefs.languageOverride
        refreshLanguage()
        theme.value=appPrefs.theme
        fontSize.value=appPrefs.fontSize
        cutoffDays.value=appPrefs.cutoffDays
        reminder.value=appPrefs.reminder
        salesReports.value=appPrefs.salesReports
        networkName.value=appPrefs.networkName
        networkPhone.value=appPrefs.networkPhone
        countryCode.value=appPrefs.countryCode
        Dialing.code=appPrefs.countryCode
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
    fun logAct(text:String,action:String="app.change",router:Boolean=false,source:RouterApi?=null) {
        val token=session.token?:return
        if(!activityLog.belongsTo(application,session,token))return
        // Attribution is optional. Only the connection that actually ran the operation may supply it.
        if(source!=null && (apiCache?.second!==source||runCatching{source.ensureCurrentRoute()}.isFailure))return
        val serial=if(router&&source!=null && source.connection().useHttps && source.seenFingerprint!=null)
            source.connection().certFingerprint?.let{session.knownBoard(it)}?.uppercase(java.util.Locale.ROOT) else null
        try {
            activityLog.add(text,action,router,serial)
            activity.value=activityLog.all()
            syncActions()
        }catch(_:Exception){
            message.value=phrase("تعذر حفظ سجل العملية محلياً. راجع مساحة التخزين والمزامنة.","Could not save activity locally. Check storage and sync.")
        }
    }

    fun clearActivity() {
        val token=session.token?:return
        if(!activityLog.belongsTo(application,session,token))return
        runCatching{activityLog.clear()}.onFailure{
            message.value=phrase("تعذر حفظ سجل النشاط.","Could not save activity history.")
        }
        activity.value=activityLog.all()
    }

    private val session by lazy { com.ispmanager.app.data.Session(application) }
    private var syncing = false
    private var syncAgain = false

    init { syncActions() }

    /** Sends the actions the server does not have and pulls the ones the phone does not have. Failures are retried later. */
    fun syncActions() {
        if (syncing) { syncAgain = true; return }
        val token: String? = try { session.token } catch (e: Exception) { null }
        if(token==null || !activityLog.belongsTo(application,session,token))return
        syncing = true
        viewModelScope.launch {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.ispmanager.app.data.ActionSync.run(activityLog,token,application,session)
                }
                if(activityLog.belongsTo(application,session,token))activity.value=activityLog.all()
            } catch (e:kotlinx.coroutines.CancellationException){throw e} catch (e: Exception) {
                // Offline or the server said no: the entries stay unsent and go out with the next action or the next start.
            } finally {
                syncing = false
                if (syncAgain) { syncAgain = false; syncActions() }
            }
        }
    }

    private fun snap(list: List<Subscriber>) =
        list.map { SubSnap(it.id, it.username, it.disabled, it.profile, it.rawComment, it.online) }

    private fun offerUndo(label: String, before: List<Subscriber>, fields:Map<String,String>) {
        undo.value = UndoAction(label, snap(before),changes=before.associate{it.id to fields})
    }

    fun dismissUndo() { undo.value = null }

    /** Puts the subscribers back as they were before the last action. */
    fun undoLast() {
        val u = undo.value ?: return
        undo.value = null
        exec(tr("Undone")) { a ->
            val ledger=salesStore
            var failures=0
            for (s in u.snaps) {
                if(apiCache?.second!==a)return@exec
                try {
                    val payment=u.payments[s.id]
                    if(payment!=null){
                        val row=subscribers.value.single { it.id==s.id && it.username==s.username }
                        requireSubscriberSnapshot(a,row)
                        check(!row.historyMissing && row.paymentBook==payment.after)
                        val previous=payment.before.copy(revision=payment.after.revision,
                            removed=payment.before.removed+(payment.after.receipts.keys-payment.before.receipts.keys))
                        commitBook(a,row,previous,paymentClient(a))
                    } else {
                        val live=a.billingSecret(s.id,s.username)
                        guardPendingSubscriber(ledger,s.id)
                        val expected=u.changes[s.id] ?: error("No verified fields to undo")
                        val restored=expected.mapValues{(key,value)->
                            check(live.optString(key)==value) {
                                phrase("تغيرت البيانات بعد العملية؛ لا يمكن التراجع.","Subscriber fields changed; cannot undo.")
                            }
                            when(key){
                                "disabled"->s.disabled.toString()
                                "profile"->s.profile
                                "comment"->s.comment
                                else->error("Unsupported undo field")
                            }
                        }
                        a.patchSecret(s.id,restored)
                        if (s.online && restored.keys.any{it=="profile" || it=="disabled"}) a.kick(s.username)
                    }
                } catch(e:kotlinx.coroutines.CancellationException){throw e}
                  catch (_: Exception) { failures++ }
            }
            if(apiCache?.second!==a)return@exec
            if(failures==0)logAct(tr("Undone: %s", u.label), "undo")
            load(a)
            if(failures>0)error(if(language.value==Lang.AR)"تعذر التراجع عن $failures عملية" else "Could not undo $failures changes")
        }
    }

    // ---- grace period, overdue list --------------------------------------------

    private fun guardPendingSubscriber(ledger:SalesStore,id:String) {
        check(ledger.pendingPayment()?.subscriberId!=id) {
            phrase("توجد دفعة معلقة لهذا المشترك؛ راجع المبيعات أولاً.","This subscriber has a pending payment; review Sales first.")
        }
    }

    private suspend fun requireSubscriberSnapshot(a:RouterApi,s:Subscriber) {
        guardPendingSubscriber(salesStore,s.id)
        val row=a.billingSecret(s.id,s.username)
        check(row.optString("comment")==s.rawComment && row.optString("profile")==s.profile &&
            row.optBoolean("disabled")==s.disabled) {
            phrase("تغير سجل المشترك؛ حدّث البيانات قبل التعديل.","Subscriber record changed; refresh before editing.")
        }
    }

    fun extend(s: Subscriber, days: Int?) = exec(
        if (days == null) tr("Extension removed") else tr("Extended by %s days", days)
    ) { a ->
        requireSubscriberSnapshot(a,s)
        val info = CommentCodec.parse(s.rawComment).copy(until = days?.let { LocalDate.now().plusDays(it.toLong()) })
        val fields=mapOf("comment" to subscriberEditComment(s.rawComment,info))
        a.patchSecret(s.id,fields)
        if(apiCache?.second!==a)return@exec
        offerUndo(tr("Extension for %s", s.label), listOf(s),fields)
        logAct(if (days == null) tr("%s: extension removed", s.label) else tr("%s: extended by %s days", s.label, days), "sub.extend")
        load(a)
    }

    /** Subscribers who are late by more than the chosen days, with how many days late they are. */
    fun cutoffList(): List<Pair<Subscriber, Int>> {
        val today = LocalDate.now()
        val grace = cutoffDays.value
        return subscribers.value.filter { !it.disabled && !it.historyMissing && payStatus(it.info).kind == PayKind.UNPAID }.mapNotNull { s ->
            if(runCatching{validateBillingHistory(s.rawComment)}.isFailure)return@mapNotNull null
            val late = com.ispmanager.app.data.cutoffLateDays(s.info,today) ?: return@mapNotNull null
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
                    val name=chosenWan().ifBlank { a.defaultRouteInterface().orEmpty() }
                    if(name.isBlank()) null else a.trafficNow(listOf(name))[name]?.let {
                        val cap=capacity().toDoubleOrNull()?:0.0
                        name+"\n"+TrafficText.rates(it.first,it.second,true)+"\n"+(if(cap>0) (100*it.first/(cap*1e6)).toInt().toString()+"% من سعة التحميل" else "السعة غير محددة")
                    }
                }.getOrNull() }
                val checks=listOf("الإنترنت" to "8.8.8.8","البوابة" to "",
                    "السكتر" to sector?.host.orEmpty(),"الصحن" to s.info.dishIp,
                    "الحساب" to if(s.online) s.address else "").map { (label,ip) ->
                    async {
                        val addr=if(label=="البوابة") runCatching{a.defaultGateway()}.getOrNull().orEmpty() else ip
                        val ping=if(addr.isBlank()) null else runCatching { a.ping(addr,5) }.getOrNull()
                        Triple(label,addr,ping)
                    }
                }.awaitAll()
                val rates=profiles.value.firstOrNull{it.name==s.profile}?.rateLimit.orEmpty().substringBefore(' ').split('/')
                val upCap=parseRateBps(rates.first())
                val downCap=parseRateBps(rates.last())
                val data=traffic.await()
                val line=wan.await()
                val findings=mutableListOf<String>()
                if(!s.online) findings+="الحساب غير متصل حالياً."
                val client=StringBuilder("📡 تقرير فحص الإنترنت\n")
                if(s.info.name.isNotBlank() && !s.info.name.any { it=='.' || it==':' }) client.appendLine(s.info.name)
                val owner=StringBuilder("الحساب "+s.username+" • "+s.label+"\nالسكتر "+(sector?.name?:"—")+"\nWAN "+(line?:"غير متاح")+"\n")
                fun both(msg:String){client.appendLine(msg);owner.appendLine(msg)}
                both(java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))
                both(if(s.online) "الحساب متصل منذ "+s.uptime else "الحساب غير متصل")
                if(downCap>0 && upCap>0) both("الباقة\n"+TrafficText.rates(downCap,upCap,true))
                owner.appendLine("البروفايل "+s.profile)
                for((label,ip,p) in checks){
                    val summary=when {
                        p==null || p.sent==0 -> "⚪ قياس غير متاح"
                        p.received==0 -> "🔴 لم يستجب للفحص"
                        p.lossPercent>0 -> "🟠 فقدان "+p.lossPercent+"%"
                        else -> "🟢 استجابة طبيعية"
                    }
                    client.appendLine(label+" • "+summary)
                    owner.appendLine(label+" "+ip+" "+summary+" "+(p?.avgMs?.toInt()?.toString()?:"—")+" ms • "+(p?.lossPercent?.toString()?:"—")+"%")
                    if(p!=null && p.sent>0 && p.lossPercent>0) findings+="تحقق من اتصال "+label+"، قد يكون هناك فقد أو حجب لطلبات الفحص."
                }
                if(data!=null && !data.optBoolean("stale") && data.optInt("count")>0){
                    val d=data.getJSONObject("down")
                    val u=data.getJSONObject("up")
                    both("آخر "+data.getInt("seconds")+" ثانية من القياسات المتاحة")
                    both("المتوسط\n"+TrafficText.rates(d.getLong("avg"),u.getLong("avg"),true))
                    owner.appendLine("الذروة\n"+TrafficText.rates(d.getLong("peak"),u.getLong("peak"),true))
                    if(downCap>0 && d.getLong("avg")>downCap) findings+="متوسط التحميل أعلى من سرعة الباقة."
                    if(upCap>0 && u.getLong("avg")>upCap) findings+="متوسط الرفع أعلى من سرعة الباقة."
                } else both("لا توجد قياسات ترافيك حديثة كافية.")
                if(data!=null){
                    val rows=data.getJSONArray("days")
                    val dates=(0 until rows.length()).map {rows.getJSONObject(it)}
                    val today=data.getString("today")
                    for((title,key) in listOf("اليوم" to today,"الشهر ضمن آخر 30 يوماً" to today.take(7))){
                        val days=dates.filter { it.getString("date").startsWith(key) }
                        if(days.isNotEmpty()) owner.appendLine(title+"\n"+TrafficText.usage(days.sumOf{it.getLong("down")},days.sumOf{it.getLong("up")},true)+"\nالانقطاعات المرصودة "+days.sumOf{it.optInt("drops")}+" • فترات ناقصة "+days.sumOf{it.optInt("gaps")})
                    }
                }
                both(if(findings.isEmpty()) "لا يظهر عطل مؤكد من القياسات المتاحة." else findings.joinToString("\n"))
                report.value=ReportState(false,1f,client.toString(),owner=owner.toString())
            } catch(e:kotlinx.coroutines.CancellationException){ throw e }
            catch(e:Exception){report.value=ReportState(false,0f,error=e.message?:tr("Request failed"))}
        }
    }



    /** "8M" -> 8_000_000; "512k" -> 512_000. Returns 0 when it cannot be read. */
    private fun parseRateBps(t: String): Long {
        val m = Regex("^(\\d+(?:\\.\\d+)?)([kKmMgG]?)$").find(t.trim()) ?: return 0
        val n = m.groupValues[1].toDouble()
        return (n * when (m.groupValues[2].lowercase()) { "k" -> 1e3; "m" -> 1e6; "g" -> 1e9; else -> 1.0 }).toLong()
    }

    // ---- open speed ----------------------------------------------------------------

    fun timedFree(s:Subscriber,minutes:Int)=exec(tr("Settings updated")){ a ->
        a.timedSpeed(s.username,s.address,minutes)
        freeQueues.readFor(a){a.listFreeQueues()}
    }
    suspend fun refreshQueues() {
        val a=api()?:return
        try { freeQueues.readFor(a){a.listFreeQueues()} }
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){ /* Keep last reading until the next visible tick. */ }
    }
    fun freeAll() = freeQueues.value.firstOrNull { it.name == "free-all" }
    fun freeOf(user: String) = freeQueues.value.firstOrNull { it.name == "free-u-$user" }

    fun saveFree(name: String, target: String, time: String, active: Boolean, msg: String) = exec(msg) { a ->
        val ex = freeQueues.value.firstOrNull { it.name == name }
        a.saveFreeQueue(ex?.id, name, target, time, !active)
        logAct(tr("Open speed saved: %s", name), "free.save", true,a)
        freeQueues.readFor(a){a.listFreeQueues()}
    }

    fun removeFree(q: com.ispmanager.app.data.FreeQueue) = exec(tr("Removed")) { a ->
        a.deleteQueue(q.id)
        logAct(tr("Open speed removed: %s", q.name), "free.remove", true,a)
        freeQueues.readFor(a){a.listFreeQueues()}
    }

    // ---- sector radios over SSH ------------------------------------------------------

    fun sshCreds(host: String) = sectorSecrets.get(host)

    fun saveSshCreds(host: String, c: com.ispmanager.app.data.SshCreds) {
        sectorSecrets.put(host, c)
        sectorBusy.value = sectorBusy.value // nudge collectors
        message.value = tr("Login saved")
    }

    fun clearSsh(host: String) {
        sectorSecrets.remove(host)
        sectorStore.remove(host)
        sectorReports.value = sectorStore.all()
    }

    fun fetchSectorReport(sec: Sector, quiet: Boolean = false) {
        val creds = sectorSecrets.get(sec.host) ?: return
        if (sectorBusy.value != null) return
        val scope=sectorData
        sectorBusy.value = sec.host
        viewModelScope.launch {
            try {
                val r = com.ispmanager.app.data.SectorSsh.fetch(sec.host, sec.brand, creds, scope.secrets)
                if(scope!==sectorData || scope.secrets.get(sec.host)!=creds)return@launch
                sectorStore.save(sec.host, r)
                sectorReports.value = sectorStore.all()
                if (!quiet) message.value = tr("Sector report updated")
            } catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch (e: Exception) {
                if (scope===sectorData && !quiet){requestSshApproval(e,scope);message.value=e.message ?: tr("Cannot read the sector")}
            } finally {
                if(scope===sectorData)sectorBusy.value = null
            }
        }
    }

    // ---- receiver dishes: selection and bulk changes over SSH ---------------------------

    /** One line of progress for a radio. state: 0 waiting, 1 working, 2 done, 3 failed. */
    data class DishRun(val state: Int, val message: String = "", val ssid: String = "", val firmware: String = "", val station: Boolean = true)

    var passwordsOnly=false
    val dishSel = MutableStateFlow<Set<String>>(emptySet())
    val dishRuns = MutableStateFlow<Map<String, DishRun>>(emptyMap())
    val dishBusy = MutableStateFlow(false)
    /** Login used for the dishes in this session. Kept in memory only, never saved. */
    private var dishCreds: com.ispmanager.app.data.SshCreds? = null
    /** Radios whose login password was already changed in this session: key -> the password they have now. */
    private val dishChanged = mutableMapOf<String, String>()
    private val dishLimit = kotlinx.coroutines.sync.Semaphore(4)

    fun setDishSelection(users: Set<String>) { dishSel.value = users }

    @Volatile internal var verifiedLan: Pair<RouterConn, android.net.Network>? = null
    @Volatile private var dishGeneration=0L
    fun clearDishSession() {
        dishGeneration++
        dishCreds = null
        dishChanged.clear()
        radioPicked = emptySet()
        dishRuns.value = emptyMap()
    }

    /** Radios picked by IP range, and the router they were listed from. They are not subscriber records. */
    private var radioPicked: Set<String> = emptySet()
    private var radioRouter: String? = null

    internal fun verifyRadios(ips: List<String>, user: String, password: String) {
        if (dishBusy.value || outside.value) return
        radioPicked = ips.toSet()
        radioRouter = activeId.value
        verifyDishes(ips.map { com.ispmanager.app.data.radioKey(it) }, user, password)
    }

    /** Checks again only the radios that failed; the ones already picked and verified are kept. */
    internal fun retryRadios(ips: List<String>, user: String, password: String) {
        if (outside.value || activeId.value != radioRouter) return
        verifyDishes(ips.map { com.ispmanager.app.data.radioKey(it) }, user, password)
    }

    internal fun dishPasswordChanged(key: String) = key in dishChanged

    private fun setRun(key: String, r: DishRun) { dishRuns.value = dishRuns.value + (key to r) }

    private fun friendly(e: Throwable): String {
        val m = e.message.orEmpty()
        return when {
            m.contains("Auth", true) -> tr("Wrong username or password.")
            m.contains("timeout", true) || m.contains("refused", true) || m.contains("UnknownHost", true) ||
                m.contains("unreachable", true) || m.contains("No route", true) -> tr("Cannot reach the radio.")
            m.isBlank() -> e.javaClass.simpleName
            else -> tr(m)
        }
    }

    /** Runs [work] on each key, four at a time. Keys are dish usernames, or "sector:N" for a sector radio. */
    private fun dishJob(
        keys: List<String>,
        onSuccess:(String)->Unit={},
        firstLogin: Boolean = false,
        work: suspend (String, com.ispmanager.app.data.SshCreds, DishAccess) -> DishRun
    ) {
        if (dishBusy.value) return
        val scope=sectorData
        val generation=dishGeneration
        fun current()=scope===sectorData && generation==dishGeneration
        val verified = verifiedLan
        val lan = verified?.let { (router, network) ->
            DishLan(network, firstLogin) {
                current() && verifiedLan == verified && activeConn() == router &&
                    routeState.value == "Local network" && !outside.value &&
                    localSnmpNetwork(application) == network
            }
        }
        val targets=keys.distinct().associateWith { dishTarget(it) }
        val repeated=targets.values.mapNotNull{it?.first?.trim()?.lowercase()}.groupingBy{it}.eachCount()
        dishBusy.value = true
        targets.keys.forEach { setRun(it, DishRun(0)) }
        viewModelScope.launch {
            try {
                kotlinx.coroutines.coroutineScope {
                    targets.keys.map { k ->
                        async {
                            dishLimit.acquire()
                            try {
                                if(!current())return@async
                                setRun(k, DishRun(1))
                                val t = targets[k]?.takeIf {
                                    repeated[it.first.trim().lowercase()]==1 && dishTarget(k)==it
                                }
                                val r = if (t == null) DishRun(3, tr("No address or login for this radio."))
                                else try {
                                    val host = t.first
                                    val access = if (k.startsWith("sector:")) {
                                        DishAccess(scope.secrets)
                                    } else {
                                        if (verified == null || lan == null) throw IllegalStateException(
                                            tr("Connect to the selected router's local network to control receivers."))
                                        lan.checkRoute()
                                        if (!localDishAddress(host, verified.first)) throw IllegalArgumentException(
                                            tr("Check the receiver's private IP address."))
                                        // Registered sectors keep the explicit approval flow, even in the IP picker.
                                        if (sectors.value.any { it.host == host }) DishAccess(scope.secrets)
                                        else DishAccess(scope.secrets, lan)
                                    }
                                    work(host, t.second, access)
                                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                catch (e: Exception) { if(current())requestSshApproval(e,scope); DishRun(3, friendly(e)) }
                                if(current()){
                                    if(r.state==2)onSuccess(k)
                                    setRun(k,r)
                                }
                            } finally { dishLimit.release() }
                        }
                    }.forEach { it.await() }
                }
            } finally {
                dishBusy.value = false
            }
        }
    }

    private fun dishTarget(key: String): Pair<String, com.ispmanager.app.data.SshCreds>? {
        val c = dishCreds ?: return null
        if (key.startsWith("sector:")) {
            val sec = sectors.value.singleOrNull { it.num.toString() == key.removePrefix("sector:") } ?: return null
            val sc = sectorSecrets.get(sec.host) ?: return null
            return sec.host to sc
        }
        val radio = com.ispmanager.app.data.radioHost(key, radioPicked)?.takeIf { activeId.value == radioRouter && !outside.value }
        val host = radio ?: subscribers.value.singleOrNull { it.username == key }?.info?.dishIp?.takeIf { it.isNotBlank() } ?: return null
        val own = dishChanged[key]
        return host to (if (own != null) c.copy(password = own) else c)
    }

    /** Checks the login on every selected dish before anything is changed. */
    fun verifyDishes(users: List<String>, user: String, password: String) {
        if (dishBusy.value) return
        dishCreds = com.ispmanager.app.data.SshCreds(user.trim(), password, 22)
        dishChanged.clear()
        dishJob(users, firstLogin = true) { host, c, sec ->
            val p = com.ispmanager.app.data.DishSsh.probe(host, c, sec)
            DishRun(2, "", p.ssid, p.firmware, p.isStation)
        }
    }

    /** Read only: shows what the radio keeps for its users, to find out why a change was not applied. */
    fun inspectDishes(users: List<String>) {
        dishJob(users) { host, c, sec ->
            DishRun(2, com.ispmanager.app.data.DishSsh.inspect(host, c, sec))
        }
    }

    fun changeDishPassword(users: List<String>, newPassword: String) {
        dishCreds ?: return
        val scope=sectorData
        dishJob(users, onSuccess = { dishChanged[it]=newPassword }) { host, c, sec ->
            com.ispmanager.app.data.DishSsh.changePassword(host, c, newPassword, sec)
            scope.secrets.get(host)?.takeIf { it.user == c.user && it.port == c.port }
                ?.let { scope.secrets.put(host, it.copy(password = newPassword)) }
            if(scope===sectorData)logAct(tr("Dish password changed on %s", host), "dish.password")
            DishRun(2, tr("Password changed"))
        }
    }

    fun stageDishWireless(keys: List<String>, ssid: String, key: String) {
        dishJob(keys) { host, c, sec ->
            com.ispmanager.app.data.DishSsh.stageWireless(host, c, ssid, key, sec)
            DishRun(2, tr("Applied, not saved. Reverts by itself in 15 minutes."))
        }
    }

    fun confirmDishWireless(keys: List<String>, ssid: String) {
        dishJob(keys) { host, c, sec ->
            com.ispmanager.app.data.DishSsh.confirmWireless(host, c, ssid, sec)
            logAct(tr("Wireless settings saved on %s", host), "dish.wireless")
            DishRun(2, tr("Saved"))
        }
    }

    fun loadSecurity() = exec { a -> security.value = a.securityInfo() }

    // ---- add-ons ---------------------------------------------------------------

    /** What the router has for the add-ons now; null until the first read. */
    val addons = MutableStateFlow<AddonSnapshot?>(null)

    /** Why the last add-on request failed, shown on the screen until the next one works. */
    val addonError = MutableStateFlow<String?>(null)

    private val addonLock=kotlinx.coroutines.sync.Mutex()
    private fun addonOp(ok:String?=null,block:suspend (RouterApi)->Unit)=exec(ok){a->
        addonLock.lock()
        try { if(apiCache?.second===a)block(a) } finally { addonLock.unlock() }
    }

    fun loadAddons() = addonOp { a ->
        try {
            addons.readFor(a){a.addonSnapshot()}
            if(apiCache?.second===a)addonError.value = null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if(apiCache?.second===a)addonError.value = e.message ?: tr("Request failed")
            throw e
        }
    }

    fun addonStates(): Map<String, AddonState> = addons.value?.let { Addons.states(it) }.orEmpty()

    /** Turns an add-on on or off. The state is read again afterwards, also when the router refused part of it. */
    fun refreshAddonSettings() = addonOp(tr("Settings updated")) { api ->
        api.refreshAddonSettings()
        addons.readFor(api){api.addonSnapshot()}
        if(apiCache?.second===api)addonError.value = null
    }

    fun setAddon(id: String, on: Boolean, title: String) {
        addonOp(if (on) tr("Turned on: %s", title) else tr("Turned off: %s", title)) { a ->
            try {
                if (on) a.enableAddon(id) else {
                    val live=Addons.states(a.addonSnapshot())
                    if(apiCache?.second!==a)return@addonOp
                    a.disableAddon(id,Addons.keepLists(id,live))
                }
                if(apiCache?.second!==a)return@addonOp
                addonError.value = null
                logAct(
                    if (on) tr("Turned on add-on: %s", title) else tr("Turned off add-on: %s", title),
                    "addon.$id." + if (on) "on" else "off", true
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if(apiCache?.second===a)addonError.value = e.message ?: tr("Request failed")
                throw e
            } finally {
                try { addons.readFor(a){a.addonSnapshot()} } catch(e:kotlinx.coroutines.CancellationException){throw e} catch (_:Exception){if(apiCache?.second===a)addons.value=null}
            }
        }
    }

    /** The hotspot-sharing block on one port of the router. */
    fun setTtlBlock(iface: String, on: Boolean) {
        addonOp(if (on) tr("Hotspot sharing blocked on %s", iface) else tr("Hotspot sharing allowed again on %s", iface)) { a ->
            try {
                if (on) a.addTtlBlock(iface) else a.removeTtlBlock(iface)
                if(apiCache?.second!==a)return@addonOp
                addonError.value = null
                logAct(
                    if (on) tr("Blocked hotspot sharing on %s", iface) else tr("Allowed hotspot sharing again on %s", iface),
                    "addon.hotspot-ttl." + if (on) "on" else "off", true
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if(apiCache?.second===a)addonError.value = e.message ?: tr("Request failed")
                throw e
            } finally {
                try { addons.readFor(a){a.addonSnapshot()} } catch(e:kotlinx.coroutines.CancellationException){throw e} catch (_:Exception){if(apiCache?.second===a)addons.value=null}
            }
        }
    }

    // ---- plumbing --------------------------------------------------------------

    fun activeConn(): RouterConn? = connections.value.firstOrNull { it.id == activeId.value }

    private fun api(): RouterApi? {
        if(routeState.value !in setOf("Local network","Connected via VPN")) return null
        val c = activeConn()?.forMode(outside.value) ?: return null
        val login=session.token?:return null
        val owner=session.accountId.takeIf{it>0}?:return null
        apiCache?.let { if (it.first == c) return it.second }
        lateinit var instance: RouterApi
        instance=RouterApi(c,routeCurrent={
            apiCache?.second===instance && session.token==login && session.accountId==owner &&
                routeState.value in setOf("Local network","Connected via VPN") &&
                activeConn()?.forMode(outside.value)==c
        })
        apiCache=c to instance
        return instance
    }

    private fun exec(ok: String? = null, onDone: (() -> Unit)? = null, block: suspend (RouterApi) -> Unit) {
        val a = api()
        if (a == null) {
            message.value = tr(if(activeConn()==null) "Add a router in the router settings first." else routeState.value)
            return
        }
        viewModelScope.launch {
            runningOperations++
            loading.value = true
            try {
                operationLock.lock()
                try {
                    if(apiCache?.second!==a)return@launch
                    block(a)
                    if(apiCache?.second!==a)return@launch
                    ok?.let { message.value = it }
                    onDone?.invoke()
                } finally { operationLock.unlock() }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
                if(apiCache?.second===a) message.value = when(e){
                    is com.ispmanager.app.data.RouterUnreachable -> if(language.value==Lang.AR) "تعذر الوصول إلى الراوتر. افحص الاتصال." else "Router unreachable. Check the connection."
                    is com.ispmanager.app.data.RouterException -> if(e.code in listOf(401,403)) e.message ?: tr("Request failed") else tr("Router error %s.",e.code)
                    is java.io.IOException, is org.json.JSONException -> tr("Request failed")
                    else -> e.message?.takeIf{it.length<180 && !it.contains("Exception")} ?: tr("Request failed")
                }
            } finally {
                runningOperations--
                loading.value = runningOperations>0
            }
        }
    }

    internal fun raiseSessionLimit(selected: RouterConn) = exec { a ->
        check(activeConn() == selected && selected.useHttps && selected.username == "ispapp" &&
            a.connection() == selected.forMode(outside.value)) { tr("Settings changed. Scan again.") }
        val limit = a.raiseRestSessionLimit()
        a.ensureCurrentRoute()
        message.value = phrase("حد جلسات www-ssl المؤكد على الراوتر هو $limit",
            "Verified www-ssl session limit on the router is $limit")
    }

    private fun archiveStore() = BillingArchiveStore(application,requireNotNull(session.token),
        session.accountId.also { check(it>0) },requireNotNull(activeId.value))

    /** Import and cleanup are separate, foreground-only actions. Never run them during sync. */
    internal fun archivePayments(s:Subscriber,plan:ArchivePlan,clean:Boolean,onSuccess:()->Unit) =
        exec(if(clean) phrase("تم التحقق وتنظيف التعليق","Comment cleaned and verified")
             else phrase("تم حفظ السجل والتحقق منه","History saved and verified"),onSuccess) { a ->
            val archive = archiveStore()
            val router = requireNotNull(activeId.value)
            val day = LocalDate.now()
            check(plan == s.serverPlan(salesStore.confirmedLedger().associateBy{it.id}))
            requireSubscriberSnapshot(a,s)
            val target = archive.target(a)
            val client=paymentClient(a,target)
            val expected=plan.expectedBook(s)
            if(!clean && s.paymentBook!=expected)client.save(s,requireNotNull(plan.book))
            check(client.read(listOf(s))[expected.subject]==expected)
            val saved=expected.archive()
            if(!clean) {
                // Keep the verified revision available even if the user closes without cleaning.
                loadLock.withLock {
                    a.ensureCurrentRoute()
                    subscribers.value=subscribers.value.map {
                        if(it.id==s.id && it.username==s.username && it.rawComment==s.rawComment) expected.attach(it) else it
                    }
                }
                return@exec
            }
            archive.backup(plan)
            check(apiCache?.second===a && activeId.value==router && LocalDate.now().year==day.year)
            check(target==archive.target(a))
            requireSubscriberSnapshot(a,s)
            val row = a.billingSecret(s.id,s.username)
            val updated=plan.checkedComment(row.optString("comment"),saved)
            check(apiCache?.second===a && activeId.value==router)
            if(updated!=s.rawComment)a.patchSecret(s.id,mapOf("comment" to updated))
            check(a.billingSecret(s.id,s.username).optString("comment")==updated) {
                phrase("لم يتأكد تعديل التعليق. حدّث المشترك قبل المتابعة.","Comment change unconfirmed. Refresh before continuing.")
            }
            if(apiCache?.second!==a)return@exec
            offerUndo(phrase("أرشفة الدفعات","Payment archive"),listOf(s),mapOf("comment" to updated))
            load(a)
        }

    internal val archiveBatch = MutableStateFlow<ArchiveBatch?>(null)
    internal val archiveStopRequested = MutableStateFlow(false)
    private var archiveRoute: RouterApi? = null
    private var verifiedTarget: BillingArchiveStore.Target? = null

    internal fun prepareArchiveBatch(selected: List<Subscriber>?) {
        if (loading.value || archiveBatch.value != null || selected?.isEmpty() == true) return
        exec { a ->
            load(a)
            a.ensureCurrentRoute()
            val all = subscribers.value
            val names = all.associate { it.id to it.username }
            check(all.isNotEmpty() && selected.orEmpty().all { names[it.id] == it.username }) {
                tr("Settings changed. Scan again.")
            }
            val year = LocalDate.now().year
            val pending = salesStore.pendingPayment()?.subscriberId
            val preview = withContext(Dispatchers.Default) {
                previewArchive(all, selected?.map { it.id }?.toSet(), year, pending, salesStore.confirmedLedger().associateBy{it.id})
            }
            a.ensureCurrentRoute()
            archiveRoute = a
            verifiedTarget = null
            archiveStopRequested.value = false
            archiveBatch.value = preview
        }
    }

    internal fun stopArchiveBatch() {
        if (archiveBatch.value?.running == true) archiveStopRequested.value = true
    }

    internal fun closeArchiveBatch() {
        val batch = archiveBatch.value ?: return
        if (batch.running) return
        archiveBatch.value = null
        val cleaned = batch.rows.filter { it.status == ArchiveStatus.Cleaned }
        if (cleaned.isNotEmpty() && archiveRoute === apiCache?.second && archiveRoute != null) {
            val label = phrase("تنظيف تعليقات الدفعات", "Payment comment cleanup")
            undo.value = UndoAction(label, snap(cleaned.map { it.subscriber }),
                changes = cleaned.associate { it.subscriber.id to mapOf("comment" to requireNotNull(it.plan).cleaned) })
            message.value = label + " · " + cleaned.size
        }
        archiveRoute = null
        verifiedTarget = null
    }

    internal fun startArchivePass(preview: ArchiveBatch, clean: Boolean) {
        if (loading.value || archiveBatch.value !== preview || preview.running || preview.stopped ||
            preview.cleaning || clean != (preview.total > 0)) return
        val count = preview.count(if (clean) ArchiveStatus.Verified else ArchiveStatus.Ready)
        if (count == 0) return
        if (api() !== archiveRoute || LocalDate.now().year != preview.year) {
            archiveBatch.value = preview.copy(stopped = true)
            return
        }
        exec { a ->
            if (archiveBatch.value !== preview || archiveRoute !== a) return@exec
            val ledger = salesStore
            val archive = archiveStore()
            val rows = preview.rows.toMutableList()
            var processed = 0
            var complete = false
            archiveStopRequested.value = false
            fun publish(running: Boolean) {
                if (archiveRoute === a) archiveBatch.value = ArchiveBatch(
                    preview.year, rows.toList(), running, clean, processed, count, !running && !complete)
            }
            fun current() {
                a.ensureCurrentRoute()
                check(archiveRoute === a && salesStore === ledger && LocalDate.now().year == preview.year)
            }
            publish(true)
            try {
                current()
                val target = archive.target(a)
                current()
                if (clean) check(verifiedTarget == target) else verifiedTarget = target
                val client=paymentClient(a,target)
                val bySubject=rows.filter{it.plan!=null}.associateBy{requireNotNull(it.plan).record.subject}
                val io = object : ArchiveBatchIO {
                    override suspend fun checkLive(s: Subscriber) {
                        current()
                        guardPendingSubscriber(ledger, s.id)
                        val live = a.billingSecret(s.id, s.username)
                        check(live.optString("comment") == s.rawComment && live.optString("profile") == s.profile &&
                            com.ispmanager.app.data.routerBoolean(live.optString("disabled")) == s.disabled)
                    }
                    override suspend fun save(record: BillingArchive) {
                        current()
                        val row=bySubject.getValue(record.subject)
                        val plan=requireNotNull(row.plan)
                        if(plan.expectedBook(row.subscriber)!=row.subscriber.paymentBook)
                            client.save(row.subscriber,requireNotNull(plan.book))
                    }
                    override suspend fun readBack(records: List<BillingArchive>): Map<String, BillingArchive> {
                        current()
                        if (clean) check(archive.target(a) == target)
                        current()
                        val selected=records.map{bySubject.getValue(it.subject)}
                        val saved=client.read(selected.map{it.subscriber})
                        return selected.mapNotNull{row->
                            val plan=requireNotNull(row.plan)
                            val actual=saved[plan.record.subject]
                            if(actual!=null && actual==plan.expectedBook(row.subscriber)) plan.record.ref to actual.archive() else null
                        }.toMap()
                    }
                    override suspend fun backup(plan: ArchivePlan) {
                        current()
                        archive.backup(plan)
                    }
                    override suspend fun writeAndConfirm(s: Subscriber, comment: String) {
                        current()
                        guardPendingSubscriber(ledger, s.id)
                        if(comment!=s.rawComment)a.patchSecret(s.id, mapOf("comment" to comment))
                        check(a.billingSecret(s.id, s.username).optString("comment") == comment)
                    }
                }
                complete = runArchivePass(preview, clean, io,
                    stop = { current(); archiveStopRequested.value }) { index, status ->
                    rows[index] = rows[index].copy(status = status)
                    processed++
                    publish(true)
                }
                if (rows.any { it.status in setOf(ArchiveStatus.Cleaned,ArchiveStatus.Unconfirmed,ArchiveStatus.Verified,ArchiveStatus.NoRoom) }) {
                    current()
                    load(a)
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
              catch (_: Exception) { complete = false }
              finally { publish(false) }
        }
    }

    private suspend fun load(a: RouterApi) {
        loadLock.lock()
        try {
            if (apiCache?.second === a) loadSnapshot(a)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (apiCache?.second === a) {
                subscriberReadIssue.value = if (e is com.ispmanager.app.data.RouterUnreachable &&
                    e.cause !is javax.net.ssl.SSLException) SubscriberReadIssue.Network else SubscriberReadIssue.Other
            }
            throw e
        } finally { loadLock.unlock() }
    }

    private suspend fun loadSnapshot(a: RouterApi) {
        val widgetScope=application.accountFile("widget_v2")
        val extras = a.readRouterSnapshot(
            loadArchives = { refs ->
                val store = archiveStore()
                withContext(Dispatchers.IO) { store.load(a, refs) }
            },
            publish = { packages, rows ->
                profiles.value = packages
                val joined=loadServerPayments(a,rows)
                a.ensureCurrentRoute()
                if(apiCache?.second===a)subscribers.value=joined
                lastRefresh.value = System.currentTimeMillis()
                subscriberReadIssue.value = null
            }
        )
        if (apiCache?.second !== a) return
        val watches = extras.watches
        val downNow = if (watches != null) {
            val (sec, dish) = watches
            sectors.value = sec.sortedBy { it.num }
            dishes.value = dish
            netwatchKnown.value = true
            sec.count { it.isDown }.takeIf { sec.all { it.isUp || it.isDown || it.status.equals("disabled", true) } }
        } else {
            // Keep inventory without reporting stale reachability as a current measurement.
            netwatchKnown.value = false
            sectors.value = sectors.value.map { it.copy(status = "unknown") }
            dishes.value = dishes.value.map { it.copy(status = "unknown") }
            null
        }
        extras.queues?.let { freeQueues.value = it }
        events.value = eventLog.all()
        activeConn()?.let { c ->
            runCatching{StatusWidget.publish(application,c.id,subscribers.value.count{it.online},subscribers.value.size,
                subscribers.value.count{!it.disabled && !it.online},downNow,wanCurrent.value?.takeIf{android.os.SystemClock.elapsedRealtime()-wanSampleAt in 0L..10000L},
                scope=widgetScope,current={apiCache?.second===a})}
        }
    }

    fun refresh() = exec { a -> refreshOnce(a) }
    private suspend fun refreshOnce(a:RouterApi) {
        if(refreshing===a) return
        refreshing=a
        try { load(a) } finally { if(refreshing===a) refreshing=null }
    }

    /** Refresh without the loading bar, used by the dashboard timer. */
    suspend fun refreshQuiet() {
        val a = api() ?: return
        try { refreshOnce(a) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { /* the next visible tick tries again */ }
    }

    // ---- subscribers -------------------------------------------------------

    private suspend fun newSubscriber(a:RouterApi,client:PaymentClient,user:String,password:String,
                                      profile:String,info:PayInfo,disabled:Boolean) {
        val raw=withBillingIdentity(com.ispmanager.app.data.checkedSubscriberComment(info.copy(months=emptyMap())))
        val record=Subscriber("",user,profile,disabled,raw,info,false,"","")
        // Initial status has no receipt. A failed router create cannot attach it to a reused name.
        if(info.months.isNotEmpty())client.save(record,record.initialBook(emptyMap()))
        a.ensureCurrentRoute()
        a.addSecret(user,password,profile,raw,disabled)
    }

    fun addSubscriber(f: SubForm, onDone: () -> Unit) = exec(tr("Subscriber added"), onDone) { a ->
        require(f.fee.isBlank() || usdPrice(f.fee)!=null){"Invalid fee"}
        require(com.ispmanager.app.data.validBillingInput(f.discount)){"Invalid discount"}
        require(f.day.isBlank() || f.day.toIntOrNull()?.let{it in 1..31}==true){"Invalid payment day"}
        check(a.listSecrets().none{it.optString("name")==f.username.trim()}){phrase("اسم المشترك موجود مسبقاً.","Subscriber username already exists.")}
        newSubscriber(a,paymentClient(a),f.username.trim(),f.password,f.profile,f.toInfo(null),!f.enabled)
        logAct(tr("%s: added", f.name.ifBlank { f.username }), "sub.add")
        syncDish(a, f.username.trim(), null, f.dishIp.trim())
        load(a)
    }

    fun updateSubscriber(s: Subscriber, f: SubForm, onDone: () -> Unit) = exec(tr("Saved"), onDone) { a ->
        requireSubscriberSnapshot(a,s)
        val oldInfo = CommentCodec.parse(s.rawComment)
        require(f.fee.isBlank() || usdPrice(f.fee)!=null || (oldInfo.fee != null &&
            f.fee == com.ispmanager.app.data.priced(oldInfo.fee,oldInfo.currency))){"Invalid fee"}
        require(com.ispmanager.app.data.validBillingInput(f.discount)){"Invalid discount"}
        require(f.day.isBlank() || f.day.toIntOrNull()?.let{it in 1..31}==true){"Invalid payment day"}
        if(f.username.trim()!=s.username && billingIdentity(s.rawComment)==null)check(!s.historyMissing && s.paymentBook==null && !salesStore.hasLegacyPayments(s.username)){
            phrase("لا يمكن تغيير اسم دخول مشترك له تحصيلات قديمة مرتبطة باسمه دون مراجعة دفتر التحصيل.","Cannot rename a subscriber with legacy username-linked sales without reviewing the ledger.")
        }
        if(f.username.trim()!=s.username)check(a.listSecrets().none{it.optString("name")==f.username.trim()}){phrase("اسم المشترك موجود مسبقاً.","Subscriber username already exists.")}
        val fields = mutableMapOf(
            "name" to f.username.trim(),
            "profile" to f.profile,
            "comment" to subscriberEditComment(s.rawComment,f.toInfo(CommentCodec.parse(s.rawComment))),
            "disabled" to (!f.enabled).toString()
        )
        if (f.password.isNotBlank()) fields["password"] = f.password
        a.patchSecret(s.id, fields)
        val changed = f.profile != s.profile || !f.enabled ||
            f.username.trim() != s.username || f.password.isNotBlank()
        if (s.online && changed) a.kick(s.username)
        syncDish(a, f.username.trim(), s.username, f.dishIp.trim())
        load(a)
    }

    /** Links a dish seen on a sector radio to a subscriber: saves its address and the sector, and starts watching it. */
    fun linkDish(s: Subscriber, st: com.ispmanager.app.data.Station, sectorNum: Int) = exec(tr("Dish linked to %s", s.label)) { a ->
        logAct(tr("%s: dish %s linked to sector %s", s.label, st.mac, sectorNum), "sub.dish_link")
        // The MAC is the key. The address is saved too when the radio shows one, so the router can watch the dish.
        requireSubscriberSnapshot(a,s)
        val info = CommentCodec.parse(s.rawComment).copy(
            dishMac = CommentCodec.normalizeMac(st.mac),
            dishIp = if (st.ip.isNotBlank()) st.ip else s.info.dishIp,
            sector = sectorNum
        )
        a.patchSecret(s.id, mapOf("comment" to subscriberEditComment(s.rawComment,info)))
        if (info.dishIp.isNotBlank()) syncDish(a, s.username, s.username, info.dishIp)
        load(a)
    }

    // ---- hotspot: status, bypass list, DHCP guard -----------------------------------------------
    val hotspotInfo = MutableStateFlow<com.ispmanager.app.data.HotspotInfo?>(null)
    val bindings = MutableStateFlow<List<com.ispmanager.app.data.Binding>>(emptyList())
    val dhcpGuards = MutableStateFlow<List<com.ispmanager.app.data.DhcpGuard>>(emptyList())
    val rogueNow = MutableStateFlow<List<com.ispmanager.app.data.RogueDhcp>>(emptyList())
    val bridgeNames = MutableStateFlow<List<String>>(emptyList())

    private suspend fun <T> MutableStateFlow<T>.readFor(a:RouterApi, read:suspend ()->T) {
        routerRead({apiCache?.second===a},read){value=it}
    }

    fun loadHotspot() = exec { a ->
        hotspotInfo.readFor(a){ a.hotspotInfo() }
        monitorInstalled.readFor(a){ try { a.monitorInstalled() } catch(e:kotlinx.coroutines.CancellationException){throw e} catch (e: Exception) { null } }
    }

    // ---- hotspot: page templates (login/status/logout skins) -----------------------------
    private val hotspotTemplateStore = com.ispmanager.app.data.HotspotTemplateStore(app)
    val hotspotTemplate = MutableStateFlow(hotspotTemplateStore.load())
    private fun scopedHotspotBackupId()=runCatching{activeConn()?.let{hotspotTemplateStore.backupFor(it)?.id}}.getOrNull()
    val hotspotLastBackupId = MutableStateFlow(scopedHotspotBackupId())

    /** Saves the account's hotspot template choice on the phone only; no router call. */
    fun saveHotspotTemplateLocally(data: com.ispmanager.app.data.HotspotTemplateData) {
        hotspotTemplateStore.save(data)
        hotspotTemplate.value = data
    }

    private suspend fun verifiedHotspotDirectory(a:RouterApi):String =
        a.hotspotHtmlDirectory() ?: error(phrase("تعذر تحديد مجلد الهوتسبوت بدقة؛ لم تُغيّر الملفات.","Hotspot directory could not be confirmed; no files were changed."))

    /** Publish only after the directory and recovery copies are confirmed. */
    fun pushHotspotTemplate(data: com.ispmanager.app.data.HotspotTemplateData, onDone: (Result<Unit>) -> Unit) {
        val conn = activeConn()
        val a = api()
        if (conn == null || a == null) {
            onDone(Result.failure(IllegalStateException(tr("Add a router in the router settings first."))))
            return
        }
        saveHotspotTemplateLocally(data)
        val skin = com.ispmanager.app.data.HOTSPOT_SKINS.firstOrNull { it.id == data.skinId }
            ?: com.ispmanager.app.data.HOTSPOT_SKINS.first()
        val pages = mapOf(
            "login.html" to com.ispmanager.app.data.buildLoginPage(skin, data),
            "status.html" to com.ispmanager.app.data.buildStatusPage(skin, data),
            "logout.html" to com.ispmanager.app.data.buildLogoutPage(skin, data)
        )
        val trustScope=sectorData
        viewModelScope.launch {
            runningOperations++
            loading.value = true
            try {
                operationLock.lock()
                try {
                    check(apiCache?.second===a && sectorData===trustScope)
                    val directory=verifiedHotspotDirectory(a)
                    com.ispmanager.app.data.HotspotPush.pushHotspotPages(
                        a,conn,directory,pages,com.ispmanager.app.data.SshCreds(conn.username,conn.password,22),trustScope.secrets
                    ){ backup->
                        check(apiCache?.second===a && sectorData===trustScope){"Router changed"}
                        hotspotTemplateStore.saveBackup(conn,backup)
                        hotspotLastBackupId.value=backup?.id
                    }
                    check(apiCache?.second===a && sectorData===trustScope)
                    logAct(tr("Hotspot pages pushed to the router"),"hotspot.pages_push",true,a)
                    onDone(Result.success(Unit))
                } finally {operationLock.unlock()}
            } catch(e:kotlinx.coroutines.CancellationException){throw e} catch (e: Exception) {
                requestSshApproval(e,trustScope)
                onDone(Result.failure(e))
            } finally {
                runningOperations--
                loading.value = runningOperations>0
            }
        }
    }

    /** Restores the hotspot pages from the last push's on-router backup (see [hotspotLastBackupId]). */
    fun restoreLastHotspotPush(onDone: (Result<Unit>) -> Unit) {
        val conn = activeConn()
        val a = api()
        if (conn == null || a == null) {
            onDone(Result.failure(IllegalStateException(tr("Add a router in the router settings first."))))
            return
        }
        val backup=runCatching{hotspotTemplateStore.backupFor(conn)}.getOrNull()
        if (backup == null) {
            onDone(Result.failure(IllegalStateException(tr("No backup from this app is known yet."))))
            return
        }
        val trustScope=sectorData
        viewModelScope.launch {
            runningOperations++
            loading.value = true
            try {
                operationLock.lock()
                try {
                    check(apiCache?.second===a && sectorData===trustScope)
                    com.ispmanager.app.data.HotspotPush.restoreHotspotPages(
                        a,conn,backup,com.ispmanager.app.data.SshCreds(conn.username,conn.password,22),trustScope.secrets
                    )
                    check(apiCache?.second===a && sectorData===trustScope)
                    logAct(tr("Hotspot pages restored"),"hotspot.pages_restore",true,a)
                    onDone(Result.success(Unit))
                } finally {operationLock.unlock()}
            } catch(e:kotlinx.coroutines.CancellationException){throw e} catch (e: Exception) {
                requestSshApproval(e,trustScope)
                onDone(Result.failure(e))
            } finally {
                runningOperations--
                loading.value = runningOperations>0
            }
        }
    }

    val monitorInstalled = MutableStateFlow<Boolean?>(null)
    val hotspotTest = MutableStateFlow<List<String>?>(null)
    val cards = MutableStateFlow<List<com.ispmanager.app.data.HotspotCard>>(emptyList())
    val cardProgress = MutableStateFlow<Pair<Int, Int>?>(null)

    fun saveHsProfile(existingId: String?, name: String, rate: String, shared: String, onDone: () -> Unit = {}) =
        exec(tr("Saved"), onDone) { a ->
            a.saveHotspotProfile(existingId, name.trim(), rate.trim(), shared.trim())
            logAct(tr("Hotspot package saved: %s", name), "hotspot.package_save", true,a)
            hotspotInfo.readFor(a){ a.hotspotInfo() }
        }

    fun deleteHsProfile(p: com.ispmanager.app.data.HotspotProfile) = exec(tr("Removed")) { a ->
        a.deleteHotspotProfile(p.id)
        logAct(tr("Hotspot package removed: %s", p.name), "hotspot.package_remove", true,a)
        hotspotInfo.readFor(a){ a.hotspotInfo() }
    }

    fun setLoginScript(p: com.ispmanager.app.data.HotspotProfile, on: Boolean) =
        exec(if (on) tr("Card script installed on %s", p.name) else tr("Card script removed from %s", p.name)) { a ->
            if (on) a.installLoginScript(p) else a.removeLoginScript(p)
            logAct(if (on) tr("Card script installed on %s", p.name) else tr("Card script removed from %s", p.name), "hotspot.card_script", true,a)
            hotspotInfo.readFor(a){ a.hotspotInfo() }
        }

    /** One step: the first-login script on every package that lacks it, and the monitor that ends expired cards. */
    fun activateValidity() = exec(tr("Validity activated")) { a ->
        routerBatch(a.listHotspotProfiles().filter { !it.hasOurScript },{apiCache?.second===a},{a.installLoginScript(it)})
        if(apiCache?.second!==a)return@exec
        a.installMonitor()
        logAct(tr("Validity activated"), "hotspot.validity", true,a)
        monitorInstalled.readFor(a){ a.monitorInstalled() }
        hotspotInfo.readFor(a){ a.hotspotInfo() }
    }

    fun setExpiryMonitor(on: Boolean) = exec(if (on) tr("Expiry monitor installed") else tr("Expiry monitor removed")) { a ->
        if (on) a.installMonitor() else a.removeMonitor()
        logAct(if (on) tr("Expiry monitor installed") else tr("Expiry monitor removed"), "hotspot.monitor", true,a)
        monitorInstalled.readFor(a){ a.monitorInstalled() }
    }

    fun runHotspotTest() {
        hotspotTest.value = null
        exec { a -> hotspotTest.readFor(a){ a.runSelfTest() } }
    }

    /** Writes every card that has been used into the sales ledger (once per card). */
    private val cardStore = com.ispmanager.app.data.CardTemplate(app)

    /** The currency text of the last card price typed, for the sales figures. */
    fun hotspotUnit(): String = cardStore.unit()

    private fun recordCardSales(list: List<com.ispmanager.app.data.HotspotCard>) {
        val ledger=salesStore
        try {
            sales.value=ledger.recordCards(list)
        } catch(e:Exception) {
            sales.value=ledger.all()
            message.value=phrase("بعض مبيعات البطاقات تحتاج مراجعة، ولم تُسجّل مبيعات غير مؤكدة.","Some card sales need review; uncertain sales were not recorded.")
        } finally {updateBillingState(ledger)}
    }

    private fun archiveCard(ledger:SalesStore,card:com.ispmanager.app.data.HotspotCard) {
        try { val entries=ledger.recordCards(listOf(card)); if(ledger===salesStore)sales.value=entries }
        finally {updateBillingState(ledger)}
    }

    internal suspend fun manageHotspotRow(a:RouterApi,row:com.ispmanager.app.data.HsEntry,session:Boolean,action:String,input:String):com.ispmanager.app.data.HotspotCard? {
        operationLock.lock()
        try {
            check(apiCache?.second===a){"Router changed; refresh the list"}
            val ledger=salesStore
            val result=a.manageHs(row,session,action,input){c->
                check(apiCache?.second===a && ledger===salesStore){"Router changed"}
                archiveCard(ledger,c)
            }
            check(apiCache?.second===a && ledger===salesStore){"Router changed"}
            return result
        } finally {operationLock.unlock()}
    }

    /** Broadband: the sale is the day the month is marked paid. Marking it unpaid again takes it back out. */

    /** No retry of a write: persist intent, send once, then read back exact subscriber identity and comment. */
    private suspend fun paymentClient(a:RouterApi, known:BillingArchiveStore.Target?=null):PaymentClient {
        val token=requireNotNull(session.token)
        val ledger=salesStore
        val target=known ?: archiveStore().target(a)
        return PaymentClient(token,target) {
            a.ensureCurrentRoute()
            check(ledger===salesStore && session.token==token && apiCache?.second===a)
        }
    }

    private suspend fun commitBook(a:RouterApi,s:Subscriber,next:PaymentBook,client:PaymentClient):PaymentBook =
        loadLock.withLock {
            val ledger=salesStore
            check(ledger.pendingPayment()==null)
            val saved=try {client.save(s,next)}
                catch(e:kotlinx.coroutines.CancellationException){throw e}
                catch(e:Exception){
                    if(apiCache?.second===a)subscribers.value=subscribers.value.map{
                        if(it.id==s.id)it.copy(billingUnavailable=true) else it
                    }
                    throw BillingUnconfirmed(e.message ?: "تعذّر تأكيد الحفظ. حدّث الدفعات.")
                }
            val updated=saved.attach(s)
            subscribers.value=subscribers.value.map{ if(it.id==s.id && it.username==s.username) {
                if(it.rawComment==s.rawComment)saved.attach(it) else it.copy(billingUnavailable=true)
            } else it }
            try {
                val entries=withContext(Dispatchers.IO){ledger.projectBooks(listOf(updated))}
                if(ledger===salesStore)sales.value=entries
            } catch(e:kotlinx.coroutines.CancellationException){throw e}
              catch(_:Exception){throw BillingUnconfirmed("حُفظت على الخادم. تعذّر تحديث النسخة المحلية، حدّث البيانات.")}
            finally { updateBillingState(ledger) }
            saved
        }

    private suspend fun loadServerPayments(a:RouterApi,rows:List<Subscriber>):List<Subscriber> {
        if(rows.isEmpty())return rows
        val ledger=salesStore
        val blocked=rows.map{it.copy(billingUnavailable=true)}
        // Publish names/online status without any inferred balances while the server is loading.
        if(subscribers.value.isEmpty())subscribers.value=blocked
        return try {
            val client=paymentClient(a)
            val grouped=rows.groupBy { runCatching { paymentSubject(it.rawComment,it.username) }.getOrNull() }
            val unique=grouped.filter { it.key!=null && it.value.size==1 }.values.map{it.single()}
            val remote=client.read(unique)
            val known=ledger.serverSubjects()
            val merged=withContext(Dispatchers.Default){
                rows.map { row->
                    runCatching {
                        val key=paymentSubject(row.rawComment,row.username)
                        val book=remote.getValue(key)
                        validateBillingHistory(row.rawComment)
                        if(book!=null)book.attach(row) else {
                            check(key !in known)
                            row
                        }
                    }.getOrElse { row.copy(billingUnavailable=true) }
                }
            }
            a.ensureCurrentRoute()
            val entries=withContext(Dispatchers.IO){ledger.projectBooks(merged)}
            a.ensureCurrentRoute()
            if(ledger===salesStore)sales.value=entries
            merged
        } catch(e:kotlinx.coroutines.CancellationException){throw e}
          catch(_:Exception){blocked}
          finally {updateBillingState(ledger)}
    }

    /** Read-only router review. A confirmed after-state finalizes the ledger; exact before-state clears intent only. */
    fun reviewPendingPayment()=exec { a ->
        val ledger=salesStore
        val pending=ledger.pendingPayment() ?: return@exec
        val live=a.billingSecret(pending.subscriberId,pending.username).optString("comment")
        when(paymentResolution(pending,live)){
            PaymentResolution.APPLIED->{
                val entries=ledger.finishPayment(pending,live)
                if(ledger===salesStore)sales.value=entries
                if(apiCache?.second===a)message.value=phrase("تم تأكيد الدفعة ومطابقة دفتر التحصيل.","Payment confirmed and ledger reconciled.")
            }
            PaymentResolution.NOT_APPLIED->{
                ledger.cancelPayment(pending,live)
                if(apiCache?.second===a)message.value=phrase("حالة المشترك الأصلية لم تتغير؛ أُلغي الطلب المعلق دون تسجيل دفعة.","Original subscriber state unchanged; pending request cleared without recording a sale.")
            }
            PaymentResolution.CONFLICT->throw BillingUnconfirmed(phrase(
                "تغير سجل المشترك ولا يمكن حسم الدفعة تلقائياً. احتفظ بالسجل المعلق وراجع الراوتر.",
                "Subscriber record changed; payment cannot be resolved automatically. Pending record retained."))
        }
        updateBillingState(ledger)
        load(a)
    }

    private suspend fun applyPayment(a:RouterApi,ledger:SalesStore,s:Subscriber,
        year:Int,month:Int,paid:Boolean, prices:Map<String,Profile>, client:PaymentClient, input:CollectionInput?=null):Pair<Subscriber,PaymentBefore>? {
        check(ledger.pendingPayment()==null){phrase("راجع الدفعة المعلقة في المبيعات أولاً.","Review the pending payment in Sales first.")}
        val row=a.billingSecret(s.id,s.username)
        val raw=row.optString("comment")
        validateBillingHistory(raw)
        val profile=row.optString("profile")
        check(!s.historyMissing && raw==s.rawComment) {
            phrase("حدّث بيانات المشترك وتأكد من تحميل أرشيف الدفع.","Refresh the subscriber and load the payment archive.")
        }
        val info=prices[profile]?.let{s.info.copy(fee=it.price,currency=it.currency)}
            ?: CommentCodec.parse(raw).copy(months=s.info.months,billingFrom=s.info.billingFrom)
        if(info.isPaid(year,month)==paid)return null
        check(profile==s.profile && row.optBoolean("disabled")==s.disabled) {
            phrase("تغير سجل المشترك؛ حدّث البيانات قبل الدفع.","Subscriber record changed; refresh before payment.")
        }
        val current=s.copy(info=info)
        val before=s.bookForWrite(ledger.confirmedLedger().associateBy{it.id})
        val period=java.time.YearMonth.of(year,month).toString()
        val partial=before.partial(year,month)
        val key=broadbandKey(raw,s.username,year,month)
        val previous=before.receipts[period]
        check(if(partial==null) !paid || previous==null else paid && previous!=null &&
            previous.amount==partial.credited && previous.parts.isNotEmpty()) {
            phrase("رحّل تفاصيل القسط من الهاتف الذي سجّله أولًا.","Import this installment from the original phone first.")
        }
        val amount = partial?.due ?: info.net
        check(!paid || amount!=null) { phrase("لا يوجد سعر اشتراك صالح.","No valid subscription price.") }
        check(!paid || (info.net == s.info.net && info.currency == s.info.currency &&
            (input == null || input.exchange == exchange.value))) {
            phrase("تغيّر السعر أو سعر الصرف. أعد فتح الدفع.","Price or exchange rate changed. Reopen payment.")
        }
        val next = when {
            !paid -> null
            partial != null || info.currency == "$" -> {
                val due = checkNotNull(amount)
                val remaining = partial?.remaining ?: due
                val tender = input ?: CollectionInput(remaining,remaining,"$",exchange.value)
                dollarCollection(previous,key,s.username,due,tender)
            }
            else -> {
                check(input == null)
                SaleEntry(key,LocalDate.now().toString(),SaleEntry.BROADBAND,checkNotNull(amount),s.username,info.currency)
            }
        }
        val open = if(next!=null && amount!=null && next.amount < amount) PartialMonth(amount,next.amount) else null
        val nextBook=before.change(info,year,month,paid,open,next,LocalDate.now())
        val saved=commitBook(a,current,nextBook,client)
        return current to PaymentBefore(before,saved,paid && open==null)
    }

    private suspend fun billingPrices(a:RouterApi)=a.listProfiles().mapNotNull { p -> p.price?.let { p.name to p } }.toMap()

    private suspend fun refreshCards(a:RouterApi) {
        val list=a.listCards()
        if(apiCache?.second!==a)return
        cards.value=list
        recordCardSales(list)
    }
    fun loadCards() = exec { a -> refreshCards(a) }
    fun refreshSales(only:String?) = exec { a->
        if(only!=SaleEntry.HOTSPOT)load(a)
        if(only!=SaleEntry.BROADBAND)refreshCards(a)
    }

    fun deleteCards(list: List<com.ispmanager.app.data.HotspotCard>) = exec(tr("Removed")) { a ->
        val ledger=salesStore
        routerBatch(list,{apiCache?.second===a && ledger===salesStore},{card->
            a.deleteVerifiedCard(card){current->
                check(apiCache?.second===a && ledger===salesStore)
                archiveCard(ledger,current)
            }
        })
        if(apiCache?.second!==a)return@exec
        logAct(tr("%s hotspot cards removed", list.size), "hotspot.cards_remove")
        refreshCards(a)
    }

    /** Keep credentials and batch intent encrypted and scoped to the active router/account. */
    val cardDraftIssue=MutableStateFlow(false)
    private val cardDraftAccount=application.accountFile("card_draft_v1")
    private fun draftStore():CardDraftStore {
        check(application.accountFile("card_draft_v1")==cardDraftAccount){"Account changed"}
        return CardDraftStore(application,requireNotNull(activeId.value))
    }
    private fun storedCardDraft():CardDraft? {
        if(activeId.value==null)return null
        return try { draftStore().read() }
        catch(_:Exception){cardDraftIssue.value=true;null}
    }
    val cardDraft = MutableStateFlow(storedCardDraft())

    fun discardCardDraft():Boolean {
        if(sendingDraft!=null)return false
        return try {
            draftStore().clear()
            cardDraft.value=null
            cardDraftIssue.value=false
            true
        } catch(_:Exception){
            cardDraftIssue.value=true
            message.value=phrase("تعذر حذف المسودة المحلية.","Could not clear the local draft.")
            false
        }
    }

    /** Work out the names and passwords locally; save intent before any router write. */
    fun draftCards(spec: CardSpec): String? {
        if (spec.price.isNotBlank() && usdPrice(spec.price)==null) return phrase("أدخل السعر بالدولار.","Enter the price in USD.")
        if(cardDraft.value!=null || cardDraftIssue.value)return phrase("استأنف المسودة السابقة أو تجاهلها أولاً.","Resume or discard the previous draft first.")
        val router=activeConn() ?: return tr("Add a router in the router settings first.")
        try { validateCardSpec(spec) } catch(e:Exception){return e.message ?: tr("Request failed")}
        val batch = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))+"-"+java.util.UUID.randomUUID().toString().take(12)
        val rnd = java.security.SecureRandom()
        fun pick(len: Int, chars: String) = buildString { repeat(len) { append(chars[rnd.nextInt(chars.length)]) } }
        val seen = HashSet<String>()
        val codes = ArrayList<Pair<String, String>>()
        for (n in 0 until spec.count) {
            var name: String
            var guard = 0
            do { name = spec.prefix + pick(spec.nameLen, spec.nameChars()); guard++ } while (name in seen && guard < 50)
            if (name in seen) return tr("Not enough different codes with this length. Use a longer code.")
            seen += name
            val pass = when (spec.passMode) { 0 -> name; 1 -> pick(spec.passLen, spec.passChars()); else -> "" }
            codes += name to pass
        }
        val draft=CardDraft(spec,batch,codes,com.ispmanager.app.data.widgetBinding(router))
        try { draftStore().save(draft) }
        catch(_:Exception){
            cardDraftIssue.value=true
            return phrase("تعذر حفظ المسودة المشفرة؛ لم تُرسل أي بطاقة.","Encrypted draft could not be saved; no cards were sent.")
        }
        cardDraft.value=draft
        return null
    }

    private var sendingDraft:CardDraft?=null
    fun sendCardDraft(onDone: () -> Unit) {
        val d=cardDraft.value ?: return
        if(sendingDraft!=null || cardDraftIssue.value)return
        exec(null, { onDone() }) { a ->
            check(cardDraft.value===d && sendingDraft==null){"Draft changed"}
            val router=activeConn() ?: error("Router not selected")
            check(d.routerKey==com.ispmanager.app.data.widgetBinding(router)) {
                phrase("تغيّرت بيانات الراوتر؛ راجع المسودة قبل تجاهلها.","Router settings changed; review the draft before discarding it.")
            }
            val journal=draftStore()
            check(journal.read()==d){"Saved draft changed"}
            sendingDraft=d
            val spec=d.spec
            fun current()=apiCache?.second===a && cardDraft.value===d && sendingDraft===d
            val expected=com.ispmanager.app.data.CardExpectation(d.batch,spec.profile,spec.validity(),spec.price,spec.limitUptime(),spec.limitBytes())
            try {
                a.requireCardProfile(spec.profile)
                val taken=a.hotspotUserNames()
                val live=if(d.codes.any{it.first in taken})a.listCards() else emptyList()
                val pending=com.ispmanager.app.data.remainingDraftCodes(d.codes,taken,live,d.batch,spec.profile,expected)
                    ?: error(phrase("تعارضت إحدى البطاقات مع المسودة؛ راجع البيانات قبل المتابعة.","A router card conflicts with the draft; review before continuing."))
                check(current()){"Router changed"}
                val existing=d.codes.size-pending.size
                cardProgress.value=existing to d.codes.size
                routerBatch(pending,::current,{(name,pass)->a.addConfirmedCard(name,pass,expected)}){count->
                    if(current())cardProgress.value=(existing+count) to d.codes.size
                }
                check(current()){"Router changed"}
                val confirmed=a.listCards()
                check(current()){"Router changed"}
                val remaining=com.ispmanager.app.data.remainingDraftCodes(d.codes,confirmed.map{it.name}.toSet(),confirmed,d.batch,spec.profile,expected)
                check(remaining!=null && remaining.isEmpty()){"Batch not fully confirmed; pending draft retained"}
                if(spec.price.isNotBlank())cardStore.saveUnit(com.ispmanager.app.data.CardCodec.priceUnit(spec.price))
                cards.value=confirmed
                recordCardSales(confirmed)
                try { journal.clear() }
                catch(e:Exception){cardDraftIssue.value=true;throw e}
                cardDraft.value=null
                logAct(tr("%s hotspot cards created",d.codes.size),"hotspot.cards_create")
                message.value=tr("%s cards created",d.codes.size)
            } finally {
                if(sendingDraft===d){sendingDraft=null;cardProgress.value=null}
            }
        }
    }

    fun loadBindings() = exec { a -> bindings.readFor(a){ a.listBindings() } }

    fun saveBinding(id: String?, address: String, mac: String, comment: String, onDone: () -> Unit = {}) =
        exec(tr("Saved"), onDone) { a ->
            a.saveBinding(id, address.trim(), CommentCodec.normalizeMac(mac).takeIf { mac.isNotBlank() }.orEmpty(), "bypassed", comment.trim())
            logAct(tr("Hotspot bypass saved: %s", address.ifBlank { mac }), "hotspot.bypass_save", true,a)
            bindings.readFor(a){ a.listBindings() }
        }

    fun removeBinding(b: com.ispmanager.app.data.Binding) = exec(tr("Removed")) { a ->
        a.deleteBinding(b.id)
        logAct(tr("Hotspot bypass removed: %s", b.address.ifBlank { b.mac }), "hotspot.bypass_remove", true,a)
        bindings.readFor(a){ a.listBindings() }
    }

    fun loadDhcpGuards() = exec { a ->
        dhcpGuards.readFor(a){ try { a.listDhcpGuards() } catch(e:kotlinx.coroutines.CancellationException){throw e} catch (e: Exception) { emptyList() } }
        rogueNow.readFor(a){ a.rogueDhcp() }
        bridgeNames.readFor(a){ a.bridgeNames() }
    }

    fun addDhcpGuard(iface: String, extraValid: List<String>) = exec(tr("DHCP guard added on %s", iface)) { a ->
        a.addDhcpGuard(iface, extraValid)
        logAct(tr("DHCP guard added on %s", iface), "hotspot.dhcp_guard_add", true,a)
        dhcpGuards.readFor(a){ a.listDhcpGuards() }
    }

    fun removeDhcpGuard(g: com.ispmanager.app.data.DhcpGuard) = exec(tr("Removed")) { a ->
        a.deleteDhcpGuard(g.id)
        logAct(tr("DHCP guard removed on %s", g.iface), "hotspot.dhcp_guard_remove", true,a)
        dhcpGuards.readFor(a){ a.listDhcpGuards() }
        rogueNow.readFor(a){ a.rogueDhcp() }
    }

    // ---- discovery: devices the router sees, and radios on the phone's own network ------------
    val routerDevices = MutableStateFlow<List<com.ispmanager.app.data.RouterDevice>>(emptyList())
    val routerDevicesLoaded = MutableStateFlow(false)
    /** The internet-facing port of the router, so devices behind it can be hidden. */
    val routerWan = MutableStateFlow("")
    val lanNetwork = MutableStateFlow("")
    val lanHosts = MutableStateFlow<List<com.ispmanager.app.data.LanHost>>(emptyList())
    val lanScanning = MutableStateFlow(false)
    val lanProgress = MutableStateFlow(0f)
    val lanScanned = MutableStateFlow(false)
    val lanIdentity = MutableStateFlow<Map<String, com.ispmanager.app.data.DishIdentity>>(emptyMap())
    val lanErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val lanLoginBusy = MutableStateFlow<String?>(null)
    /** Login used for radios found on the phone's network. Kept in memory only. */
    private var lanCreds: com.ispmanager.app.data.SshCreds? = null

    internal fun readRadioInventory(range:String, done:(List<com.ispmanager.app.data.RadioRow>)->Unit) {
        val router=activeId.value ?: return
        var rows=emptyList<com.ispmanager.app.data.RadioRow>()
        exec(onDone={if(activeId.value==router && !outside.value)done(rows)}) { a ->
            check(!outside.value && activeId.value==router)
            rows=com.ispmanager.app.data.radioRows(range,a.routerDevices(),sectors.value)
        }
    }

    fun loadRouterDevices() = exec { a ->
        routerDevices.value = a.routerDevices()
        routerWan.value = resolveWan(a).orEmpty()
        routerDevicesLoaded.value = true
    }

    /** Saves a dish found by the router or on the network into the subscriber: address and MAC, and starts watching it. */
    fun linkDishManually(s: Subscriber, ip: String, mac: String, sectorNum: Int? = null) = exec(tr("Dish linked to %s", s.label)) { a ->
        logAct(tr("%s: dish %s linked", s.label, mac.ifBlank { ip }), "sub.dish_link")
        requireSubscriberSnapshot(a,s)
        val info = CommentCodec.parse(s.rawComment).copy(
            dishMac = if (mac.isNotBlank()) CommentCodec.normalizeMac(mac) else s.info.dishMac,
            dishIp = if (ip.isNotBlank()) ip else s.info.dishIp,
            sector = sectorNum ?: s.info.sector
        )
        a.patchSecret(s.id, mapOf("comment" to subscriberEditComment(s.rawComment,info)))
        if (info.dishIp.isNotBlank()) syncDish(a, s.username, s.username, info.dishIp)
        load(a)
    }

    private var lanScanJob:kotlinx.coroutines.Job?=null
    private var lanReadJob:kotlinx.coroutines.Job?=null
    fun scanLan() {
        if (lanScanning.value) return
        val net = com.ispmanager.app.data.LanScan.localNetwork(application)
        if (net == null) {
            message.value = tr("The phone is not on a Wi-Fi network.")
            return
        }
        lanNetwork.value = net.first + "/" + net.second
        lanScanning.value = true
        lanProgress.value = 0f
        lanScanJob=viewModelScope.launch {
            try {
                val ips = com.ispmanager.app.data.LanScan.hosts(net.first, net.second)
                lanHosts.value = com.ispmanager.app.data.LanScan.scan(ips, com.ispmanager.app.data.LanScan.broadcast(net.first, net.second)) { lanProgress.value = it }
                    .sortedWith(compareByDescending<com.ispmanager.app.data.LanHost> { it.looksLikeRadio }.thenBy { it.ip.split(".").fold(0L) { a, p -> a * 256 + (p.toLongOrNull() ?: 0) } })
                lanScanned.value = true
            } catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch (e: Exception) {
                message.value = friendly(e)
            } finally {
                lanScanning.value = false
            }
        }
    }

    /** Logs in to one radio found on the phone's network and reads who it is. The login is reused for the next ones. */
    fun loginLan(ip: String, user: String, password: String) {
        if (lanLoginBusy.value != null) return
        val trustScope=sectorData
        val creds = com.ispmanager.app.data.SshCreds(user.trim(), password, 22)
        lanLoginBusy.value = ip
        lanReadJob=viewModelScope.launch {
            try {
                val who = com.ispmanager.app.data.DishSsh.identify(ip, creds,trustScope.secrets)
                lanCreds = creds
                lanIdentity.value = lanIdentity.value + (ip to who)
                lanErrors.value = lanErrors.value - ip
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                requestSshApproval(e,trustScope)
                lanErrors.value = lanErrors.value + (ip to friendly(e))
            } finally {
                lanLoginBusy.value = null
            }
        }
    }

    /** Same login on every radio found by the scan, one after the other. */
    fun loginLanAll(user: String, password: String) {
        if (lanLoginBusy.value != null) return
        val trustScope=sectorData
        val creds = com.ispmanager.app.data.SshCreds(user.trim(), password, 22)
        val targets = lanHosts.value.filter { it.kind == com.ispmanager.app.data.RadioKind.UBIQUITI }.map { it.ip }
        lanReadJob=viewModelScope.launch {
            for (ip in targets) {
                lanLoginBusy.value = ip
                try {
                    lanIdentity.value = lanIdentity.value + (ip to com.ispmanager.app.data.DishSsh.identify(ip, creds,trustScope.secrets))
                    lanErrors.value = lanErrors.value - ip
                    lanCreds = creds
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    requestSshApproval(e,trustScope)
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

    /** Historical taps only change the server month status. No cash receipt or router write. */
    internal fun markPreviousMonth(s:Subscriber,year:Int,month:Int) {
        if(loading.value)return
        exec { a->
            val now=LocalDate.now()
            require(year in 1 until now.year && month in 1..12 && !s.historyMissing)
            requireSubscriberSnapshot(a,s)
            val previous=s.bookForWrite(salesStore.confirmedLedger().associateBy{it.id})
            val key=java.time.YearMonth.of(year,month).toString()
            check(previous.partial(year,month)==null && key !in previous.receipts) {
                phrase("لهذا الشهر دفعة مسجلة. راجعها قبل تغيير حالته.","Review the receipt before changing this month.")
            }
            val paid=s.info.isPaid(year,month)==false
            val next=previous.change(s.info,year,month,paid,null,null,now)
            val saved=commitBook(a,s,next,paymentClient(a))
            val label=phrase("تعديل حالة الشهر","Month status")+" $month/$year"
            undo.value=UndoAction(label,snap(listOf(s)),mapOf(s.id to PaymentBefore(previous,saved,false)))
            message.value=label+" · "+tr(if(paid)"paid" else "unpaid")
        }
    }

    internal fun setPaid(s: Subscriber, year: Int, month: Int, paid: Boolean,
        input: CollectionInput? = null, onSettled: () -> Unit = {}) = exec(tr("Payment updated")) { a ->
        val ledger=salesStore
        val result=applyPayment(a,ledger,s,year,month,paid,billingPrices(a),paymentClient(a),input)
        if(apiCache?.second!==a)return@exec
        if(result==null){load(a);return@exec}
        val (current,before)=result
        undo.value=UndoAction(tr("Payment of %s",s.label),snap(listOf(current)),mapOf(current.id to before))
        val settled = before.settled
        val note = when {
            settled -> tr("%s: month %s marked paid", s.label, month)
            paid -> phrase("دفعة جزئية · ","Partial payment · ") + s.label
            else -> tr("%s: month %s marked unpaid", s.label, month)
        }
        logAct("$note · $month/$year","sub.paid")
        if (settled && apiCache?.second === a) onSettled()
    }

    fun setDisabled(s: Subscriber, disabled: Boolean) =
        exec(if (disabled) tr("Subscriber disabled") else tr("Subscriber enabled")) { a ->
            requireSubscriberSnapshot(a,s)
            a.patchSecret(s.id, mapOf("disabled" to disabled.toString()))
            if(apiCache?.second!==a)return@exec
            offerUndo(tr("Account of %s", s.label), listOf(s),mapOf("disabled" to disabled.toString()))
            logAct(if (disabled) tr("%s: disabled", s.label) else tr("%s: enabled", s.label), "sub.disable")
            if (disabled && s.online) a.kick(s.username)
            load(a)
        }

    fun changeProfile(s: Subscriber, profile: String) = exec(tr("Speed changed to %s", profile)) { a ->
        requireSubscriberSnapshot(a,s)
        a.patchSecret(s.id, mapOf("profile" to profile))
        if(apiCache?.second!==a)return@exec
        offerUndo(tr("Speed of %s", s.label), listOf(s),mapOf("profile" to profile))
        logAct(tr("%s: speed %s -> %s", s.label, s.profile, profile), "sub.speed")
        if (s.online) a.kick(s.username)
        load(a)
    }

    fun restartConnection(s: Subscriber) = exec(tr("Connection restarted")) { a ->
        a.billingSecret(s.id,s.username)
        a.kick(s.username)
        load(a)
    }

    fun deleteSubscriber(s: Subscriber, onDone: () -> Unit) = exec(tr("Subscriber deleted"), onDone) { a ->
        requireSubscriberSnapshot(a,s)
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
        } catch (e:kotlinx.coroutines.CancellationException){throw e} catch (e: Exception) {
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
        if (added + updated > 0) logAct(tr("Dish monitoring: %s added, %s updated.", added, updated), "dish.sync", true,a)
        load(a)
    }

    // ---- bulk actions ------------------------------------------------------

    private fun bulk(list: List<Subscriber>, label: String, onDone: () -> Unit, step: suspend (RouterApi, Subscriber) -> Map<String,String>) =
        exec(null, onDone) { a ->
            var done = 0
            var failed = 0
            val completed=mutableListOf<Subscriber>()
            val changes=mutableMapOf<String,Map<String,String>>()
            undo.value=null
            logAct(tr("%s: %s subscribers", label, list.size), "sub.bulk")
            for (s in list.distinctBy{it.id}) {
                if(apiCache?.second!==a)return@exec
                try { requireSubscriberSnapshot(a,s); changes[s.id]=step(a, s); completed.add(s); done++ } catch(e:kotlinx.coroutines.CancellationException){throw e} catch (e: Exception) { failed++ }
            }
            if(apiCache?.second!==a)return@exec
            if(completed.isNotEmpty())undo.value=UndoAction(label,snap(completed),changes=changes.toMap())
            message.value = tr("%s: %s done", label, done) + if (failed > 0) tr(", %s failed", failed) else ""
            load(a)
        }

    fun bulkDisable(list: List<Subscriber>, disabled: Boolean, onDone: () -> Unit) =
        bulk(list, if (disabled) tr("Disabled") else tr("Enabled"), onDone) { a, s ->
            a.patchSecret(s.id, mapOf("disabled" to disabled.toString()))
            if (disabled && s.online) a.kick(s.username)
            mapOf("disabled" to disabled.toString())
        }

    // The confirmation screen is only a snapshot. Check the router again before cutting service.
    fun cutoffDisable(list:List<Subscriber>,onDone:()->Unit) =
        bulk(list,tr("Disabled"),onDone){a,s->
            val row=a.billingSecret(s.id,s.username)
            val latest=paymentClient(a).read(listOf(s)).getValue(paymentSubject(s.rawComment,s.username))
            check(!s.historyMissing && latest==s.paymentBook)
            val live=s.info
            validateBillingHistory(row.optString("comment"))
            val late=com.ispmanager.app.data.cutoffLateDays(live,LocalDate.now())
            check(!row.optBoolean("disabled") && row.optString("comment")==s.rawComment &&
                late!=null && late>=cutoffDays.value) {
                phrase("تغيرت حالة المشترك؛ لم يتم الفصل.","Subscriber status changed; not disconnected.")
            }
            a.patchSecret(s.id,mapOf("disabled" to "true"))
            if(s.online)a.kick(s.username)
            mapOf("disabled" to "true")
        }

    fun bulkProfile(list: List<Subscriber>, profile: String, onDone: () -> Unit) =
        bulk(list, tr("Speed set to %s", profile), onDone) { a, s ->
            a.patchSecret(s.id, mapOf("profile" to profile))
            if (s.online) a.kick(s.username)
            mapOf("profile" to profile)
        }

    fun bulkPaid(list: List<Subscriber>, year: Int, month: Int, paid: Boolean, onDone: () -> Unit) =
        exec(null,onDone) { a ->
            val ledger=salesStore
            val prices=billingPrices(a)
            val client=paymentClient(a)
            val completed=mutableListOf<Subscriber>()
            val before=mutableMapOf<String,PaymentBefore>()
            var unchanged=0
            var failed=0
            var uncertain=0
            val targets=list.distinctBy{it.id}
            undo.value=null
            for(s in targets){
                if(apiCache?.second!==a)return@exec
                try {
                    if(!paid) {
                        val k=java.time.YearMonth.of(year,month).toString()
                        check(s.paymentBook?.receipts?.containsKey(k)!=true && ledger.paymentEntry(broadbandKey(s.rawComment,s.username,year,month))==null)
                    }
                    val result=applyPayment(a,ledger,s,year,month,paid,prices,client)
                    if(result==null)unchanged++
                    else {
                        val (current,previous)=result
                        completed.add(current)
                        before[current.id]=previous
                        // Keep undo for confirmed writes even if a later subscriber fails.
                        if(apiCache?.second===a)undo.value=UndoAction(
                            if(paid)tr("Marked paid") else tr("Marked unpaid"),snap(completed),before.toMap())
                    }
                } catch(e:kotlinx.coroutines.CancellationException){throw e}
                  catch(e:BillingUnconfirmed){uncertain++;break}
                  catch(e:Exception){failed++}
            }
            if(apiCache?.second!==a)return@exec
            val remaining=targets.size-completed.size-unchanged-failed-uncertain
            val summary=phrase(
                "تم تعديل ${completed.size} · دون تغيير $unchanged · فشلت $failed · غير مؤكدة $uncertain · لم تُنفذ $remaining",
                "${completed.size} updated · $unchanged unchanged · $failed failed · $uncertain unconfirmed · $remaining not attempted")
            try { load(a) } catch(e:kotlinx.coroutines.CancellationException){throw e} catch(_:Exception){}
            if(apiCache?.second===a)message.value=summary
        }

    fun bulkSector(list: List<Subscriber>, sector: Int, onDone: () -> Unit) =
        bulk(list, tr("Moved to Sector %s", sector), onDone) { a, s ->
            val fields=mapOf("comment" to subscriberEditComment(s.rawComment,CommentCodec.parse(s.rawComment).copy(sector = sector)))
            a.patchSecret(s.id,fields)
            fields
        }

    // ---- CSV import / export -----------------------------------------------

    fun exportCsv(): String = Csv.export(subscribers.value)

    fun importRows(rows: List<ImportRow>, skippedLines: Int, onDone: () -> Unit) = exec(null, onDone) { a ->
        val client=paymentClient(a)
        val known = a.listSecrets().map { it.optString("name") }.toMutableSet()
        val today = LocalDate.now()
        var created = 0
        var duplicate = 0
        var failed = 0
        for (r in rows) {
            if(apiCache?.second!==a)return@exec
            if (r.username in known) { duplicate++; continue }
            try {
                var info = PayInfo(r.name, r.phone, r.day, r.fee, r.sector, r.dishIp, dishMac = r.dishMac,currency=r.currency)
                r.paid?.let { info = info.withMonth(today.year, today.monthValue, it) }
                newSubscriber(a,client,r.username,r.password,r.profile,info,false)
                known += r.username
                if (r.dishIp.isNotBlank()) {
                    try { a.addDish(r.dishIp, r.username) } catch (e:kotlinx.coroutines.CancellationException){throw e} catch (e: Exception) { /* dish entry can be synced later */ }
                }
                created++
            } catch(e:kotlinx.coroutines.CancellationException){throw e} catch (e: Exception) {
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
        val now = android.os.SystemClock.elapsedRealtime()
        if (gatewayAt==0L || now - gatewayAt > 60_000 || (monitorGateway.value == null && now - gatewayAt > 15_000)) {
            gatewayAt = now
            try {
                val gateway=a.defaultGateway()
                if(apiCache?.second!==a) return
                monitorGateway.value=gateway
            } catch(e:kotlinx.coroutines.CancellationException){throw e} catch(_:Exception){if(apiCache?.second===a)monitorGateway.value=null}
        }
        val custom=monitorCustom.value
        val targets = mapOf(
            "google" to "8.8.8.8",
            "server" to serverHost(),
            "gateway" to monitorGateway.value.orEmpty(),
            "custom" to custom.second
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
        if(apiCache?.second===a) monitor.value = if(custom==monitorCustom.value)readings.toMap() else readings.toMap()-"custom"
    }

    // ---- profiles ----------------------------------------------------------

    fun saveProfile(p: Profile) = exec(tr("Profile saved")) { a ->
        val old = profiles.value.firstOrNull { it.id == p.id }
        require(p.currency == "$" || (old != null && old.currency == p.currency && old.price == p.price))
        if (old != null && old.currency != p.currency) {
            check(subscribers.value.none { it.profile == old.name && (it.info.discount ?: 0.0) > 0.0 }) {
                phrase("راجع خصومات المشتركين وأزلها قبل تغيير عملة الباقة.","Review and clear subscriber discounts before changing the plan currency.")
            }
        }
        if (p.id.isBlank()) a.addProfile(p) else a.updateProfile(p)
        logAct(tr("Speed profile saved: %s", p.name), "speed.profile_save", true,a)
        load(a)
    }

    fun deleteProfile(p: Profile) = exec(tr("Profile deleted")) { a ->
        a.deleteProfile(p.id)
        logAct(tr("Speed profile removed: %s", p.name), "speed.profile_remove", true,a)
        load(a)
    }

    // ---- sectors -----------------------------------------------------------

    fun saveSector(
        id: String?, num: Int, host: String, name: String, location: String,
        band: String, brand: String, az: Int?, max: Int, interval: String,
        onDone: () -> Unit
    ) = exec(tr("Sector saved"), onDone) { a ->
        val live=a.watchLists().first
        check(live.none{it.id!=id && it.num==num}){phrase("رقم السكتور مستخدم بالفعل.","Sector number already in use.")}
        if(id!=null)check(live.singleOrNull{it.id==id}?.let{row->
            sectors.value.any{it.id==id && it.host==row.host && it.rawComment==row.rawComment}
        }==true){phrase("تغير السكتور، حدّث القائمة.","Sector changed. Refresh the list.")}
        val comment = SectorCodec.encode(num, name, location, band, brand, az, max)
        if (id == null) a.addSector(host, interval, comment)
        else a.updateSector(id, host, interval, comment)
        load(a)
    }

    fun deleteSector(sector: Sector, onDone: () -> Unit) = exec(tr("Sector deleted"), onDone) { a ->
        check(a.watchLists().first.any{it.id==sector.id && it.host==sector.host && it.rawComment==sector.rawComment}){
            phrase("تغير السكتور، حدّث القائمة.","Sector changed. Refresh the list.")
        }
        a.deleteSector(sector.id)
        load(a)
    }

    // ---- dashboard: router health, WAN graph, top users -------------------------

    private suspend fun resolveWan(a:RouterApi):String? =
        chosenWan().takeIf{it.isNotBlank()} ?: a.defaultRouteInterface()

    fun capacity()=application.getSharedPreferences(application.accountFile("line_mbps"),0).getString(activeId.value.orEmpty(),"").orEmpty()
    fun setCapacity(value:String) { application.getSharedPreferences(application.accountFile("line_mbps"),0).edit().putString(activeId.value.orEmpty(),value).apply() }
    fun chosenWan():String=appPrefs.wanPortFor(activeId.value,connections.value.map{it.id})

    private fun resetWan(){
        wanName.value=null
        wanHistory.value=emptyList()
        wanCurrent.value=null
        wanPoints=emptyList()
        wanSampleAt=0L
        wanResolvedAt=0L
    }

    fun setWanPort(name:String) {
        val id=activeId.value ?: return
        appPrefs.setWanPortFor(id,name)
        resetWan()
    }

    /** First load of the dashboard; after that call [tickDashboard] every couple of seconds. */
    suspend fun dashboardCards():Pair<Int,Int>? {
        val a=api() ?: return null
        return try{a.cardCounts().takeIf{apiCache?.second===a}}
        catch(e:kotlinx.coroutines.CancellationException){throw e}catch(_:Exception){null}
    }

    suspend fun loadDashboard() {
        resetWan()
        dashTick=0
        tickDashboard()
    }

    /** Keep only valid samples from the last 15 minutes, using the monotonic clock. */
    private val WAN_SAMPLES=450
    suspend fun tickDashboard() {
        val a=api() ?: run{wanCurrent.value=null;return}
        val setting=chosenWan()
        val before=android.os.SystemClock.elapsedRealtime()
        if(wanResolvedAt==0L || before-wanResolvedAt>=(if(wanName.value==null)10_000L else 60_000L)){
            val resolved=com.ispmanager.app.data.optionalMonitoringRead{resolveWan(a).orEmpty()}?.takeIf{it.isNotBlank()}
            if(apiCache?.second!==a || setting!=chosenWan())return
            if(wanName.value!=resolved){
                resetWan()
                wanName.value=resolved
            }
            wanResolvedAt=before
        }
        val wan=wanName.value
        val sample=wan?.let{com.ispmanager.app.data.optionalMonitoringRead{a.trafficNow(listOf(it))}?.get(it)}
        if(apiCache?.second!==a || setting!=chosenWan() || wanName.value!=wan)return
        val now=android.os.SystemClock.elapsedRealtime()
        wanCurrent.value=sample
        if(sample!=null){
            wanSampleAt=now
            wanPoints=(wanPoints+(now to sample)).takeLast(WAN_SAMPLES)
        }else{
            wanSampleAt=0L
            // A missing sample may mean the default route changed; retry detection sooner, not every tick.
            if(setting.isBlank() && wan!=null && now-wanResolvedAt>10_000L)wanResolvedAt=0L
        }
        wanPoints=wanPoints.filter{now-it.first in 0L..900_000L}
        wanHistory.value=wanPoints.map{it.second}
        try {
            if(dashTick%5==0 || resource.value==null || routerLatencyMs.value==null){
                val start=android.os.SystemClock.elapsedRealtime()
                val resourceSample=a.resources()
                if(apiCache?.second!==a)return
                routerLatencyMs.value=android.os.SystemClock.elapsedRealtime()-start
                resource.value=resourceSample
                updateTopUsers(a)
                if(apiCache?.second!==a)return
                dashError.value=null
            }
        }catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(e:Exception){
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if(apiCache?.second!==a)return
            routerLatencyMs.value=null
            resource.value=null
            topUsers.value=emptyList()
            dashError.value=when((e as? com.ispmanager.app.data.RouterException)?.code){
                401->tr("Wrong username or password (401).")
                403->tr("This user has no permission for that action (403).")
                else->phrase("تعذّر تحديث حالة الراوتر. سنعيد المحاولة تلقائيًا.","Router status update failed. Retrying automatically.")
            }
        }
        dashTick++
    }

    private suspend fun updateTopUsers(a: RouterApi) {
        val online = subscribers.value.filter { it.online }
        if (online.isEmpty()) { topUsers.value = emptyList(); return }
        try {
            val traffic = a.trafficNow(online.map { "<pppoe-${it.username}>" })
            if(apiCache?.second!==a)return
            topUsers.value = online.mapNotNull { s ->
                val t = traffic["<pppoe-${s.username}>"] ?: return@mapNotNull null
                // On a PPPoE server interface, tx goes to the subscriber (their download).
                TopUser(s.id, s.label, down = t.second, up = t.first)
            }.sortedByDescending { it.down + it.up }.filter { it.down + it.up > 0 }.take(5)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            if(apiCache?.second===a)topUsers.value = emptyList()
        }
    }

    // ---- live traffic of one subscriber --------------------------------------

    fun clearSubTraffic() {
        subTraffic.value = emptyList()
        subTrafficCurrent.value=null
    }

    suspend fun tickSubTraffic(username: String) {
        val a=api() ?: run{subTrafficCurrent.value=null;return}
        val name="<pppoe-$username>"
        try {
            val t=a.trafficNow(listOf(name))[name]
            if(apiCache?.second!==a)return
            subTrafficCurrent.value=t?.let{it.second to it.first}
            if(t!=null)subTraffic.value=(subTraffic.value+(t.second to t.first)).takeLast(40)
        }catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){if(apiCache?.second===a)subTrafficCurrent.value=null}
    }

    // ---- ports and router health ---------------------------------------------

    /** First load of the port list; after that call [tickPorts] every couple of seconds. */
    suspend fun loadPorts() {
        val a = api() ?: return
        try {
            val items=a.listPorts()
            if(apiCache?.second!==a)return
            ports.value=items
            portHistory.value = emptyMap()
            val sample=com.ispmanager.app.data.optionalMonitoringRead{a.resources()}
            if(apiCache?.second===a){resource.value=sample;portError.value=null}
        } catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch (e: Exception) {
            if(apiCache?.second===a)portError.value = e.message ?: tr("Cannot read ports")
        }
        if(apiCache?.second===a)tickPorts()
    }

    suspend fun tickPorts() {
        val a=api() ?: return
        val old=ports.value
        try {
            // The list itself changes, not just the traffic. Refresh link state every third tick.
            val current=if(portTick%3==0 || old.any{!it.linkKnown} || old.isEmpty())a.listPorts() else old
            if(apiCache?.second!==a || ports.value!==old)return
            val running=current.filter{it.running && !it.disabled}.map{it.name}
            val traffic=com.ispmanager.app.data.optionalMonitoringRead{a.trafficNow(running)}.orEmpty()
            if(apiCache?.second!==a || ports.value!==old)return
            val ether=com.ispmanager.app.data.optionalMonitoringRead{
                a.ethernetStatus(current.filter{it.type=="ether" && it.running && !it.disabled}.map{it.name})
            }.orEmpty()
            if(apiCache?.second!==a || ports.value!==old)return
            val history=portHistory.value.filterKeys{it in running}.toMutableMap()
            ports.value=current.map{p->
                val t=traffic[p.name]
                val e=ether[p.name]
                if(t!=null)history[p.name]=((history[p.name] ?: emptyList())+t).takeLast(40)
                p.copy(rate=e?.first.orEmpty(),fullDuplex=e?.second,rxBps=t?.first ?: 0L,txBps=t?.second ?: 0L,
                    trafficKnown=t!=null,linkKnown=true)
            }
            portHistory.value=history
            if(++portTick%5==0){
                val sample=com.ispmanager.app.data.optionalMonitoringRead{a.resources()}
                if(apiCache?.second===a)resource.value=sample
            }
            if(apiCache?.second===a)portError.value=null
        }catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){
            if(apiCache?.second===a){
                ports.value=ports.value.map{it.copy(linkKnown=false,trafficKnown=false,rate="",fullDuplex=null)}
                portError.value=tr("Cannot read ports")
            }
        }
    }

    // ---- backup, events ------------------------------------------------------

    fun createBackup() = exec(tr("Backup saved on the router")) { a ->
        val started=com.ispmanager.app.data.BackupGate.exclusive {
            val name="isp-app-"+LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))+"-"+java.util.UUID.randomUUID().toString().take(6)
            val files=a.createBackup(name)
            if(apiCache?.second!==a)return@exclusive
            if(apiCache?.second!==a)return@exclusive
            backups.value=files
            check(com.ispmanager.app.data.backupPairExists(files,name)){
                phrase("تعذر تأكيد اكتمال ملفي النسخة. راجع الملفات قبل إعادة المحاولة.","Both backup files could not be verified. Check Files before retrying.")
            }
        }
        check(started){phrase("توجد عملية نسخ أو استعادة قيد التنفيذ.","A backup or restore is already running.")}
    }

    internal suspend fun withRouterRestore(a:RouterApi,work:suspend ()->Unit):Boolean {
        operationLock.lock()
        try {
            check(apiCache?.second===a){"Router changed"}
            return com.ispmanager.app.data.BackupGate.exclusive {
                check(apiCache?.second===a)
                work()
            }
        } finally {operationLock.unlock()}
    }

    fun loadBackups() = exec { a -> backups.readFor(a){a.listBackupFiles()} }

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
            logAct(tr("Opened %s for %s minutes", ip, minutes), "device.open", true,a)
            tempOpenings.value = a.listTempOpenings()
            url = (if (port == 443) "https" else "http") + "://" + host + ":" + o.listenPort + "/"
        }
    }

    fun closeOpening(token: String) = exec(tr("Closed")) { a ->
        val ip = tempOpenings.value.firstOrNull { it.token == token }?.deviceIp.orEmpty()
        a.closeTempOpening(token)
        logAct(tr("Closed the opening of %s", ip), "device.close", true,a)
        tempOpenings.value = a.listTempOpenings()
    }

    // ---- router connections ------------------------------------------------

    fun testConnection(draft: RouterConn, allowPlainHttp:Boolean=false, onResult: (ok: Boolean, text: String, fingerprint: String?) -> Unit) {
        viewModelScope.launch {
            try {
                // Keep the saved pin; first contact or a mismatch stops during TLS.
                val api = RouterApi(draft,allowPlainHttp=allowPlainHttp)
                val info = api.systemSummary()
                onResult(true, info, api.seenFingerprint)
            } catch(e:com.ispmanager.app.data.VerifyHttps) {
                onResult(false,e.message.orEmpty(),e.fingerprint)
            } catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch (e: Exception) {
                onResult(false, e.message ?: tr("Connection failed"), null)
            }
        }
    }

    private fun clearRouterData() {
        archiveRoute = null
        verifiedTarget = null
        archiveBatch.value = null
        routerLatencyMs.value=null
        lastRefresh.value=null
        subscriberReadIssue.value = null
        netwatchKnown.value=false
        monitor.value=emptyMap()
        monitorGateway.value=null
        gatewayAt=0L
        dashError.value = null
        undo.value=null
        freeQueues.value=emptyList()
        clearSubTraffic()
        wanSampleAt=0L
        backups.value=emptyList()
        cards.value=emptyList()
        bindings.value=emptyList()
        eventLog=EventLog(application,activeId.value)
        events.value=eventLog.all()
        salesStore=salesFor(activeId.value)
        sales.value=salesStore.all()
        updateBillingState(salesStore)
        hotspotInfo.value=null
        hotspotLastBackupId.value=scopedHotspotBackupId()
        cardDraftIssue.value=false
        cardDraft.value=storedCardDraft()
        sendingDraft=null
        cardProgress.value=null
        monitorInstalled.value=null
        hotspotTest.value=null
        dhcpGuards.value=emptyList()
        rogueNow.value=emptyList()
        bridgeNames.value=emptyList()
        verifiedLan = null
        sshApprovals.value=emptyList()
        sectorData=com.ispmanager.app.data.SectorData(application,activeId.value,connections.value.map{it.id})
        sectorBusy.value=null
        sectorReports.value=sectorStore.all()
        clearDishSession()
        dishSel.value=emptySet()
        lanScanJob?.cancel()
        lanNetwork.value=""
        lanReadJob?.cancel()
        lanHosts.value=emptyList()
        lanScanned.value=false
        lanProgress.value=0f
        lanLoginBusy.value=null
        clearLanSession()
        addonError.value=null
        portHistory.value=emptyMap()
        portError.value=null
        portTick=0
        ports.value=emptyList()
        addons.value=null
        apiCache = null
        subscribers.value = emptyList()
        profiles.value = emptyList()
        sectors.value = emptyList()
        dishes.value = emptyList()
        resource.value = null
        resetWan()
        topUsers.value = emptyList()
    }

    fun saveConnection(c: RouterConn,restored:Boolean=false) {
        if(!restored && c.username=="ispapp" && c.useHttps && !c.tunnelHost.isNullOrBlank())session.markSync(c,true)
        val list = connections.value.toMutableList()
        val index = list.indexOfFirst { it.id == c.id }
        if (index >= 0) list[index] = c else list += c
        connections.value = list
        store.saveAll(list)
        if (activeId.value == null || list.size == 1) {
            setActive(c.id)
        } else if (activeId.value == c.id) {
            hotspotLastBackupId.value=scopedHotspotBackupId()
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
