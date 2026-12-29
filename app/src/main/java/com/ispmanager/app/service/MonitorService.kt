package com.ispmanager.app.service

import com.ispmanager.app.data.TrafficText

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.ispmanager.app.MainActivity
import com.ispmanager.app.R
import com.ispmanager.app.data.AlertEvent
import com.ispmanager.app.data.AppPrefs
import com.ispmanager.app.data.I18n
import com.ispmanager.app.data.NOTIFY_KINDS
import com.ispmanager.app.data.eventDetail
import com.ispmanager.app.data.eventTitle
import com.ispmanager.app.data.tr
import com.ispmanager.app.data.ConnectionStore
import com.ispmanager.app.data.EventLog
import com.ispmanager.app.data.Monitor
import com.ispmanager.app.data.MonitorPrefs
import com.ispmanager.app.data.RouterApi
import com.ispmanager.app.data.Snapshot
import com.ispmanager.app.data.widgetTotals
import com.ispmanager.app.data.WidgetRate
import com.ispmanager.app.data.MonitoringPlan
import com.ispmanager.app.data.MonitoringKey
import com.ispmanager.app.data.MonitoringUnavailable
import com.ispmanager.app.data.RouterUnreachable
import com.ispmanager.app.data.optionalMonitoringRead
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.ispmanager.app.data.accountFile
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that asks the router for the current state every minute or so,
 * writes changes to the local event log and shows a notification for the important ones.
 * The router keeps pinging on its own (Netwatch), so nothing is lost while the app is closed.
 */
class MonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val overlay by lazy { WanOverlay(this) }
    private var speedJob: Job? = null
    @Volatile private var lastWanNotice: String? = null
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private val account by lazy { com.ispmanager.app.data.Session(this) }
    override fun onCreate() {
        super.onCreate()
        I18n.current = AppPrefs(this).language
        createChannels(this)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        I18n.current=AppPrefs(this).language
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastWanNotice = null
        val note = ongoing(tr("Starting..."))
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ONGOING_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(ONGOING_ID, note)
        }
        if(!account.hasActiveLicence()){ stopSelf();return START_NOT_STICKY }
        val settings = MonitorPrefs(this)
        if (!settings.enabled) { job?.cancel(); job = null }
        else if (job?.isActive != true) job = scope.launch { loop() }
        if (!settings.liveWan) { speedJob?.cancel(); speedJob = null; widgetRate=null; overlay.update(null) }
        else if (speedJob?.isActive != true) speedJob = scope.launch { speedLoop() }
        if (!settings.enabled && !settings.liveWan) { stopSelf(); return START_NOT_STICKY }
        if (!settings.liveWan) updateOngoing(tr("Background alerts"))
        return START_STICKY
    }

    override fun onDestroy() {
        overlay.release()
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun loop() {
        val accountScope=accountFile("widget_v2")
        val login=account.token
        val owner=account.accountId
        val prefs=MonitorPrefs(this)
        var connectionStore:ConnectionStore?=null
        val app=AppPrefs(this)
        var prev:Snapshot?=null
        var key:MonitoringKey?=null
        var target:com.ispmanager.app.data.RouterConn?=null
        var failures=0
        var unreachableSent=false
        var lastSectorRead=0L
        var radioJob:Job?=null
        fun sameAccount()=accountScope==accountFile("widget_v2") && account.token==login &&
            account.accountId==owner && account.hasActiveLicence()
        fun reset(){
            prev=null;key=null;target=null;failures=0;unreachableSent=false;lastSectorRead=0L
            radioJob?.cancel();radioJob=null
        }
        while(currentCoroutineContext().isActive && prefs.enabled){
            if(!sameAccount()){stopSelf();return}
            val store=try{connectionStore ?: ConnectionStore(this).also{connectionStore=it}}catch(_:Exception){
                reset();updateOngoing(tr("Monitoring data incomplete"));delay(prefs.intervalSec*1000L);continue
            }
            val router=store.loadAll().singleOrNull{it.id==store.loadActiveId()}
            if(router==null){reset();updateOngoing(tr("No router configured"))}
            else {
                var plan:MonitoringPlan?=null
                try {
                    val selected=MonitoringPlan.capture(this,account,store,router,true)
                    plan=selected
                    if(key!=selected.key){reset();key=selected.key}
                    val api=selected.open()
                    if(target!=api.connection()){
                        // Don't compare snapshots or carry speed readings across a changed endpoint.
                        prev=null;target=api.connection();lastSectorRead=0L;radioJob?.cancel();radioJob=null
                    }
                    fun current()=sameAccount() && prefs.enabled && selected.current()
                    val snap=Monitor.poll(api)
                    if(!current())throw kotlinx.coroutines.CancellationException("Monitoring route changed")
                    val log=EventLog(this,router.id)
                    val events=Monitor.diff(prev,snap)
                    if(current()){
                        runCatching{log.add(events)}
                        events.filter{it.kind in NOTIFY_KINDS}.forEach{if(current())notifyEvent(it,router.name,accountScope+":"+router.id)}
                    }
                    if(!current())throw kotlinx.coroutines.CancellationException("Monitoring route changed")
                    prev=snap
                    val (online,offline)=widgetTotals(snap.subs.keys,snap.activeNames,snap.activeKnown,snap.disabledUsers)
                    val setting=app.wanPortFor(router.id,store.loadAll().map{it.id})
                    val sampled=if(prefs.liveWan)widgetRate?.takeIf{it.key==selected.key && it.target==api.connection()}
                        ?.sample?.current(accountScope,router.id,setting,android.os.SystemClock.elapsedRealtime()) else null
                    runCatching{StatusWidget.publish(this,router.id,online,snap.subs.size,offline,snap.downSectors,
                        sampled,monitor=true,scope=accountScope,current=::current)}
                    if(unreachableSent && current()){
                        runCatching{log.add(listOf(AlertEvent(System.currentTimeMillis(),"router_up",listOf(router.name))))}
                    }
                    failures=0;unreachableSent=false
                    updateOngoing(when{
                        snap.incomplete->tr("Monitoring data incomplete")
                        (snap.downSectors ?: 0)>0->tr("%s sector(s) down",snap.downSectors ?: 0)
                        else->tr("All good · %s sectors up",snap.sectors.count{it.isUp})
                    })
                    // Optional work must never turn a successfully read router into a false outage.
                    if(current())maybeBackup(api,::current)
                    if(current())optionalMonitoringRead{maybeSalesReports(api,::current);Unit}
                    val now=android.os.SystemClock.elapsedRealtime()
                    if(current() && snap.netwatchKnown && (lastSectorRead==0L || now-lastSectorRead>=120_000L) && radioJob?.isActive!=true){
                        lastSectorRead=now
                        radioJob=CoroutineScope(currentCoroutineContext()).launch{
                            try{readSectors(snap.sectors.filter{it.isUp},router.id,::current)}
                            catch(e:kotlinx.coroutines.CancellationException){throw e}catch(_:Exception){}
                        }
                    }
                }catch(e:kotlinx.coroutines.CancellationException){
                    // RouterApi uses cancellation to invalidate a stale route, which must not kill a healthy service loop.
                    currentCoroutineContext().ensureActive()
                    if(!sameAccount()){stopSelf();return}
                    reset()
                }catch(e:MonitoringUnavailable){
                    reset()
                    if(sameAccount() && store.loadActiveId()==router.id && store.loadAll().singleOrNull{it.id==router.id}==router){
                        StatusWidget.unavailable(this,router.id,accountScope,false)
                        updateOngoing(tr(e.status))
                    }
                }catch(e:RouterUnreachable){
                    val failedPlan=plan
                    if(failedPlan==null || !failedPlan.current() || !sameAccount()){reset()}
                    else{
                        prev=null
                        failures++
                        StatusWidget.unavailable(this,router.id,accountScope,failures>=3)
                        updateOngoing(tr("Cannot reach the router"))
                        if(failures>=3 && !unreachableSent){
                            unreachableSent=true
                            val ev=AlertEvent(System.currentTimeMillis(),"router_down",listOf(router.name))
                            runCatching{EventLog(this,router.id).add(listOf(ev))}
                            if(failedPlan.current())notifyEvent(ev,router.name,accountScope+":"+router.id)
                        }
                    }
                }catch(_:Exception){
                    // Authentication, TLS, unsupported menus and malformed data are not confirmed outages.
                    prev=null;failures=0;unreachableSent=false
                    if(plan?.current()==true && sameAccount()){
                        StatusWidget.unavailable(this,router.id,accountScope,false)
                        updateOngoing(tr("Monitoring data incomplete"))
                    }
                }
            }
            delay(prefs.intervalSec*1000L)
        }
        radioJob?.cancel()
    }

    /** Reads every sector radio that has a saved SSH login, so the saved report stays fresh without the app open. */
    private suspend fun readSectors(sectors: List<com.ispmanager.app.data.Sector>,id:String,current:()->Boolean) {
        if(!current())return
        val data=com.ispmanager.app.data.SectorData(this,id,ConnectionStore(this).loadAll().map{it.id})
        val secrets=data.secrets
        for (sec in sectors) {
            if(!current())return
            val creds = secrets.get(sec.host) ?: continue
            try {
                val report=com.ispmanager.app.data.SectorSsh.fetch(sec.host, sec.brand, creds, secrets)
                if(current() && secrets.get(sec.host)==creds)data.reports.save(sec.host,report)
            } catch(e:kotlinx.coroutines.CancellationException){throw e
            } catch (e: Exception) {
                // The radio may be unreachable from this network; try again next round.
            }
        }
    }

    /**
     * At the end of each day and each month, a notification with the sales of that day or month: hotspot cards and
     * broadband payments apart. A report missed because the phone was off is sent at the next check.
     */
    private suspend fun maybeSalesReports(api: RouterApi,current:()->Boolean) {
        if(!current())return
        val prefs = AppPrefs(this)
        if (!prefs.salesReports) return
        val router=api.connection()
        val scopeName=accountFile("report_times_"+router.id)
        val times=getSharedPreferences(scopeName,0)
        // Close only complete periods, including transactions in the last five minutes.
        val (dayTarget,monthTarget)=com.ispmanager.app.data.closedReportDates(java.time.LocalDate.now())
        // The first run only marks the current position, so nothing old is reported.
        if (!times.contains("day")) {
            times.edit().putString("day",dayTarget.toString()).putString("month",monthTarget.toString()).apply()
            return
        }
        val dayDue = times.getString("day","").orEmpty() < dayTarget.toString()
        val monthDue = times.getString("month","").orEmpty() < monthTarget.toString()
        if (!dayDue && !monthDue) return

        val store = com.ispmanager.app.data.SalesStore.forRouter(this,router.id)
        try { store.recordCards(api.listCards()) } catch(e:com.ispmanager.app.data.RouterUnreachable){return} catch(e:kotlinx.coroutines.CancellationException){throw e} catch (e: Exception) { /* no hotspot on this router */ }
        // Do not issue a completed report while a financial write remains unresolved or the ledger is unreadable.
        if(store.hasLedgerIssue() || store.unassignedLegacy || store.pendingPayment()!=null)return
        if(!current() || scopeName!=accountFile("report_times_"+router.id))return
        val unit = com.ispmanager.app.data.CardTemplate(this).unit()
        if (dayDue && current()) {
            if(sendReport(router.name+" · "+tr("Sales of %s", dayTarget.toString()), salesLine(store.all().filter { it.date == dayTarget.toString() }, unit), 7001,scopeName) && current())
                times.edit().putString("day",dayTarget.toString()).apply()
        }
        if (monthDue && current()) {
            if(sendReport(router.name+" · "+tr("Sales of month %s", monthTarget.toString()), salesLine(store.all().filter { it.date.startsWith(monthTarget.toString()) }, unit), 7002,scopeName) && current())
                times.edit().putString("month",monthTarget.toString()).apply()
        }
    }

    private fun salesLine(list: List<com.ispmanager.app.data.SaleEntry>, unit: String): String {
        val hs = list.filter { it.kind == com.ispmanager.app.data.SaleEntry.HOTSPOT }
        val bb = list.filter { it.kind != com.ispmanager.app.data.SaleEntry.HOTSPOT }
        return tr("Hotspot: %s cards, %s", hs.size, hs.groupBy{it.currency}.map{(u,rows)->com.ispmanager.app.data.salesTotal(rows,u)}.joinToString().ifBlank{"0"}) + "\n" +
            tr("Broadband")+" ("+bb.size+") "+bb.groupBy{it.currency}.map{(u,rows)->com.ispmanager.app.data.salesTotal(rows,u)}.joinToString().ifBlank{"0"}
    }

    private fun sendReport(title:String,text:String,id:Int,tag:String):Boolean {
        val manager=getSystemService(NotificationManager::class.java)
        if(!manager.areNotificationsEnabled() || manager.getNotificationChannel(AlertTone.id(this))?.importance==NotificationManager.IMPORTANCE_NONE)return false
        val n = NotificationCompat.Builder(this, AlertTone.id(this))
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(text.replace("\n", " · "))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .build()
        return try{manager.notify(tag,id,n);true}catch(_:SecurityException){false}
    }

    /** Once a day, when the user turned it on: save a backup on the router and keep the last 7. */
    private suspend fun maybeBackup(api: RouterApi,current:()->Boolean) {
        val prefs = AppPrefs(this)
        if (!prefs.autoBackup) return
        val times=getSharedPreferences(accountFile("report_times_"+api.connection().id),0)
        if (System.currentTimeMillis() - times.getLong("backup",0L) in 0L until 23 * 3600_000L) return
        if(System.currentTimeMillis()-times.getLong("backupAttempt",0L) in 0L until 900000L)return
        try {
            com.ispmanager.app.data.BackupGate.exclusive {
                if(!current())return@exclusive
                times.edit().putLong("backupAttempt",System.currentTimeMillis()).apply()
                val serial=api.identity().serial
                if(!current())return@exclusive
                val name="isp-auto-"+LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                val files=api.createBackup(name)
                if(!current())return@exclusive
                val pair=com.ispmanager.app.data.exactBackupPair(files,name) ?: return@exclusive
                // Save the completed timestamp only after both files exist.
                if(!times.edit().putLong("backup",System.currentTimeMillis()).commit())return@exclusive
                if(serial.isNullOrBlank() || api.identity().serial!=serial || !current())return@exclusive
                val index=com.ispmanager.app.data.AutoBackupIndex(times,serial)
                val known=com.ispmanager.app.data.ownedAutoBackups(files,index.read())+pair
                // If ownership storage fails, never prune anything.
                index.save(known)
                val old=com.ispmanager.app.data.expiredOwnedBackups(files,known)
                if(old.any{it.name.startsWith(name+".")})return@exclusive
                for(group in old.groupBy{it.name.substringBeforeLast('.')}.values){
                    if(!current() || api.identity().serial!=serial)return@exclusive
                    api.deleteOwnedAutoBackup(group.sortedBy{it.name})
                }
                if(current())index.save(com.ispmanager.app.data.ownedAutoBackups(api.listBackupFiles(),known))
            }
        } catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){ /* Never prune if backup or listing failed. */ }
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun ongoing(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("aram-tek")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent())
            .build()

    private data class RateForPlan(val key:MonitoringKey,val target:com.ispmanager.app.data.RouterConn,val sample:WidgetRate)
    @Volatile private var widgetRate:RateForPlan?=null

    private suspend fun speedLoop() {
        val speedScope=accountFile("widget_v2")
        val login=account.token
        val owner=account.accountId
        val settings=MonitorPrefs(this)
        val app=AppPrefs(this)
        val power=getSystemService(android.os.PowerManager::class.java)
        var connectionStore:ConnectionStore?=null
        var plan:MonitoringPlan?=null
        var api:RouterApi?=null
        var verifiedAt=0L
        var port=""
        var expires=0L
        var lastSetting:String?=null
        fun clear(){plan=null;api=null;verifiedAt=0L;port="";expires=0L;lastSetting=null;widgetRate=null}
        fun sameAccount()=speedScope==accountFile("widget_v2") && account.token==login &&
            account.accountId==owner && account.hasActiveLicence()
        while(currentCoroutineContext().isActive && settings.liveWan){
            if(!sameAccount()){overlay.update(null);stopSelf();return}
            var visible:Pair<Long,Long>?=null
            val note=try{
                val store=connectionStore ?: ConnectionStore(this).also{connectionStore=it}
                val router=store.loadAll().singleOrNull{it.id==store.loadActiveId()} ?: throw MonitoringUnavailable("No router configured")
                val now=android.os.SystemClock.elapsedRealtime()
                val previous=plan
                if(previous==null || previous.key.router!=router || !previous.current() || now-verifiedAt !in 0L..60_000L){
                    clear()
                    val selected=MonitoringPlan.capture(this,account,store,router,true)
                    api=selected.open(5,4);plan=selected;verifiedAt=now
                }
                val selected=checkNotNull(plan)
                val client=checkNotNull(api)
                val setting=app.wanPortFor(router.id,store.loadAll().map{it.id})
                if(setting!=lastSetting){port="";expires=0L;lastSetting=setting;widgetRate=null}
                val name=setting.ifBlank{
                    if(now>=expires){port=client.defaultRouteInterface().orEmpty();expires=now+if(port.isBlank())10_000L else 60_000L}
                    port
                }
                val rate=if(name.isBlank())null else client.trafficNow(listOf(name))[name]
                if(!sameAccount() || !selected.current() || setting!=app.wanPortFor(router.id,store.loadAll().map{it.id}))
                    throw kotlinx.coroutines.CancellationException("WAN monitoring route changed")
                if(rate==null){widgetRate=null;expires=0L;ongoing(tr("WAN port unavailable"))}
                else{
                    visible=rate
                    widgetRate=RateForPlan(selected.key,client.connection(),
                        WidgetRate(speedScope,router.id,setting,android.os.SystemClock.elapsedRealtime(),rate))
                    ongoing(tr("WAN monitoring active"))
                }
            }catch(e:kotlinx.coroutines.CancellationException){
                currentCoroutineContext().ensureActive()
                clear();ongoing(tr("Connecting…"))
            }catch(e:MonitoringUnavailable){clear();ongoing(tr(e.status))}
            catch(_:Exception){clear();ongoing(tr("Cannot read WAN data"))}
            if(visible==null)widgetRate=null
            if(currentCoroutineContext().isActive && settings.liveWan && sameAccount()){
                // The overlay is not allowed to retain a previous router's rate.
                overlay.update(visible?.takeIf{plan?.current()==true})
                val status=note.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                if(status!=lastWanNotice){
                    runCatching{getSystemService(NotificationManager::class.java).notify(ONGOING_ID,note)}
                    lastWanNotice=status
                }
            }else overlay.update(null)
            delay(if(power.isInteractive)3000L else 15000L)
        }
        widgetRate=null
        overlay.update(null)
    }

    private fun updateOngoing(text: String) {
        if (MonitorPrefs(this).liveWan) return
        runCatching{getSystemService(NotificationManager::class.java).notify(ONGOING_ID,ongoing(text))}
    }

    private fun notifyEvent(e: AlertEvent,routerName:String,tag:String) {
        val n = NotificationCompat.Builder(this, AlertTone.id(this))
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(routerName+" · "+eventTitle(e))
            .setContentText(eventDetail(e))
            .setStyle(NotificationCompat.BigTextStyle().bigText(eventDetail(e)))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .build()
        try {
            getSystemService(NotificationManager::class.java)
                .notify(tag,eventNotificationId.getAndIncrement(),n)
        } catch (ex: SecurityException) {
            // Notification permission was denied; the event is still in the log.
        }
    }

    companion object {
        const val CHANNEL_ALERTS = "alerts"
        const val CHANNEL_MONITOR = "monitor"
        private const val ONGOING_ID = 1
        private val eventNotificationId=java.util.concurrent.atomic.AtomicInteger(10000)

        fun createChannels(context: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = context.getSystemService(NotificationManager::class.java)
            AlertTone.channel(context)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_MONITOR, tr("Monitoring status"), NotificationManager.IMPORTANCE_LOW)
            )
        }

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, MonitorService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MonitorService::class.java))
        }
    }
}
