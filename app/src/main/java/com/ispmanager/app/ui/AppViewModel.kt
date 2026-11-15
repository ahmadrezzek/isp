package com.ispmanager.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ispmanager.app.data.AlertEvent
import com.ispmanager.app.data.CommentCodec
import com.ispmanager.app.data.Csv
import com.ispmanager.app.data.DishWatch
import com.ispmanager.app.data.EventLog
import com.ispmanager.app.data.ImportRow
import com.ispmanager.app.data.PingResult
import com.ispmanager.app.data.Port
import com.ispmanager.app.data.ResourceInfo
import com.ispmanager.app.data.RouterFile
import com.ispmanager.app.data.ConnectionStore
import com.ispmanager.app.data.PayInfo
import com.ispmanager.app.data.Profile
import com.ispmanager.app.data.RouterApi
import com.ispmanager.app.data.RouterConn
import com.ispmanager.app.data.Sector
import com.ispmanager.app.data.SectorCodec
import com.ispmanager.app.data.Subscriber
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

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val store = ConnectionStore(app)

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

    private val eventLog = EventLog(app)
    private var apiCache: Pair<RouterConn, RouterApi>? = null
    private var portTick = 0

    init {
        events.value = eventLog.all()
        if (activeConn() != null) refresh()
    }

    fun activeConn(): RouterConn? = connections.value.firstOrNull { it.id == activeId.value }

    private fun api(): RouterApi? {
        val c = activeConn() ?: return null
        apiCache?.let { if (it.first == c) return it.second }
        return RouterApi(c).also { apiCache = c to it }
    }

    private fun exec(ok: String? = null, onDone: (() -> Unit)? = null, block: suspend (RouterApi) -> Unit) {
        val a = api()
        if (a == null) {
            message.value = "Add a router in the Router tab first."
            return
        }
        viewModelScope.launch {
            loading.value = true
            try {
                block(a)
                ok?.let { message.value = it }
                onDone?.invoke()
            } catch (e: Exception) {
                message.value = e.message ?: "Request failed"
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
    }

    fun refresh() = exec { a -> load(a) }

    // ---- subscribers -------------------------------------------------------

    fun addSubscriber(f: SubForm, onDone: () -> Unit) = exec("Subscriber added", onDone) { a ->
        a.addSecret(
            f.username.trim(), f.password, f.profile,
            CommentCodec.encode(f.toInfo(null)), !f.enabled
        )
        syncDish(a, f.username.trim(), null, f.dishIp.trim())
        load(a)
    }

    fun updateSubscriber(s: Subscriber, f: SubForm, onDone: () -> Unit) = exec("Saved", onDone) { a ->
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

    fun setPaid(s: Subscriber, year: Int, month: Int, paid: Boolean) = exec { a ->
        a.patchSecret(s.id, mapOf("comment" to CommentCodec.encode(s.info.withMonth(year, month, paid))))
        load(a)
    }

    fun setDisabled(s: Subscriber, disabled: Boolean) =
        exec(if (disabled) "Subscriber disabled" else "Subscriber enabled") { a ->
            a.patchSecret(s.id, mapOf("disabled" to disabled.toString()))
            if (disabled && s.online) a.kick(s.username)
            load(a)
        }

    fun changeProfile(s: Subscriber, profile: String) = exec("Speed changed to $profile") { a ->
        a.patchSecret(s.id, mapOf("profile" to profile))
        if (s.online) a.kick(s.username)
        load(a)
    }

    fun deleteSubscriber(s: Subscriber, onDone: () -> Unit) = exec("Subscriber deleted", onDone) { a ->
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
            message.value = "Saved, but dish monitoring failed: ${e.message}"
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
        message.value = "Dish monitoring: $added added, $updated updated."
        load(a)
    }

    // ---- bulk actions ------------------------------------------------------

    private fun bulk(list: List<Subscriber>, label: String, onDone: () -> Unit, step: suspend (RouterApi, Subscriber) -> Unit) =
        exec(null, onDone) { a ->
            var done = 0
            var failed = 0
            for (s in list) {
                try { step(a, s); done++ } catch (e: Exception) { failed++ }
            }
            message.value = "$label: $done done" + if (failed > 0) ", $failed failed" else ""
            load(a)
        }

    fun bulkDisable(list: List<Subscriber>, disabled: Boolean, onDone: () -> Unit) =
        bulk(list, if (disabled) "Disabled" else "Enabled", onDone) { a, s ->
            a.patchSecret(s.id, mapOf("disabled" to disabled.toString()))
            if (disabled && s.online) a.kick(s.username)
        }

    fun bulkProfile(list: List<Subscriber>, profile: String, onDone: () -> Unit) =
        bulk(list, "Speed set to $profile", onDone) { a, s ->
            a.patchSecret(s.id, mapOf("profile" to profile))
            if (s.online) a.kick(s.username)
        }

    fun bulkPaid(list: List<Subscriber>, year: Int, month: Int, paid: Boolean, onDone: () -> Unit) =
        bulk(list, if (paid) "Marked paid" else "Marked unpaid", onDone) { a, s ->
            a.patchSecret(s.id, mapOf("comment" to CommentCodec.encode(s.info.withMonth(year, month, paid))))
        }

    fun bulkSector(list: List<Subscriber>, sector: Int, onDone: () -> Unit) =
        bulk(list, "Moved to Sector $sector", onDone) { a, s ->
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
        message.value = "Import: $created added, $duplicate already existed, $failed failed, $skippedLines lines skipped."
        load(a)
    }

    // ---- ping from the router ----------------------------------------------

    fun ping(host: String, onResult: (PingResult?, String?) -> Unit) {
        val a = api() ?: return onResult(null, "No router selected.")
        viewModelScope.launch {
            try {
                onResult(a.ping(host), null)
            } catch (e: Exception) {
                onResult(null, e.message ?: "Ping failed")
            }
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
            portError.value = e.message ?: "Cannot read ports"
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
            portError.value = e.message ?: "Cannot read ports"
        }
    }

    // ---- backup, events ------------------------------------------------------

    fun createBackup() = exec("Backup saved on the router") { a ->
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

    // ---- profiles ----------------------------------------------------------

    fun saveProfile(p: Profile) = exec("Profile saved") { a ->
        if (p.id.isBlank()) a.addProfile(p) else a.updateProfile(p)
        load(a)
    }

    fun deleteProfile(p: Profile) = exec("Profile deleted") { a ->
        a.deleteProfile(p.id)
        load(a)
    }

    // ---- sectors -----------------------------------------------------------

    fun saveSector(
        id: String?, num: Int, host: String, name: String, location: String,
        band: String, brand: String, az: Int?, max: Int, interval: String,
        onDone: () -> Unit
    ) = exec("Sector saved", onDone) { a ->
        val comment = SectorCodec.encode(num, name, location, band, brand, az, max)
        if (id == null) a.addSector(host, interval, comment)
        else a.updateSector(id, host, interval, comment)
        load(a)
    }

    fun deleteSector(sector: Sector, onDone: () -> Unit) = exec("Sector deleted", onDone) { a ->
        a.deleteSector(sector.id)
        load(a)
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
                onResult(false, e.message ?: "Connection failed", null)
            }
        }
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
        apiCache = null
        subscribers.value = emptyList()
        profiles.value = emptyList()
        sectors.value = emptyList()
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
            apiCache = null
            subscribers.value = emptyList()
            profiles.value = emptyList()
            sectors.value = emptyList()
            if (next != null) refresh()
        }
    }
}
