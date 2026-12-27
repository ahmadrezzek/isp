package com.ispmanager.app.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class SshCreds(val user: String, val password: String, val port: Int = 22)

/** SSH logins of the sector radios, stored encrypted on the phone only. */
internal fun sectorSuffix(id:String?,legacy:String?):String = when {
    id.isNullOrBlank() -> "_inactive"
    id==legacy -> ""
    else -> "_router_"+java.util.UUID.nameUUIDFromBytes(id.toByteArray())
}

internal fun legacySectorOwner(id:String?,known:List<String>)=known.singleOrNull()?.takeIf{it==id}.orEmpty()

internal class SectorData(context:Context,id:String?,known:List<String>) {
    private val suffix=synchronized(SectorData::class.java){
        val prefs=context.getSharedPreferences(context.accountFile("sector_scope"),0)
        if(!prefs.contains("legacy")){
            // Never guess which of several routers owns the old host-only credentials.
            val owner=legacySectorOwner(id,known)
            prefs.edit().putString("legacy",owner).apply()
        }
        sectorSuffix(id,prefs.getString("legacy",null))
    }
    val secrets=SectorSecrets(context,suffix)
    val reports=SectorReportStore(context,suffix,secrets)
}

class SectorSecrets internal constructor(context: Context,suffix:String) {
    private val prefs = EncryptedSharedPreferences.create(
        context, context.accountFile("sector_ssh"+suffix),
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun get(host: String): SshCreds? {
        val u = prefs.getString("u:$host", null) ?: return null
        return SshCreds(u, prefs.getString("p:$host", "") ?: "", prefs.getInt("port:$host", 22))
    }

    fun put(host: String, c: SshCreds) {
        prefs.edit().putString("u:$host", c.user).putString("p:$host", c.password).putInt("port:$host", c.port).apply()
    }

    fun remove(host: String) {
        prefs.edit().remove("u:$host").remove("p:$host").remove("port:$host").remove("fp:$host").apply()
    }

    internal fun radioPassword(host:String)=prefs.getString("radio:$host","").orEmpty()
    internal fun saveRadioPassword(host:String,value:String){
        prefs.edit().putString("radio:$host",value).apply()
    }

    fun fingerprint(host: String): String? = prefs.getString("fp:$host", null)
    fun setFingerprint(host: String, fp: String) = prefs.edit().putString("fp:$host", fp).apply()
}

data class Station(
    val mac: String,
    val name: String,
    val ip: String,
    val signal: Int?,
    val ccq: Int?,
    val txRate: String,
    val rxRate: String,
    val uptimeSec: Long,
    val distance: String,
    val platform: String
)

data class SectorReport(
    val time: Long,
    val vendor: String,
    val deviceName: String,
    val ssid: String,
    val password: String,
    val frequency: String,
    val channelWidth: String,
    val mode: String,
    val stations: List<Station>,
    /** Processor load of the radio in percent, when it could be read. */
    val cpu: Int? = null,
    val uptimeSec: Long = 0,
    /** How many stations were connected in the last readings: time to count. */
    val history: List<Pair<Long, Int>> = emptyList()
)

class SectorReportStore internal constructor(context: Context,suffix:String,private val secrets:SectorSecrets) {
    private val file = File(context.filesDir, context.accountFile("sector_reports"+suffix)+".json")

    @Synchronized
    private fun read(): JSONObject = try {
        if (file.exists()) JSONObject(file.readText()) else JSONObject()
    } catch (e: Exception) { JSONObject() }

    @Synchronized
    fun all(): Map<String, SectorReport> = synchronized(SectorReportStore::class.java) {
        val root = read()
        val out = mutableMapOf<String, SectorReport>()
        for (k in root.keys()) {
            try { val obj=root.getJSONObject(k);out[k] = fromJson(obj).copy(password=if(obj.has("pw"))obj.optString("pw") else secrets.radioPassword(k)) } catch (e: Exception) { /* skip */ }
        }
        out
    }

    @Synchronized
    fun save(host: String, r: SectorReport) = synchronized(SectorReportStore::class.java) {
        val root = read()
        val prev = root.optJSONObject(host)?.let { try { fromJson(it).history } catch (e: Exception) { emptyList() } } ?: emptyList()
        val merged = r.copy(history = (prev + (r.time to r.stations.size)).takeLast(200))
        secrets.saveRadioPassword(host,r.password)
        root.put(host, toJson(merged))
        file.writeText(root.toString())
    }

    @Synchronized
    fun remove(host: String) = synchronized(SectorReportStore::class.java) {
        secrets.saveRadioPassword(host,"")
        val root = read(); root.remove(host); file.writeText(root.toString())
    }

    private fun toJson(r: SectorReport) = JSONObject()
        .put("t", r.time).put("v", r.vendor).put("dn", r.deviceName).put("ssid", r.ssid)
        .put("f", r.frequency).put("w", r.channelWidth).put("m", r.mode)
        .put("cpu", r.cpu ?: JSONObject.NULL).put("ut", r.uptimeSec)
        .put("h", JSONArray().also { a -> r.history.forEach { a.put(JSONArray().put(it.first).put(it.second)) } })
        .put("s", JSONArray().also { a ->
            r.stations.forEach {
                a.put(JSONObject().put("mac", it.mac).put("n", it.name).put("ip", it.ip)
                    .put("sig", it.signal ?: JSONObject.NULL).put("ccq", it.ccq ?: JSONObject.NULL)
                    .put("tx", it.txRate).put("rx", it.rxRate).put("up", it.uptimeSec).put("d", it.distance).put("pf", it.platform))
            }
        })

    private fun fromJson(o: JSONObject): SectorReport {
        val st = o.optJSONArray("s") ?: JSONArray()
        val h = o.optJSONArray("h") ?: JSONArray()
        return SectorReport(
            time = o.optLong("t"), vendor = o.optString("v"), deviceName = o.optString("dn"),
            ssid = o.optString("ssid"), password = o.optString("pw"),
            frequency = o.optString("f"), channelWidth = o.optString("w"), mode = o.optString("m"),
            stations = (0 until st.length()).map {
                val s = st.getJSONObject(it)
                Station(
                    s.optString("mac"), s.optString("n"), s.optString("ip"),
                    if (s.isNull("sig")) null else s.optInt("sig"), if (s.isNull("ccq")) null else s.optInt("ccq"),
                    s.optString("tx"), s.optString("rx"), s.optLong("up"), s.optString("d"), s.optString("pf")
                )
            },
            cpu = if (o.isNull("cpu")) null else o.optInt("cpu"),
            uptimeSec = o.optLong("ut"),
            history = (0 until h.length()).map { h.getJSONArray(it).let { p -> p.getLong(0) to p.getInt(1) } }
        )
    }
}

/** Reads a sector radio over SSH. Ubiquiti airOS and MikroTik are supported; each has its own commands. */
object SectorSsh {
    private const val KEY_CHANGED = "The radio's SSH key changed. Remove the saved login and set it again if this is expected."

    /**
     * Opens and connects a jsch [Session] to [host], with the cipher/kex setup old radios need
     * and trust-on-first-use fingerprint pinning. Shared by [exec] and by [HotspotPagePush]'s
     * SFTP fallback, so both speak to a device the same way. Caller disconnects the session.
     */
    internal fun openSession(host: String, c: SshCreds, secrets: SectorSecrets?, connectMs: Int? = null): Session {
        val jsch = JSch()
        val pinned = secrets?.fingerprint(host)
        val keys = pinned?.let { PinnedRadioKeys(jsch, it) }
        if (keys != null) jsch.setHostKeyRepository(keys)
        val session = jsch.getSession(c.user, host, c.port)
        session.setPassword(c.password)
        session.setConfig("StrictHostKeyChecking", if (pinned == null) "no" else "yes")
        // Old radios only speak older algorithms, so they are allowed on this local link.
        session.setConfig("server_host_key", "ssh-ed25519,ecdsa-sha2-nistp256,rsa-sha2-512,rsa-sha2-256,ssh-rsa,ssh-dss")
        session.setConfig("kex", "curve25519-sha256,ecdh-sha2-nistp256,diffie-hellman-group14-sha256,diffie-hellman-group14-sha1,diffie-hellman-group-exchange-sha256,diffie-hellman-group-exchange-sha1,diffie-hellman-group1-sha1")
        session.setConfig("cipher.s2c", "aes128-ctr,aes256-ctr,aes128-cbc,aes256-cbc,3des-cbc")
        session.setConfig("cipher.c2s", "aes128-ctr,aes256-ctr,aes128-cbc,aes256-cbc,3des-cbc")
        session.setConfig("mac.s2c", "hmac-sha2-256,hmac-sha1")
        session.setConfig("mac.c2s", "hmac-sha2-256,hmac-sha1")
        session.setConfig("PreferredAuthentications", "password,keyboard-interactive")
        try {
            session.connect(connectMs ?: 8000)
        } catch (e: Exception) {
            session.disconnect()
            if (keys?.rejected == true) throw IllegalStateException(KEY_CHANGED)
            throw e
        }
        // Trust on first use: the device's key is remembered and must not change.
        val fp = session.hostKey.getFingerPrint(jsch)
        if (secrets != null) {
            val known = secrets.fingerprint(host)
            if (known == null) secrets.setFingerprint(host, fp)
            else if (known != fp) {
                session.disconnect()
                throw IllegalStateException(KEY_CHANGED)
            }
        }
        return session
    }

    internal fun exec(host: String, c: SshCreds, secrets: SectorSecrets?, command: String, connectMs: Int? = null): String {
        val session = openSession(host, c, secrets, connectMs)
        try {
            val ch = session.openChannel("exec") as ChannelExec
            ch.setCommand(command)
            val input = ch.inputStream
            ch.connect(5000)
            val out = StringBuilder()
            val buf = ByteArray(4096)
            val end = System.currentTimeMillis() + 20000
            while (System.currentTimeMillis() < end) {
                while (input.available() > 0) {
                    val n = input.read(buf, 0, buf.size)
                    if (n < 0) break
                    out.append(String(buf, 0, n))
                }
                if (ch.isClosed) { if (input.available() > 0) continue; break }
                Thread.sleep(100)
            }
            ch.disconnect()
            return out.toString()
        } finally {
            session.disconnect()
        }
    }

    suspend fun fetch(host: String, brand: String, c: SshCreds, secrets: SectorSecrets): SectorReport = withContext(Dispatchers.IO) {
        when (brand.lowercase()) {
            "ubiquiti" -> ubiquiti(host, c, secrets)
            "mikrotik" -> mikrotik(host, c, secrets)
            else -> throw IllegalStateException("Reading this brand over SSH is not supported yet. Set the brand to Ubiquiti or MikroTik.")
        }
    }

    private fun kv(text: String): Map<String, String> {
        val m = mutableMapOf<String, String>()
        for (r in Regex("([A-Za-z0-9_.\\[\\]-]+)=([^,\\r\\n]*)").findAll(text)) m.putIfAbsent(r.groupValues[1], r.groupValues[2].trim())
        return m
    }

    private fun section(all: String, tag: String): String {
        val a = all.indexOf("##$tag")
        if (a < 0) return ""
        val s = all.indexOf('\n', a) + 1
        val e = all.indexOf("##", s).let { if (it < 0) all.length else it }
        return all.substring(s, e)
    }

    /** Two "cpu ..." lines of /proc/stat taken a second apart give the busy share. */
    private fun cpuPercent(text: String): Int? {
        val rows = text.lines().filter { it.startsWith("cpu") }.map { l ->
            l.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        }.filter { it.size >= 4 }
        if (rows.size < 2) return null
        val total = rows[1].sum() - rows[0].sum()
        val idle = (rows[1][3] + rows[1].getOrElse(4) { 0 }) - (rows[0][3] + rows[0].getOrElse(4) { 0 })
        if (total <= 0) return null
        return (100.0 * (total - idle) / total).toInt().coerceIn(0, 100)
    }

    private fun ubiquiti(host: String, c: SshCreds, secrets: SectorSecrets): SectorReport {
        val out = exec(
            host, c, secrets,
            "echo '##MCA'; mca-status; echo '##STA'; wstalist; echo '##CFG'; cat /tmp/system.cfg; " +
                "echo '##UP'; cat /proc/uptime; echo '##CPU'; head -1 /proc/stat; sleep 1; head -1 /proc/stat"
        )
        val mca = kv(section(out, "MCA"))
        val cfg = kv(section(out, "CFG").replace('\n', ','))
        val stations = mutableListOf<Station>()
        try {
            val txt = section(out, "STA").trim()
            val arr = JSONArray(txt.substring(txt.indexOf('[')))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val remote = o.optJSONObject("remote")
                val rate = { k: String -> o.opt(k)?.toString().orEmpty() }
                stations += Station(
                    mac = o.optString("mac"),
                    name = o.optString("name").ifBlank { remote?.optString("hostname").orEmpty() },
                    ip = o.optString("lastip").ifBlank { remote?.optString("ipaddr").orEmpty().trim('[', ']', '"') },
                    signal = if (o.has("signal")) o.optInt("signal") else null,
                    ccq = if (o.has("ccq")) o.optInt("ccq") else null,
                    txRate = rate("tx"), rxRate = rate("rx"),
                    uptimeSec = o.optLong("uptime"),
                    distance = rate("distance"),
                    platform = remote?.optString("platform").orEmpty()
                )
            }
        } catch (e: Exception) {
            // No station list (client mode or a different firmware): the rest of the report is still useful.
        }
        val psk = cfg.entries.firstOrNull { it.key.endsWith(".psk") && it.value.isNotBlank() }?.value.orEmpty()
        val freq = mca["frequency"] ?: mca["freq"] ?: cfg["radio.1.freq"] ?: ""
        return SectorReport(
            time = System.currentTimeMillis(), vendor = "Ubiquiti",
            deviceName = mca["deviceName"] ?: cfg["resolv.host.1.name"] ?: "",
            ssid = mca["essid"] ?: cfg["wireless.1.ssid"] ?: "",
            password = psk,
            frequency = freq,
            channelWidth = mca["channelWidth"] ?: mca["chanbw"] ?: cfg["radio.1.chanbw"] ?: "",
            mode = mca["wlanOpmode"] ?: cfg["radio.1.mode"] ?: "",
            stations = stations,
            cpu = cpuPercent(section(out, "CPU")),
            uptimeSec = section(out, "UP").trim().substringBefore(" ").substringBefore(".").toLongOrNull() ?: 0
        )
    }

    private fun mikrotik(host: String, c: SshCreds, secrets: SectorSecrets): SectorReport {
        val out = exec(
            host, c, secrets,
            ":put \"##ID\"; /system identity print; " +
                ":put \"##WL\"; :do { /interface wireless print detail without-paging } on-error={ :do { /interface wifi print detail without-paging } on-error={} }; " +
                ":put \"##SEC\"; :do { /interface wireless security-profiles print detail without-paging } on-error={}; " +
                ":put \"##RES\"; /system resource print; " +
                ":put \"##REG\"; :do { /interface wireless registration-table print detail without-paging } on-error={ :do { /interface wifi registration-table print detail without-paging } on-error={} }"
        )
        val id = kv(section(out, "ID").replace("name:", "name="))
        val wl = kv(section(out, "WL").replace(Regex("\\s+(?=[a-z-]+=)"), ","))
        val sec = kv(section(out, "SEC").replace(Regex("\\s+(?=[a-z-]+=)"), ","))
        val regText = section(out, "REG")
        val stations = regText.split(Regex("\\n\\s*\\n|(?m)^\\s*\\d+\\s")).mapNotNull { block ->
            val m = kv(block.replace(Regex("\\s+(?=[a-z-]+=)"), ","))
            val mac = m["mac-address"] ?: return@mapNotNull null
            val sig = (m["signal-strength"] ?: m["signal"])?.let { Regex("-?\\d+").find(it)?.value?.toIntOrNull() }
            Station(
                mac, m["radio-name"] ?: m["comment"].orEmpty(), m["last-ip"].orEmpty(), sig,
                m["tx-ccq"]?.trim('%')?.toIntOrNull(), m["tx-rate"].orEmpty(), m["rx-rate"].orEmpty(),
                rosSeconds(m["uptime"].orEmpty()), "", m["interface"].orEmpty()
            )
        }
        return SectorReport(
            time = System.currentTimeMillis(), vendor = "MikroTik",
            deviceName = id["name"] ?: Regex("name:\\s*(\\S+)").find(section(out, "ID"))?.groupValues?.get(1).orEmpty(),
            ssid = wl["ssid"] ?: "",
            password = sec["wpa2-pre-shared-key"] ?: sec["wpa-pre-shared-key"] ?: sec["passphrase"] ?: "",
            frequency = wl["frequency"] ?: wl["channel.frequency"] ?: "",
            channelWidth = wl["channel-width"] ?: wl["channel.width"] ?: "",
            mode = wl["mode"] ?: "",
            stations = stations,
            cpu = Regex("cpu-load:\\s*(\\d+)").find(section(out, "RES"))?.groupValues?.get(1)?.toIntOrNull(),
            uptimeSec = rosSeconds(Regex("uptime:\\s*(\\S+)").find(section(out, "RES"))?.groupValues?.get(1).orEmpty())
        )
    }
}

// JSch calls check during key exchange, before user authentication.
// A session has one target. Never fall back to a different known-host entry.
internal class PinnedRadioKeys(private val client:JSch, private val expected:String) :
    HostKeyRepository by client.hostKeyRepository {
    var rejected=false
        private set

    override fun check(host:String, key:ByteArray):Int {
        val actual=runCatching { HostKey(host,key).getFingerPrint(client) }.getOrNull()
        rejected=expected.isBlank() || actual!=expected
        return if(rejected) HostKeyRepository.CHANGED else HostKeyRepository.OK
    }
}
