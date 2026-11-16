package com.ispmanager.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ispmanager.app.data.AlertEvent
import com.ispmanager.app.data.AppPrefs
import com.ispmanager.app.data.CommentCodec
import com.ispmanager.app.data.ConnectionStore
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
import com.ispmanager.app.data.UsageStore
import com.ispmanager.app.data.WidgetState
import com.ispmanager.app.data.PayKind
import com.ispmanager.app.data.payStatus
import com.ispmanager.app.service.StatusWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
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
    val enabled: Boolean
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
            months = existing?.months ?: emptyMap()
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

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val store = ConnectionStore(app)
    private val appPrefs = AppPrefs(app)
    private val eventLog = EventLog(app)
    private val activityLog = ActivityLog(app)
    private val usageStore = UsageStore(app)
    private val qualityStore = QualityStore(app)
    private val widget = WidgetState(app)
    private val application = app

    val language = MutableStateFlow(appPrefs.language)
    val theme = MutableStateFlow(appPrefs.theme)
    val fontSize = MutableStateFlow(appPrefs.fontSize)
    val lockEnabled = MutableStateFlow(appPrefs.lockEnabled)
    val autoBackup = MutableStateFlow(appPrefs.autoBackup)
    val cutoffDays = MutableStateFlow(appPrefs.cutoffDays)
    val reminder = MutableStateFlow(appPrefs.reminder)
    val undo = MutableStateFlow<UndoAction?>(null)
    val activity = MutableStateFlow<List<ActivityEntry>>(activityLog.all())
    val security = MutableStateFlow<SecurityInfo?>(null)
    val connections = MutableStateFlow(store.loadAll())
    val activeId = MutableStateFlow(store.loadActiveId())
    val subscribers = MutableStateFlow<List<Subscriber>>(emptyList())
    val profiles = MutableStateFlow<List<Profile>>(emptyList())
    val sectors = MutableStateFlow<List<Sector>>(emptyList())
    val dishes = MutableStateFlow<List<DishWatch>>(emptyList())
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

    init {
        I18n.current = appPrefs.language
        events.value = eventLog.all()
        if (activeConn() != null) refresh()
    }

    // ---- language ------------------------------------------------------------

    fun setLanguage(l: Lang) {
        I18n.current = l
        appPrefs.language = l
        language.value = l
    }

    fun setTheme(v: Int) { appPrefs.theme = v; theme.value = v }
    fun setFontSize(v: Int) { appPrefs.fontSize = v; fontSize.value = v }
    fun setLock(v: Boolean) { appPrefs.lockEnabled = v; lockEnabled.value = v }
    fun setAutoBackup(v: Boolean) { appPrefs.autoBackup = v; autoBackup.value = v }
    fun setCutoffDays(v: Int) { appPrefs.cutoffDays = v; cutoffDays.value = v }
    fun setReminder(v: String) { appPrefs.reminder = v; reminder.value = v }

    // ---- activity log and undo ------------------------------------------------

    fun logAct(text: String) {
        activityLog.add(text)
        activity.value = activityLog.all()
    }

    fun clearActivity() {
        activityLog.clear()
        activity.value = emptyList()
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
            logAct(tr("Undone: %s", u.label))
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
        logAct(if (days == null) tr("%s: extension removed", s.label) else tr("%s: extended by %s days", s.label, days))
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

    fun usageDays(user: String, days: Int = 14) = usageStore.userDays(user, days)
    fun monthUsage() = usageStore.monthTotals()
    fun hasUsage() = usageStore.hasData()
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

    fun loadSecurity() = exec { a -> security.value = a.securityInfo() }

    // ---- plumbing --------------------------------------------------------------

    fun activeConn(): RouterConn? = connections.value.firstOrNull { it.id == activeId.value }

    private fun api(): RouterApi? {
        val c = activeConn() ?: return null
        apiCache?.let { if (it.first == c) return it.second }
        return RouterApi(c).also { apiCache = c to it }
    }

    private fun exec(ok: String? = null, onDone: (() -> Unit)? = null, block: suspend (RouterApi) -> Unit) {
        val a = api()
        if (a == null) {
            message.value = tr("Add a router in the router settings first.")
            return
        }
        viewModelScope.launch {
            loading.value = true
            try {
                block(a)
                ok?.let { message.value = it }
                onDone?.invoke()
            } catch (e: Exception) {
                message.value = e.message ?: tr("Request failed")
            } finally {
                loading.value = false
            }
        }
    }

    private suspend fun load(a: RouterApi) {
        val secrets = a.listSecrets()
        val active = a.listActive().associateBy { it.optString("name") }
        profiles.value = a.listProfiles()
        // Netwatch is optional: a missing permission must not break the client list.
        try {
            val (sec, dish) = a.watchLists()
            sectors.value = sec.sortedBy { it.num }
            dishes.value = dish
        } catch (e: Exception) {
            // keep the previous values
        }
        events.value = eventLog.all()
        subscribers.value = secrets.map { o ->
            val name = o.optString("name")
            val act = active[name]
            Subscriber(
                id = o.optString(".id"),
                username = name,
                profile = o.optString("profile"),
                disabled = o.optString("disabled") == "true",
                rawComment = o.optString("comment"),
                info = CommentCodec.parse(o.optString("comment")),
                online = act != null,
                address = act?.optString("address").orEmpty(),
                uptime = act?.optString("uptime").orEmpty()
            )
        }.sortedBy { it.label.lowercase() }
        widget.save(subscribers.value.count { it.online }, subscribers.value.size, sectors.value.count { it.isDown })
        StatusWidget.refresh(application)
    }

    fun refresh() = exec { a -> load(a) }

    /** Refresh without the loading bar, used by the dashboard timer. */
    fun refreshQuiet() {
        val a = api() ?: return
        viewModelScope.launch {
            try { load(a) } catch (e: Exception) { /* the next tick tries again */ }
        }
    }

    // ---- subscribers -------------------------------------------------------

    fun addSubscriber(f: SubForm, onDone: () -> Unit) = exec(tr("Subscriber added"), onDone) { a ->
        logAct(tr("%s: added", f.name.ifBlank { f.username }))
        a.addSecret(
            f.username.trim(), f.password, f.profile,
            CommentCodec.encode(f.toInfo(null)), !f.enabled
        )
        syncDish(a, f.username.trim(), null, f.dishIp.trim())
        load(a)
    }

    fun updateSubscriber(s: Subscriber, f: SubForm, onDone: () -> Unit) = exec(tr("Saved"), onDone) { a ->
        val fields = mutableMapOf(
            "name" to f.username.trim(),
            "profile" to f.profile,
            "comment" to CommentCodec.encode(f.toInfo(s.info)),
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

    fun setPaid(s: Subscriber, year: Int, month: Int, paid: Boolean) = exec(tr("Payment updated")) { a ->
        offerUndo(tr("Payment of %s", s.label), listOf(s))
        logAct(if (paid) tr("%s: month %s marked paid", s.label, month) else tr("%s: month %s marked unpaid", s.label, month))
        a.patchSecret(s.id, mapOf("comment" to CommentCodec.encode(s.info.withMonth(year, month, paid))))
        load(a)
    }

    fun setDisabled(s: Subscriber, disabled: Boolean) =
        exec(if (disabled) tr("Subscriber disabled") else tr("Subscriber enabled")) { a ->
            offerUndo(tr("Account of %s", s.label), listOf(s))
            logAct(if (disabled) tr("%s: disabled", s.label) else tr("%s: enabled", s.label))
            a.patchSecret(s.id, mapOf("disabled" to disabled.toString()))
            if (disabled && s.online) a.kick(s.username)
            load(a)
        }

    fun changeProfile(s: Subscriber, profile: String) = exec(tr("Speed changed to %s", profile)) { a ->
        offerUndo(tr("Speed of %s", s.label), listOf(s))
        logAct(tr("%s: speed %s -> %s", s.label, s.profile, profile))
        a.patchSecret(s.id, mapOf("profile" to profile))
        if (s.online) a.kick(s.username)
        load(a)
    }

    fun restartConnection(s: Subscriber) = exec(tr("Connection restarted")) { a ->
        a.kick(s.username)
        load(a)
    }

    fun deleteSubscriber(s: Subscriber, onDone: () -> Unit) = exec(tr("Subscriber deleted"), onDone) { a ->
        logAct(tr("%s: deleted", s.label))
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
        load(a)
    }

    // ---- bulk actions ------------------------------------------------------

    private fun bulk(list: List<Subscriber>, label: String, onDone: () -> Unit, step: suspend (RouterApi, Subscriber) -> Unit) =
        exec(null, onDone) { a ->
            var done = 0
            var failed = 0
            offerUndo(label, list)
            logAct(tr("%s: %s subscribers", label, list.size))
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
                var info = PayInfo(r.name, r.phone, r.day, r.fee, r.sector, r.dishIp)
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

    // ---- profiles ----------------------------------------------------------

    fun saveProfile(p: Profile) = exec(tr("Profile saved")) { a ->
        if (p.id.isBlank()) a.addProfile(p) else a.updateProfile(p)
        load(a)
    }

    fun deleteProfile(p: Profile) = exec(tr("Profile deleted")) { a ->
        a.deleteProfile(p.id)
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
        return try { a.defaultRouteInterface() } catch (e: Exception) { null }
            ?: try { a.listPorts().firstOrNull { it.type == "ether" && it.running }?.name } catch (e: Exception) { null }
    }

    fun chosenWan(): String = appPrefs.wanPort

    fun setWanPort(name: String) {
        appPrefs.wanPort = name
        wanName.value = null
        wanHistory.value = emptyList()
    }

    /** First load of the dashboard; after that call [tickDashboard] every couple of seconds. */
    suspend fun loadDashboard() {
        wanHistory.value = emptyList()
        wanName.value = null
        dashTick = 0
        tickDashboard()
    }

    suspend fun tickDashboard() {
        val a = api() ?: return
        try {
            if (wanName.value == null) wanName.value = resolveWan(a)
            val wan = wanName.value
            if (wan != null) {
                val t = a.trafficNow(listOf(wan))[wan]
                // On the WAN port, rx is what comes in from the provider (download).
                if (t != null) wanHistory.value = (wanHistory.value + (t.first to t.second)).takeLast(40)
            }
            if (dashTick % 5 == 0) {
                resource.value = a.resources()
                updateTopUsers(a)
            }
            dashError.value = null
        } catch (e: Exception) {
            dashError.value = e.message ?: tr("Request failed")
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
        } catch (e: Exception) {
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
            refresh()
        }
    }

    fun setActive(id: String) {
        activeId.value = id
        store.saveActiveId(id)
        clearRouterData()
        refresh()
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
            if (next != null) refresh()
        }
    }
}
