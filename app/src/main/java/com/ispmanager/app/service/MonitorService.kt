package com.ispmanager.app.service

import com.ispmanager.app.data.paymentTotal
import com.ispmanager.app.data.billingMoney
import com.ispmanager.app.data.hotspotTotals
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
        val log = EventLog(this)
        val prefs = MonitorPrefs(this)
        var prev: Snapshot? = null
        var prevConn: com.ispmanager.app.data.RouterConn? = null
        var prevOutside: Boolean? = null
        var monitorApi:RouterApi?=null
        var failures = 0
        var unreachableSent = false
        var lastSectorRead = 0L

        while (kotlin.coroutines.coroutineContext.isActive && prefs.enabled) {
            if(accountScope!=accountFile("widget_v2") || !account.hasActiveLicence()){stopSelf();return}
            val outside = try { com.ispmanager.app.data.AppPrefs(this).outsideNetwork } catch (e: Exception) { false }
            val conn = try {
                val store = ConnectionStore(this)
                store.loadAll().firstOrNull { it.id == store.loadActiveId() }?.takeIf { account.permitsRouter(it) }?.takeIf { !outside || !it.tunnelHost.isNullOrBlank() }?.forMode(outside)
            } catch (e: Exception) {
                null // the encrypted store can fail to open on some phones; try again next round
            }
            if (conn == null) {
                failures=0
                prev=null
                prevConn=null
                prevOutside=null
                monitorApi=null
                unreachableSent=false
                updateOngoing(tr("No router configured"))
            } else if (outside && !com.ispmanager.app.data.PhoneVpn.isUp(this)) {
                // Outside the network the router answers only through the tunnel. Do not report it as down while the tunnel is off.
                failures=0
                updateOngoing(tr("Waiting for the secure tunnel"))
            } else {
                if (conn != prevConn || outside!=prevOutside) {
                    prev = null
                    prevConn = conn
                    prevOutside = outside
                    monitorApi=RouterApi(conn)
                    failures=0
                    unreachableSent=false
                    lastSectorRead=0L
                }
                fun stillCurrent()=prefs.enabled && currentRoute(accountScope,conn,outside)
                try {
                    val api = requireNotNull(monitorApi)
                    val snap = Monitor.poll(api)
                    if(!stillCurrent()){delay(1000);continue}
                    val events = Monitor.diff(prev, snap)
                    log.add(events)
                    events.filter { it.kind in NOTIFY_KINDS }.forEach { notifyEvent(it) }
                    prev = snap
                    val total = snap.subs.size
                    val (online,offline)=widgetTotals(snap.subs.keys,snap.activeNames,snap.activeKnown,snap.disabledUsers)
                    // Reuse the live notification sample without another router request.
                    val sampled=if(prefs.liveWan && widgetRateRoute==conn && widgetRateOutside==outside)
                        widgetRate?.current(accountScope,conn.id,AppPrefs(this).wanPort,android.os.SystemClock.elapsedRealtime()) else null
                    runCatching { StatusWidget.publish(this,conn.id,online,total,offline,snap.sectors.count{it.isDown},sampled,monitor=true) }
                    if (unreachableSent) {
                        val recovered=AlertEvent(System.currentTimeMillis(),"router_up",listOf(conn.host))
                        log.add(listOf(recovered))
                        notifyEvent(recovered)
                    }
                    failures=0
                    unreachableSent=false
                    // Report/backup errors must never count as failures of the router monitor.
                    try {
                        maybeBackup(api,::stillCurrent)
                        if(stillCurrent())maybeSalesReports(api,::stillCurrent)
                    } catch(e:kotlinx.coroutines.CancellationException){throw e}
                    catch(_:Exception){}
                    if(!stillCurrent()){delay(1000);continue}
                    val elapsed=android.os.SystemClock.elapsedRealtime()
                    if ((lastSectorRead==0L || elapsed-lastSectorRead>120_000L) && !readingSectors) {
                        lastSectorRead = elapsed
                        readingSectors = true
                        val sectors = snap.sectors.filter { it.isUp }
                        scope.launch {
                            try { readSectors(sectors,conn.id,::stillCurrent) } finally { readingSectors = false }
                        }
                    }
                    val down = snap.sectors.count { it.isDown }
                    val unknown=snap.sectors.count{!it.isUp && !it.isDown}
                    updateOngoing(when{
                        down>0 -> tr("%s sector(s) down",down)
                        unknown>0 || !snap.activeKnown -> if(I18n.current==com.ispmanager.app.data.Lang.AR)"بيانات المراقبة غير مكتملة" else "Monitoring data incomplete"
                        else -> tr("All good · %s sectors up",snap.sectors.count{it.isUp})
                    })
                } catch(e:kotlinx.coroutines.CancellationException){throw e}
                catch (e: Exception) {
                    if(!stillCurrent()){delay(1000);continue}
                    if(e !is com.ispmanager.app.data.RouterUnreachable){
                        failures=0
                        updateOngoing(tr("Request failed"))
                        delay(prefs.intervalSec.coerceIn(15,3600)*1000L)
                        continue
                    }
                    failures++
                    updateOngoing(tr("Cannot reach the router"))
                    if (failures >= 3 && !unreachableSent) {
                        unreachableSent = true
                        runCatching {
                            widgetPrefs().edit().putBoolean("failed"+conn.id,true).apply()
                            StatusWidget.refresh(this)
                        }
                        val ev = AlertEvent(System.currentTimeMillis(), "router_down", listOf(conn.host))
                        log.add(listOf(ev))
                        notifyEvent(ev)
                    }
                }
            }
            delay(prefs.intervalSec.coerceIn(15,3600) * 1000L)
        }
    }

    private fun currentRoute(scopeName:String,conn:com.ispmanager.app.data.RouterConn,outside:Boolean):Boolean =
        runCatching {
            if(scopeName!=accountFile("widget_v2") || !account.hasActiveLicence() ||
                AppPrefs(this).outsideNetwork!=outside ||
                (outside && !com.ispmanager.app.data.PhoneVpn.isUp(this))) return@runCatching false
            val store=ConnectionStore(this)
            val router=store.loadAll().singleOrNull { it.id==store.loadActiveId() }
            router!=null && account.permitsRouter(router) && router.forMode(outside)==conn
        }.getOrDefault(false)

    @Volatile private var readingSectors = false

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
        val prefs = AppPrefs(this)
        if (!current() || !prefs.salesReports || !getSystemService(NotificationManager::class.java).areNotificationsEnabled()) return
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
        try {
            val cards=api.listCards()
            if(!current())return
            store.recordCards(cards)
        } catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){return}
        if(!current() || scopeName!=accountFile("report_times_"+router.id))return
        val entries=try { store.checkedEntries() } catch (_:org.json.JSONException) { return }
        if (dayDue) {
            if(!sendReport(router.name+" · "+tr("Sales of %s", dayTarget.toString()), salesLine(entries.filter { it.date == dayTarget.toString() }), 7001,scopeName))return
            times.edit().putString("day",dayTarget.toString()).apply()
        }
        if (monthDue && current()) {
            if(!sendReport(router.name+" · "+tr("Sales of month %s", monthTarget.toString()), salesLine(entries.filter { it.date.startsWith(monthTarget.toString()) }), 7002,scopeName))return
            times.edit().putString("month",monthTarget.toString()).apply()
        }
    }

    private fun salesLine(list: List<com.ispmanager.app.data.SaleEntry>): String {
        val hs = list.filter { it.kind == com.ispmanager.app.data.SaleEntry.HOTSPOT }
        val bb = list.filter { it.kind != com.ispmanager.app.data.SaleEntry.HOTSPOT }
        return tr("Hotspot: %s cards, %s", hs.size, hotspotTotals(hs)) + "\n" +
            tr("Broadband: %s payments, $%s", bb.size, billingMoney(bb.paymentTotal()).removePrefix("$"))
    }

    private fun sendReport(title: String, text: String, id: Int,tag:String):Boolean {
        val n = NotificationCompat.Builder(this, AlertTone.id(this))
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(text.replace("\n", " · "))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .build()
        val manager=getSystemService(NotificationManager::class.java)
        if(!manager.areNotificationsEnabled())return false
        return try { manager.notify(tag,id,n);true } catch (_:SecurityException){false}
    }

    /** Once a day, when the user turned it on: save a backup on the router and keep the last 7. */
    private suspend fun maybeBackup(api: RouterApi,current:()->Boolean) {
        val prefs = AppPrefs(this)
        if (!prefs.autoBackup) return
        val times=getSharedPreferences(accountFile("report_times_"+api.connection().id),0)
        if (System.currentTimeMillis() - times.getLong("backup",0L) < 23 * 3600_000L) return
        if(System.currentTimeMillis()-times.getLong("backupAttempt",0L) in 0L until 900000L)return
        try {
            com.ispmanager.app.data.BackupGate.exclusive {
                if(!current())return@exclusive
                times.edit().putLong("backupAttempt",System.currentTimeMillis()).apply()
                val name="isp-auto-"+LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                api.createBackup(name)
                if(!current())return@exclusive
                val files=api.listBackupFiles()
                if(!current() || !com.ispmanager.app.data.backupPairExists(files,name))return@exclusive
                times.edit().putLong("backup",System.currentTimeMillis()).apply()
                val old=com.ispmanager.app.data.expiredAutoBackups(files)
                if(old.any{it.name.startsWith(name+".")})return@exclusive
                for(file in old){
                    if(!current())return@exclusive
                    api.deleteFile(file.id)
                }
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
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent())
            .build()

    @Volatile private var widgetRate:WidgetRate?=null
    @Volatile private var widgetRateRoute:com.ispmanager.app.data.RouterConn?=null
    @Volatile private var widgetRateOutside:Boolean?=null

    private suspend fun speedLoop() {
        val speedScope=accountFile("widget_v2")
        val settings = MonitorPrefs(this)
        val app = AppPrefs(this)
        val power = getSystemService(android.os.PowerManager::class.java)
        val connections by lazy { ConnectionStore(this) }
        var previous: com.ispmanager.app.data.RouterConn? = null
        var api: RouterApi? = null
        var port = ""
        var expires = 0L
        while (kotlin.coroutines.coroutineContext.isActive && settings.liveWan) {
            if(speedScope!=accountFile("widget_v2") || !account.hasActiveLicence()){stopSelf();return}
            var visible:Pair<Long,Long>?=null
            val note = try {
                val outside = app.outsideNetwork
                val store = connections
                val id = store.loadActiveId()
                val router = store.loadAll().firstOrNull { it.id == id }?.takeIf { account.permitsRouter(it) }
                if (router == null) ongoing(tr("No router configured"))
                else if (outside && (router.tunnelHost.isNullOrBlank() || !com.ispmanager.app.data.PhoneVpn.isUp(this)))
                    ongoing(tr("Waiting for the secure tunnel"))
                else {
                    val conn = router.forMode(outside)
                    if (previous != conn) {
                        api = RouterApi(conn, readSeconds = 5, connectSeconds = 4)
                        previous = conn
                        expires = 0L
                    }
                    val client = requireNotNull(api)
                    val now = android.os.SystemClock.elapsedRealtime()
                    val selectedPort=app.wanPort
                    val name = selectedPort.ifBlank {
                        if (now >= expires) {
                            port = client.defaultRouteInterface().orEmpty()
                            expires = now + 60000L
                        }
                        port
                    }
                    val rate = if (name.isBlank()) null else client.trafficNow(listOf(name))[name]
                    if(speedScope!=accountFile("widget_v2"))return
                    if(!currentRoute(speedScope,conn,outside) || selectedPort!=app.wanPort) {
                        widgetRate=null
                        delay(1000)
                        continue
                    }
                    widgetRate=null
                    widgetRateRoute=conn
                    widgetRateOutside=outside
                    widgetRate=rate?.let{WidgetRate(speedScope,conn.id,selectedPort,android.os.SystemClock.elapsedRealtime(),it)}
                    if (rate == null) ongoing(tr("WAN port unavailable"))
                    else { visible=rate; speedNote(name, rate.first, rate.second) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { expires = 0L; ongoing(tr("Cannot reach the router")) }
            if(visible==null)widgetRate=null
            if (kotlin.coroutines.coroutineContext.isActive && settings.liveWan) {
                overlay.update(visible)
                getSystemService(NotificationManager::class.java).notify(ONGOING_ID, note)
            }
            delay(if (power.isInteractive) 3000L else 15000L)
        }
    }

    private fun speedNote(port: String, rx: Long, tx: Long): Notification {
        val down = wanRate(rx)
        val bmp = android.graphics.Bitmap.createBitmap(96,96,android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textAlign = android.graphics.Paint.Align.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        fun line(text: String, size: Float, y: Float) {
            paint.textSize = size
            paint.textSize = size * minOf(1f,94f / paint.measureText(text))
            canvas.drawText(text,48f,y,paint)
        }
        line(down.substringBefore(' ').removeSuffix(".0"),58f,48f)
        val unit=down.substringAfter(' ')
        val iconUnit=if(I18n.current==com.ispmanager.app.data.Lang.AR) when(unit){
            "Gb/s" -> "غيغا"
            "Mb/s" -> "ميغا"
            "Kb/s" -> "كيلو"
            else -> "بت/ث"
        } else unit
        line(iconUnit,35f,87f)
        return Notification.Builder(this, CHANNEL_MONITOR)
            .setSmallIcon(android.graphics.drawable.Icon.createWithBitmap(bmp))
            .setOngoing(true).setShowWhen(false).setOnlyAlertOnce(true)
            .setContentTitle("WAN · $port").setContentText(TrafficText.rates(rx,tx).replace("\n"," · "))
            .setStyle(Notification.BigTextStyle().bigText(TrafficText.rates(rx,tx)))
            .setContentIntent(contentIntent()).build()
    }

    private fun updateOngoing(text: String) {
        if (MonitorPrefs(this).liveWan) return
        getSystemService(NotificationManager::class.java).notify(ONGOING_ID, ongoing(text))
    }

    private fun notifyEvent(e: AlertEvent) {
        val n = NotificationCompat.Builder(this, AlertTone.id(this))
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(eventTitle(e))
            .setContentText(eventDetail(e))
            .setStyle(NotificationCompat.BigTextStyle().bigText(eventDetail(e)))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .build()
        try {
            getSystemService(NotificationManager::class.java)
                .notify("monitor-event-"+java.util.UUID.randomUUID(),0,n)
        } catch (ex: SecurityException) {
            // Notification permission was denied; the event is still in the log.
        }
    }

    companion object {
        const val CHANNEL_ALERTS = "alerts"
        const val CHANNEL_MONITOR = "monitor"
        private const val ONGOING_ID = 1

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
