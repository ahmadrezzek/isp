package com.ispmanager.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ispmanager.app.data.CommentCodec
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
    val loading = MutableStateFlow(false)
    val message = MutableStateFlow<String?>(null)

    private var apiCache: Pair<RouterConn, RouterApi>? = null

    init {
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
        // Sectors are optional: a missing Netwatch permission must not break the client list.
        sectors.value = try {
            a.listSectors().sortedBy { it.num }
        } catch (e: Exception) {
            sectors.value
        }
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
        load(a)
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
