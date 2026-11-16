package com.ispmanager.app.service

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
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        I18n.current = AppPrefs(this).language
        createChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val note = ongoing(tr("Starting..."))
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ONGOING_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(ONGOING_ID, note)
        }
        if (job == null) job = scope.launch { loop() }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun loop() {
        val log = EventLog(this)
        val prefs = MonitorPrefs(this)
        var prev: Snapshot? = null
        var prevConnId: String? = null
        var failures = 0
        var unreachableSent = false

        while (scope.isActive) {
            val store = ConnectionStore(this)
            val conn = store.loadAll().firstOrNull { it.id == store.loadActiveId() }
            if (conn == null) {
                updateOngoing(tr("No router configured"))
            } else {
                if (conn.id != prevConnId) {
                    prev = null
                    prevConnId = conn.id
                }
                try {
                    val snap = Monitor.poll(RouterApi(conn))
                    val events = Monitor.diff(prev, snap)
                    log.add(events)
                    events.filter { it.kind in NOTIFY_KINDS }.forEach { notifyEvent(it) }
                    prev = snap
                    if (unreachableSent) {
                        log.add(listOf(AlertEvent(System.currentTimeMillis(), "router_up", listOf(conn.host))))
                    }
                    failures = 0
                    unreachableSent = false
                    val down = snap.sectors.count { it.isDown }
                    updateOngoing(
                        if (down > 0) tr("%s sector(s) down", down) else tr("All good · %s sectors up", snap.sectors.size)
                    )
                } catch (e: Exception) {
                    failures++
                    updateOngoing(tr("Cannot reach the router"))
                    if (failures >= 3 && !unreachableSent) {
                        unreachableSent = true
                        val ev = AlertEvent(System.currentTimeMillis(), "router_down", listOf(e.message.orEmpty().take(120)))
                        log.add(listOf(ev))
                        notifyEvent(ev)
                    }
                }
            }
            delay(prefs.intervalSec.coerceAtLeast(15) * 1000L)
        }
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun ongoing(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("ISP Manager")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent())
            .build()

    private fun updateOngoing(text: String) {
        getSystemService(NotificationManager::class.java).notify(ONGOING_ID, ongoing(text))
    }

    private fun notifyEvent(e: AlertEvent) {
        val n = NotificationCompat.Builder(this, CHANNEL_ALERTS)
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
                .notify((System.currentTimeMillis() % 100000).toInt() + 10, n)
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
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ALERTS, tr("Network alerts"), NotificationManager.IMPORTANCE_HIGH)
            )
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
