package com.ispmanager.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

open class RouterException(message: String, val code: Int = 0, val endpoint:String="") : Exception(message)

/** The router did not answer at all (no connection, timeout, TLS failure), as opposed to answering with an error. */
class RouterUnreachable(message: String) : RouterException(message)

/** What the router says about itself. [serial] is null on routers without a serial (for example a virtual one). */
data class RouterIdentity(val serial: String?, val model: String, val version: String)

/** A TLS identity must be verified out of band before any authenticated REST request is sent. */
internal class RouterTlsFailure(message:String):RouterException(message)
internal class VerifyHttps(val host:String,val port:Int,val fingerprint:String,val previous:String?) :
    RouterException(tr("Verify the router HTTPS certificate fingerprint before retrying."))

internal fun certificatePinMatches(expected:String?,actual:String?):Boolean {
    val pin=expected?.replace(":", "")?.lowercase() ?: return false
    return pin.matches(Regex("[a-f0-9]{64}")) && pin==actual?.replace(":", "")?.lowercase()
}

/** RouterOS often uses a self-signed certificate. An exact, explicitly approved SHA-256 pin
 * identifies the device, including when the same router is reached through its WireGuard IP. */
class PinningTrustManager(private val pinned: String?) : X509TrustManager {
    @Volatile var seen: String? = null
        private set
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) { throw CertificateException("Client certificates not supported") }
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val cert=chain.firstOrNull() ?: throw CertificateException("No router certificate")
        val fp=fingerprint(cert)
        seen=fp
        // Reject first contact and any changed certificate during TLS; no HTTP bytes can be sent.
        if(!certificatePinMatches(pinned,fp)) throw CertificateException("Router certificate not verified")
        cert.checkValidity()
    }
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    companion object {
        fun fingerprint(cert: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString(":") { "%02X".format(it) }
    }
}

/** Thin wrapper over the RouterOS v7 REST API (/rest). */
class RouterApi(
    private val conn: RouterConn,
    /** Seconds to wait for an answer. The setup wizard waits longer: signing a certificate can take a while. */
    readSeconds: Long = 20,
    connectSeconds: Long = 8,
    private val routeCurrent: () -> Boolean = { true },
    private val allowPlainHttp:Boolean=false
) {
    private val trust = PinningTrustManager(conn.certFingerprint)
    private val base = "${if (conn.useHttps) "https" else "http"}://${conn.host}:${conn.port}/rest"

    val seenFingerprint: String? get() = trust.seen

    /** The connection this object was made with. */
    fun connection(): RouterConn = conn
    internal fun ensureCurrentRoute(){if(!routeCurrent())throw kotlinx.coroutines.CancellationException("Router route changed")}

    private val client: OkHttpClient = OkHttpClient.Builder().apply {
        followRedirects(false)
        // Router writes may have succeeded before the connection dropped. Never replay them automatically.
        retryOnConnectionFailure(false)
        connectTimeout(connectSeconds, TimeUnit.SECONDS)
        readTimeout(readSeconds, TimeUnit.SECONDS)
        writeTimeout(20, TimeUnit.SECONDS)
        if (conn.useHttps) {
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf<TrustManager>(trust), null)
            sslSocketFactory(ctx.socketFactory, trust)
            hostnameVerifier { _, _ -> true }
        }
    }.build()

    private val json = "application/json".toMediaType()

    internal suspend fun call(method: String, path: String, body: JSONObject? = null): String =
        withContext(Dispatchers.IO) {
            // A route change invalidates this API instance; no subsequent writes may use it.
            ensureCurrentRoute()
            if (!conn.useHttps && !(allowPlainHttp && (privateSetupHost(conn.host) || conn.host=="127.0.0.1")))
                throw RouterException(tr("Unencrypted setup requires approval and a private network address."))
            val requestBody = when {
                body != null -> body.toString().toRequestBody(json)
                method == "GET" || method == "DELETE" -> null
                else -> "{}".toRequestBody(json)
            }
            val request = Request.Builder()
                .url(base + path)
                .header("Authorization", Credentials.basic(conn.username, conn.password))
                .method(method, requestBody)
                .build()
            try {
                client.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) throw RouterException(errorText(response.code, text), response.code,setupEndpoint(path))
                    text
                }
            } catch (e: RouterException) {
                throw e
            } catch (e: IOException) {
                val fp=trust.seen
                if(conn.useHttps && fp!=null && !certificatePinMatches(conn.certFingerprint,fp))
                    throw VerifyHttps(conn.host,conn.port,fp,conn.certFingerprint)
                if(conn.useHttps && e is javax.net.ssl.SSLException && (fp!=null || !conn.certFingerprint.isNullOrBlank()))
                    throw RouterTlsFailure(tr("Router TLS verification failed. Check the certificate and device clock."))
                throw RouterUnreachable(tr("Cannot reach the router: %s", e.message ?: e.javaClass.simpleName))
            }
        }

    private fun errorText(code: Int, body: String): String {
        val detail = try {
            val o = JSONObject(body)
            o.optString("detail").ifBlank { o.optString("message") }
        } catch (e: Exception) {
            ""
        }
        return when (code) {
            401 -> tr("Wrong username or password (401).")
            403 -> tr("This user has no permission for that action (403).")
            else -> if (detail.isNotBlank()) tr("Router error %s: %s", code, detail) else tr("Router error %s.", code)
        }
    }

    internal fun objects(text: String): List<JSONObject> {
        val arr = JSONArray(text)
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    suspend fun systemSummary(): String {
        val o = JSONObject(call("GET", "/system/resource"))
        val board = o.optString("board-name", "RouterOS")
        val version = o.optString("version")
        val cpu = o.optString("cpu-load")
        return "$board · v$version · CPU $cpu%"
    }

    // ---- PPP secrets -------------------------------------------------------

    suspend fun listSecrets(): List<JSONObject> = objects(call("GET", "/ppp/secret"))

    internal suspend fun billingSecret(id:String,username:String):JSONObject {
        // RouterOS row identifiers can be reused. Verify the username before any billing write.
        require(Regex("^\\*[A-Fa-f0-9]+$").matches(id)){"Invalid subscriber row"}
        val row=singletonReply(call("GET","/ppp/secret/$id"))
        check(row.optString(".id")==id && row.optString("name")==username) {
            tr("Subscriber record changed; refresh and try again.")
        }
        return row
    }

    /** Light version of the secret list for the background monitor (name, comment and disabled flag). */
    suspend fun secretComments(): List<Triple<String, String, Boolean>> =
        objects(call("GET", "/ppp/secret?.proplist=name,comment,disabled"))
            .map { Triple(it.optString("name"),it.optString("comment"),it.optBoolean("disabled")) }

    suspend fun listActive(): List<JSONObject> = objects(call("GET", "/ppp/active"))

    /** Devices in the router's ARP table that are not failed, with host names from the DHCP server when it has them. */
    suspend fun routerDevices(): List<RouterDevice> {
        val names = try {
            objects(call("GET", "/ip/dhcp-server/lease")).associate {
                CommentCodec.normalizeMac(it.optString("mac-address")) to it.optString("host-name")
            }
        } catch (e: Exception) {
            emptyMap()
        }
        val ports = try {
            objects(call("GET", "/interface/bridge/host")).associate {
                CommentCodec.normalizeMac(it.optString("mac-address")) to it.optString("on-interface")
            }
        } catch (e: Exception) {
            emptyMap()
        }
        return objects(call("GET", "/ip/arp"))
            .filter { it.optString("mac-address").isNotBlank() && !it.optString("status").equals("failed", true) && it.optString("invalid") != "true" }
            .map {
                val mac = CommentCodec.normalizeMac(it.optString("mac-address"))
                val iface = it.optString("interface")
                RouterDevice(it.optString("address"), mac, iface, names[mac].orEmpty(), it.optString("status"), ports[mac]?.takeIf { p -> p.isNotBlank() } ?: iface)
            }
            .distinctBy { it.mac + it.ip }
            .sortedBy { ipKey(it.ip) }
    }

    private fun ipKey(ip: String): Long = ip.split(".").fold(0L) { acc, p -> acc * 256 + (p.toLongOrNull() ?: 0) }

    suspend fun addSecret(name: String, password: String, profile: String, comment: String, disabled: Boolean) {
        val body = JSONObject()
            .put("name", name)
            .put("password", password)
            .put("profile", profile)
            .put("service", "pppoe")
            .put("comment", comment)
            .put("disabled", disabled.toString())
        call("PUT", "/ppp/secret", body)
    }

    suspend fun patchSecret(id: String, fields: Map<String, String>) {
        val body = JSONObject()
        fields.forEach { (k, v) -> body.put(k, v) }
        call("PATCH", "/ppp/secret/$id", body)
    }

    suspend fun deleteSecret(id: String) {
        call("DELETE", "/ppp/secret/$id")
    }

    /** Drops the live PPPoE session so the subscriber reconnects with new settings. */
    suspend fun kick(username: String) {
        for (o in objects(call("GET", "/ppp/active?name=${enc(username)}"))) {
            val id = o.optString(".id")
            // Do not trust a filtered list blindly; RouterOS can ignore unsupported query parameters.
            if (o.optString("name")==username && Regex("^\\*[A-Fa-f0-9]+$").matches(id)) {
                val live=singletonReply(call("GET","/ppp/active/$id"))
                check(live.optString(".id")==id && live.optString("name")==username) {"PPP session changed; refresh before disconnecting"}
                call("DELETE", "/ppp/active/$id")
            }
        }
    }

    // ---- Sectors (Netwatch) -----------------------------------------------

    suspend fun listSectors(): List<Sector> = objects(call("GET", "/tool/netwatch")).mapNotNull {
        val comment = it.optString("comment")
        if (!SectorCodec.isSector(comment)) null
        else SectorCodec.parse(
            id = it.optString(".id"),
            host = it.optString("host"),
            comment = comment,
            interval = it.optString("interval"),
            status = it.optString("status"),
            since = it.optString("since")
        )
    }

    suspend fun addSector(host: String, interval: String, comment: String) {
        val body = JSONObject()
            .put("host", host)
            .put("interval", interval)
            .put("timeout", "2s")
            .put("comment", comment)
        call("PUT", "/tool/netwatch", body)
    }

    suspend fun updateSector(id: String, host: String, interval: String, comment: String) {
        val body = JSONObject()
            .put("host", host)
            .put("interval", interval)
            .put("comment", comment)
        call("PATCH", "/tool/netwatch/$id", body)
    }

    suspend fun deleteSector(id: String) {
        call("DELETE", "/tool/netwatch/$id")
    }

    // ---- Netwatch: sectors and subscriber dishes ----------------------------

    /** One request for both kinds of Netwatch entries. */
    suspend fun watchLists(): Pair<List<Sector>, List<DishWatch>> {
        val sectors = mutableListOf<Sector>()
        val dishes = mutableListOf<DishWatch>()
        for (o in objects(call("GET", "/tool/netwatch"))) {
            val comment = o.optString("comment")
            if (SectorCodec.isSector(comment)) {
                SectorCodec.parse(
                    o.optString(".id"), o.optString("host"), comment,
                    o.optString("interval"), o.optString("status"), o.optString("since")
                )?.let { sectors += it }
            } else if (comment.startsWith("Dish |")) {
                dishes += DishWatch(
                    id = o.optString(".id"),
                    host = o.optString("host"),
                    user = comment.substringAfter("|").trim(),
                    status = o.optString("status"),
                    since = o.optString("since")
                )
            }
        }
        return sectors to dishes
    }

    suspend fun addDish(host: String, user: String) {
        val body = JSONObject()
            .put("host", host)
            .put("interval", "30s")
            .put("timeout", "2s")
            .put("comment", "Dish | $user")
        call("PUT", "/tool/netwatch", body)
    }

    suspend fun updateDish(id: String, host: String, user: String) {
        val body = JSONObject().put("host", host).put("comment", "Dish | $user")
        call("PATCH", "/tool/netwatch/$id", body)
    }

    suspend fun deleteDish(id: String) {
        call("DELETE", "/tool/netwatch/$id")
    }

    // ---- Ports and live traffic ---------------------------------------------

    private val portTypes = setOf("ether", "bridge", "bond", "vlan", "wg", "sfp")

    suspend fun listPorts(): List<Port> = objects(call("GET", "/interface"))
        .filter { it.optString("dynamic") != "true" && it.optString("type") in portTypes }
        .map {
            Port(
                name = it.optString("name"),
                type = it.optString("type"),
                running = it.optString("running") == "true",
                disabled = it.optString("disabled") == "true",
                comment = it.optString("comment")
            )
        }

    /** Link speed and duplex for ethernet ports. Returns name -> (rate, fullDuplex). */
    suspend fun ethernetStatus(names: List<String>): Map<String, Pair<String, Boolean?>> {
        if (names.isEmpty()) return emptyMap()
        val body = JSONObject().put("numbers", names.joinToString(",")).put("once", "")
        val out = mutableMapOf<String, Pair<String, Boolean?>>()
        for (o in objects(call("POST", "/interface/ethernet/monitor", body))) {
            val fd = o.optString("full-duplex")
            out[o.optString("name")] = o.optString("rate") to
                (if (fd.isEmpty()) null else fd == "true")
        }
        return out
    }

    /** Current rx/tx bits per second. Returns name -> (rx, tx). */
    suspend fun trafficNow(names: List<String>): Map<String, Pair<Long, Long>> {
        if (names.isEmpty()) return emptyMap()
        val body = JSONObject().put("interface", names.joinToString(",")).put("once", "")
        val out = mutableMapOf<String, Pair<Long, Long>>()
        for (o in objects(call("POST", "/interface/monitor-traffic", body))) {
            out[o.optString("name")] = (o.optString("rx-bits-per-second").toLongOrNull() ?: 0L) to
                (o.optString("tx-bits-per-second").toLongOrNull() ?: 0L)
        }
        return out
    }

    // ---- Ping from the router -----------------------------------------------

    suspend fun ping(address: String, count: Int = 4): PingResult {
        val body = JSONObject().put("address", address).put("count", count.toString())
        val rows = objects(call("POST", "/ping", body))
        val last = rows.lastOrNull() ?: return PingResult(null, 100, count, 0)
        val sent = last.optString("sent").toIntOrNull() ?: count
        val received = last.optString("received").toIntOrNull() ?: 0
        val loss = last.optString("packet-loss").toIntOrNull() ?: if (received == 0) 100 else 0
        val avg = parseRtt(last.optString("avg-rtt"))
        return PingResult(if (received == 0) null else (avg ?: 0.0), loss, sent, received)
    }

    /** RouterOS 7 writes durations like "2ms340us", "1s5ms" or "850us". Returns milliseconds. */
    private fun parseRtt(text: String): Double? {
        if (text.isBlank()) return null
        text.toDoubleOrNull()?.let { return it }
        var total = 0.0
        var found = false
        Regex("(\\d+(?:\\.\\d+)?)(ms|us|s)").findAll(text).forEach { m ->
            found = true
            val v = m.groupValues[1].toDouble()
            total += when (m.groupValues[2]) { "s" -> v * 1000; "ms" -> v; else -> v / 1000 }
        }
        return if (found) total else null
    }

    // ---- Default gateway (for the connection checks on the main screen) ---------------------

    private fun isIpv4(s: String) = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(s)

    /**
     * The address of the next hop on the router's active default route, or null if it cannot be found.
     * A PPP connection has the interface name as its gateway, so then the address at the other end of the link is used.
     */
    private suspend fun activeDefaultRoutes(): List<JSONObject> =
        objects(call("GET", "/ip/route?dst-address=" + enc("0.0.0.0/0") + "&.proplist=gateway,immediate-gw,distance,active,disabled"))
            .filter { it.optString("active") == "true" && it.optString("disabled") != "true" }
            .sortedBy { it.optString("distance").toIntOrNull() ?: 255 }

    suspend fun defaultGateway(): String? {
        for (r in activeDefaultRoutes()) {
            for (field in listOf("immediate-gw", "gateway")) {
                val g = r.optString(field).substringBefore('%').trim()
                if (isIpv4(g)) return g
                if (g.isNotBlank()) peerAddress(g)?.let { return it }
            }
        }
        return null
    }

    /** The interface the active default route leaves through: the WAN port, or the connection's own name for PPPoE. */


    /** The address at the far end of a point-to-point interface (PPPoE, L2TP ...), taken from its address entry. */
    private suspend fun peerAddress(iface: String): String? =
        objects(call("GET", "/ip/address?interface=" + enc(iface) + "&.proplist=address,network"))
            .firstNotNullOfOrNull { o ->
                val own = o.optString("address").substringBefore('/')
                o.optString("network").takeIf { isIpv4(it) && it != own }
            }

    // ---- System --------------------------------------------------------------

    suspend fun resources(): ResourceInfo {
        val o = JSONObject(call("GET", "/system/resource"))
        val total = o.optString("total-memory").toLongOrNull() ?: 0L
        val free = o.optString("free-memory").toLongOrNull() ?: 0L
        val memPct = if (total > 0) (100 - free * 100 / total).toInt() else 0
        val hddTotal = o.optString("total-hdd-space").toLongOrNull() ?: 0L
        val hddFree = o.optString("free-hdd-space").toLongOrNull() ?: 0L
        val hddPct = if (hddTotal > 0) (100 - hddFree * 100 / hddTotal).toInt() else 0

        var temp: String? = null
        var volt: String? = null
        try {
            val text = call("GET", "/system/health")
            if (text.trim().startsWith("[")) {
                for (h in objects(text)) {
                    when (h.optString("name")) {
                        "cpu-temperature", "temperature" -> if (temp == null) temp = h.optString("value")
                        "voltage" -> if (volt == null) volt = h.optString("value")
                    }
                }
            } else {
                val h = JSONObject(text)
                temp = h.optString("cpu-temperature").ifBlank { h.optString("temperature") }.ifBlank { null }
                volt = h.optString("voltage").ifBlank { null }
            }
        } catch (e: Exception) {
            // Health sensors are not available on every router.
        }
        val identity = try {
            JSONObject(call("GET", "/system/identity")).optString("name")
        } catch (e: Exception) {
            ""
        }
        return ResourceInfo(
            identity = identity,
            board = o.optString("board-name"),
            version = o.optString("version"),
            cpu = o.optString("cpu-load").toIntOrNull() ?: 0,
            memUsedPercent = memPct,
            uptime = o.optString("uptime"),
            temperature = temp,
            voltage = volt,
            storageUsedPercent = hddPct
        )
    }

    /** The interface the default route leaves through (normally the WAN port). Null if unknown. */
    suspend fun defaultRouteInterface(): String? {
        return activeDefaultRoutes().firstNotNullOfOrNull {
            Addons.gatewayInterface(it.optString("immediate-gw"), it.optString("gateway"))
        }
    }

    suspend fun createBackup(name: String) {
        call("POST", "/system/backup/save", JSONObject().put("name", name))
        call("POST", "/export", JSONObject().put("file", name))
    }

    suspend fun listBackupFiles(): List<RouterFile> = objects(call("GET", "/file"))
        .filter { val n = it.optString("name"); n.endsWith(".backup") || n.endsWith(".rsc") }
        .map {
            RouterFile(
                it.optString("name"),
                it.optString("size").toLongOrNull() ?: 0L,
                it.optString("creation-time"),
                it.optString(".id")
            )
        }
        .sortedByDescending { it.created }

    suspend fun deleteFile(id: String) {
        call("DELETE", "/file/" + enc(id))
    }

    /** The contents of a file at [name] (which may include subdirectories, e.g. "hotspot/login.html"), or null if it does not exist. */
    suspend fun readFile(name: String): String? = try {
        val obj = JSONObject(call("GET", "/file/" + enc(name)))
        obj.optString("contents").takeIf { obj.has("contents") }
    } catch(e:VerifyHttps){throw e}
    catch(e:RouterTlsFailure){throw e}
    catch(e:kotlinx.coroutines.CancellationException){throw e}
    catch (e: Exception) {
        // A missing file (RouterException from a non-2xx response) and a response body that
        // isn't valid JSON (org.json.JSONException) are both "nothing readable here": the
        // caller (HotspotPush.pushHotspotPages) relies on this never throwing so one file's
        // backup failure can't abort the others already collected in the same push.
        null
    }

    /** Creates or overwrites a file at [name] with [contents]. Throws [RouterException] on failure. */
    suspend fun writeFile(name: String, contents: String) {
        call("PUT", "/file/" + enc(name), JSONObject().put("contents", contents))
    }

    /**
     * The hotspot html-directory actually configured on this router, resolved the way RouterOS
     * itself resolves it: each enabled `/ip/hotspot` server's profile (named by the server, or
     * "default" when unset) supplies `html-directory-override` if set, else `html-directory`,
     * else "hotspot", with any trailing slash trimmed. Returns null when there is no single,
     * unambiguous, safe answer to use — no enabled server, a server naming a profile that
     * doesn't exist, more than one distinct directory among the enabled servers, or a directory
     * value that looks like an absolute path or a `..` traversal attempt — so the caller can
     * fall back to the "hotspot" default rather than writing to the wrong place.
     */
    suspend fun hotspotHtmlDirectory(): String? {
        val servers = try {
            objects(call("GET", "/ip/hotspot?.proplist=disabled,profile"))
        } catch(e:VerifyHttps){throw e}
        catch(e:RouterTlsFailure){throw e}
        catch (e: RouterException) {
            return null
        }
        val profiles = try {
            objects(call("GET", "/ip/hotspot/profile?.proplist=name,html-directory,html-directory-override"))
        } catch(e:VerifyHttps){throw e}
        catch(e:RouterTlsFailure){throw e}
        catch (e: RouterException) {
            return null
        }
        return resolveHotspotHtmlDirectory(servers, profiles)
    }

    // ---- Usage counters, logs ------------------------------------------------

    /** PPPoE session byte counters: username -> (downloaded by subscriber, uploaded by subscriber). */
    suspend fun pppCounters(): Map<String, Pair<Long, Long>> {
        val out = mutableMapOf<String, Pair<Long, Long>>()
        for (o in objects(call("GET", "/interface?.proplist=name,rx-byte,tx-byte"))) {
            val name = o.optString("name")
            if (!name.startsWith("<pppoe-") || !name.endsWith(">")) continue
            val rx = o.optString("rx-byte").toLongOrNull() ?: 0L
            val tx = o.optString("tx-byte").toLongOrNull() ?: 0L
            // On the server side rx is what the subscriber uploads and tx what he downloads.
            out[name.removePrefix("<pppoe-").removeSuffix(">")] = tx to rx
        }
        return out
    }

    /** Names in /ppp/active (one per session, so a repeated name means two sessions). */
    suspend fun activeNames(): List<String> =
        objects(call("GET", "/ppp/active?.proplist=name")).map { it.optString("name") }

    /** Reads the router log and counts failed PPP logins and failed router logins. */
    suspend fun securityInfo(): SecurityInfo {
        val lines = objects(call("GET", "/log?.proplist=time,topics,message")).map { it.optString("message") }
        val ppp = mutableMapOf<String, Int>()
        val login = mutableMapOf<String, Int>()
        val userRe = Regex("user\\s+(\\S+)\\s+authentication failed", RegexOption.IGNORE_CASE)
        val ifaceRe = Regex("<pppoe-([^>]+)>.*authentication failed", RegexOption.IGNORE_CASE)
        val loginRe = Regex("login failure for user\\s+(\\S+)\\s+from\\s+(\\S+)\\s+via\\s+(\\S+)", RegexOption.IGNORE_CASE)
        for (m in lines) {
            val l = loginRe.find(m)
            if (l != null) {
                val key = l.groupValues[1] + " · " + l.groupValues[2] + " · " + l.groupValues[3]
                login[key] = (login[key] ?: 0) + 1
                continue
            }
            val u = userRe.find(m)?.groupValues?.get(1) ?: ifaceRe.find(m)?.groupValues?.get(1) ?: continue
            ppp[u] = (ppp[u] ?: 0) + 1
        }
        return SecurityInfo(
            ppp.entries.sortedByDescending { it.value }.map { it.key to it.value },
            login.entries.sortedByDescending { it.value }.map { it.key to it.value }
        )
    }

    // ---- PPP profiles ------------------------------------------------------

    // ---- hotspot (read-only status, bypass list) and DHCP alert --------------------------

    suspend fun cardCounts(): Pair<Int,Int> {
        val names = objects(call("GET", "/ip/hotspot/user?.proplist=name,default"))
            .filterNot { it.optBoolean("default") }.map { it.optString("name") }
            .filter { it.isNotBlank() }.toSet()
        val connected = objects(call("GET", "/ip/hotspot/active?.proplist=user"))
            .map { it.optString("user") }.toSet()
        return names.size to names.count { it in connected }
    }

    suspend fun hotspotDirectoryRows(sessions: Boolean): List<HsEntry> = withContext(Dispatchers.IO) {
        val path = if (sessions)
            "/ip/hotspot/active?.proplist=.id,user,server,address,mac-address,uptime,session-time-left,bytes-in,bytes-out"
        else
            "/ip/hotspot/user?.proplist=.id,name,profile,server,address,mac-address,uptime,limit-uptime,bytes-in,bytes-out,email,comment,disabled,default"
        objects(call("GET", path)).filterNot { !sessions && it.optBoolean("default") }
            .map { HsEntry.parse(it, sessions) }.sortedBy { it.name }
    }

    suspend fun hotspotInfo(): HotspotInfo {
        val servers = try {
            objects(call("GET", "/ip/hotspot")).map {
                HotspotServer(
                    it.optString(".id"), it.optString("name"), it.optString("interface"),
                    it.optString("profile"), it.optString("address-pool"), it.optString("disabled") == "true"
                )
            }
        } catch (e: RouterException) {
            emptyList()
        }
        val profiles = try { listHotspotProfiles() } catch (e: RouterException) { emptyList() }
        val users = try { objects(call("GET", "/ip/hotspot/user?.proplist=name")).size } catch (e: RouterException) { 0 }
        val active = try { objects(call("GET", "/ip/hotspot/active?.proplist=user")).size } catch (e: RouterException) { 0 }
        return HotspotInfo(servers, profiles, users, active)
    }

    suspend fun listHotspotProfiles(): List<HotspotProfile> = objects(call("GET", "/ip/hotspot/user/profile")).map {
        val comment = it.optString("comment")
        HotspotProfile(
            id = it.optString(".id"),
            name = it.optString("name"),
            rateLimit = it.optString("rate-limit"),
            sharedUsers = it.optString("shared-users"),
            price = priceOf(comment),
            extraComment = comment.split("|").map { t -> t.trim() }
                .filter { t -> t.isNotEmpty() && !t.lowercase().startsWith("price:") }.joinToString(" | "),
            onLogin = it.optString("on-login")
        )
    }

    suspend fun saveHotspotProfile(existingId: String?, name: String, rateLimit: String, sharedUsers: String) {
        val b = JSONObject().put("name", name)
        if (rateLimit.isNotBlank()) b.put("rate-limit", rateLimit)
        if (sharedUsers.isNotBlank()) b.put("shared-users", sharedUsers)
        if (Addons.limitedCard(rateLimit)) {
            val queues = objects(call("GET", "/queue/simple?.proplist=name,packet-marks,disabled"))
            if (Addons.specs.values.mapNotNull { it.queue }.any { q ->
                    queues.any { !it.optBoolean("disabled") && it.optString("comment") in setOf(RouterTags.queue(q.name),"FREE: "+q.name) && it.optString("name") == q.name &&
                        q.mark in it.optString("packet-marks").split(',') }
                }) {
                verifyCardQueueSafety()
                b.put("insert-queue-before", "bottom")
            }
        }
        if (existingId == null) call("PUT", "/ip/hotspot/user/profile", b) else call("PATCH", "/ip/hotspot/user/profile/$existingId", b)
    }

    suspend fun deleteHotspotProfile(id: String) {
        call("DELETE", "/ip/hotspot/user/profile/$id")
    }

    /** Adds this app's part to the profile's login script, keeping whatever script was already there. */
    suspend fun installLoginScript(profile: HotspotProfile) {
        call("PATCH", "/ip/hotspot/user/profile/${profile.id}", JSONObject().put("on-login", HotspotScripts.withOurs(profile.onLogin)))
    }

    suspend fun removeLoginScript(profile: HotspotProfile) {
        call("PATCH", "/ip/hotspot/user/profile/${profile.id}", JSONObject().put("on-login", HotspotScripts.strip(profile.onLogin)))
    }

    private suspend fun findId(path: String, name: String): String? =
        objects(call("GET", path + "?name=" + enc(name))).firstOrNull()?.optString(".id")

    suspend fun monitorInstalled(): Boolean =
        objects(call("GET", "/system/script?name=isp-expiry&.proplist=source")).any {
            HotspotScripts.VERSION in it.optString("source")
        } && objects(call("GET", "/system/scheduler?name=isp-expiry&.proplist=disabled,on-event,interval")).any {
            !it.optBoolean("disabled") && it.optString("on-event") == HotspotScripts.MONITOR &&
                (it.optString("interval") == "00:01:00" || rosSeconds(it.optString("interval")) == 60L)
        }

    /** The script that ends expired cards, and the scheduler that runs it every minute. */
    suspend fun installMonitor() {
        val policy = "read,write,policy,test"
        val sid = findId("/system/script", HotspotScripts.MONITOR)
        val sb = JSONObject().put("name", HotspotScripts.MONITOR).put("comment",RouterTags.scheduler(HotspotScripts.MONITOR)).put("source", HotspotScripts.MONITOR_SOURCE).put("policy", policy)
        if (sid == null) call("PUT", "/system/script", sb) else call("PATCH", "/system/script/$sid", sb)
        val cid = findId("/system/scheduler", HotspotScripts.MONITOR)
        val cb = JSONObject().put("name", HotspotScripts.MONITOR).put("comment",RouterTags.scheduler(HotspotScripts.MONITOR)).put("on-event", HotspotScripts.MONITOR)
            .put("interval", "1m").put("disabled", "no").put("policy", policy).put("start-time", "00:00:00")
        if (cid == null) call("PUT", "/system/scheduler", cb) else call("PATCH", "/system/scheduler/$cid", cb)
    }

    suspend fun removeMonitor() {
        findId("/system/scheduler", HotspotScripts.MONITOR)?.let { call("DELETE", "/system/scheduler/$it") }
        findId("/system/script", HotspotScripts.MONITOR)?.let { call("DELETE", "/system/script/$it") }
    }

    /**
     * Runs a small script on the router and returns its answers (for example "ts=...", "cmp-ok", "find=0").
     * They are read from the test script's own comment, which works whatever the router's log settings are;
     * the log lines are only a second place to look.
     */
    suspend fun runSelfTest(): List<String> {
        val token = java.lang.Long.toString(System.currentTimeMillis() % 1_000_000L, 36)
        val name = "isp-selftest"
        findId("/system/script", name)?.let { call("DELETE", "/system/script/$it") }
        val created = JSONObject(call("PUT", "/system/script", JSONObject().put("name", name)
            .put("source", HotspotScripts.selfTest(token, name)).put("policy", "read,write,policy,test")))
        val id = created.optString(".id").ifBlank { findId("/system/script", name).orEmpty() }
        try {
            call("POST", "/system/script/run", JSONObject().put("number", id.ifBlank { name }))
            val prefix = "isp-test:$token:"
            // A plain "return" out of this loop (jumping past the surrounding try/finally from inside a suspending
            // lambda) once made D8 crash with "Method name ... in class '$$$$$NON_LOCAL_RETURN$$$$$' cannot be
            // represented in dex format" — so the answer is collected in a variable and the function returns once,
            // after the loop, instead.
            var found: List<String>? = null
            for (attempt in 0 until 6) {
                val comment = try {
                    JSONObject(call("GET", "/system/script/${id.ifBlank { name }}")).optString("comment")
                } catch (e: RouterUnreachable) {
                    throw e
                } catch (e: RouterException) {
                    ""
                }
                if (comment.startsWith(prefix)) {
                    found = comment.removePrefix(prefix).split('|').map { it.trim() }.filter { it.isNotEmpty() }
                    break
                }
                kotlinx.coroutines.delay(500)
            }
            if (found != null) return found
            return objects(call("GET", "/log?.proplist=message")).map { it.optString("message") }
                .filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
        } finally {
            try { call("DELETE", "/system/script/${id.ifBlank { findId("/system/script", name).orEmpty() }}") } catch (e: Exception) { /* leave it */ }
        }
    }

    // ---- first-time setup ------------------------------------------------------------------
    // Used only by the setup wizard, with the router's admin login typed in by the person. Nothing here is saved.
    // Every call can be repeated safely: it finds what is already there and updates it.

    private var setupResource:JSONObject?=null
    internal suspend fun verifySetupResource() {
        val resource=setupRead("/system/resource")
        resource.getString("version")
        setupResource=resource
    }

    suspend fun identity(): RouterIdentity {
        val res = setupResource ?: JSONObject(call("GET", "/system/resource"))
        setupResource=null
        val board = try { JSONObject(call("GET", "/system/routerboard")) } catch (e: RouterException) { null }
        val serial = board?.optString("serial-number")?.trim()?.takeIf { it.isNotBlank() }
        return RouterIdentity(serial, res.optString("board-name", "RouterOS"), res.optString("version"))
    }

    /** Creates the user group, or adds the missing rights to it. Rights already in the group are kept. */
    suspend fun ensureGroup(name: String, policies: Set<String>) {
        val existing = objects(call("GET", "/user/group?name=" + enc(name))).firstOrNull()
        if (existing == null) {
            call("PUT", "/user/group", JSONObject().put("name", name).put("policy", policies.joinToString(",")))
        } else {
            val have = existing.optString("policy").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            if (!have.containsAll(policies)) {
                val users = objects(call("GET", "/user?group=" + enc(name) + "&.proplist=name,group"))
                if (users.any { it.optString("group") == name && it.optString("name") != RouterSetup.APP_USER }) {
                    throw RouterException(tr("The isp-app group is shared. Separate other users before setup."))
                }
                call("PATCH", "/user/group/" + existing.optString(".id"), JSONObject().put("policy", (have + policies).joinToString(",")))
            }
        }
    }

    /** Creates the user, or sets its group and a new password when it already exists. */
    suspend fun ensureUser(name: String, group: String, password: String) {
        val id = findId("/user", name)
        if (id == null) {
            call("PUT", "/user", JSONObject().put("name", name).put("group", group).put("password", password).put("comment","ARAM-TEK - Management Account"))
        } else {
            call("PATCH", "/user/$id", JSONObject().put("group", group).put("password", password).put("disabled", "false"))
        }
    }

    /**
     * Makes a self-signed certificate for the router's secure web service, unless a finished one with this name exists.
     * Returns its SHA-256 fingerprint as lower-case hex without colons, or null when the router does not say.
     */
    suspend fun ensureCertificate(name: String): String? {
        var cert = objects(call("GET", "/certificate?name=" + enc(name))).firstOrNull()
        if (cert != null && cert.optString("private-key") != "true") {
            // A half-made one (never signed): start again.
            call("DELETE", "/certificate/" + cert.optString(".id"))
            cert = null
        }
        if (cert == null) {
            call(
                "PUT", "/certificate",
                JSONObject().put("name", name).put("common-name", "ARAM-TEK router").put("days-valid", "3650")
                    // key-cert-sign is what lets a certificate sign itself. Without it RouterOS answers "CA not found".
                    .put("key-size", "2048").put("key-usage", "digital-signature,key-encipherment,tls-server,key-cert-sign")
            )
            call("POST", "/certificate/sign", JSONObject().put("number", name))
            cert = objects(call("GET", "/certificate?name=" + enc(name))).firstOrNull()
            if (cert == null || cert.optString("private-key") != "true") {
                throw RouterException(tr("The router did not finish signing the certificate."))
            }
        }
        return cert?.optString("fingerprint")?.lowercase()?.replace(":", "")?.ifBlank { null }
    }

    /** Whether the router has an interface with this name (any type). */
    suspend fun hasInterface(name: String): Boolean =
        objects(call("GET", "/interface?name=" + enc(name) + "&.proplist=name")).isNotEmpty()

    // ---- ARAM-TEK setup check (every time the app connects) ------------------------------------

    /** The ARAM-TEK schedulers the router has now, with their code. The heartbeat comes first. */
    private suspend fun aramtekSchedulers(): List<JSONObject> =
        objects(call("GET", "/system/scheduler?.proplist=.id,name,interval,on-event,disabled"))
            .filter { it.optString("name").startsWith("aramtek-") }
            .sortedBy { it.optString("name") != "aramtek-heartbeat" }

    /** Looks at the tunnel interface and the three schedulers against [specs] from the server. Changes nothing. */
    suspend fun migrateTags() {
        for (path in listOf("/ip/firewall/mangle","/ip/firewall/filter","/ip/dns/static","/queue/simple","/system/scheduler","/system/script","/interface/wireguard","/interface/wireguard/peers","/ip/address","/ip/route")) {
            val rows=objects(call("GET",path+"?.proplist=.id,name,comment,chain,action,protocol,port,new-packet-mark,passthrough,src-address-list,dst-address-list,new-ttl,out-interface,in-interface,interface,gateway,dst-address,address-list,type,packet-marks,max-limit,on-event,source"))
            for(o in rows) {
                val old=o.optString("comment")
                val name=o.optString("name")
                val tag=when(path) {
                    "/ip/firewall/mangle","/ip/firewall/filter" -> when {
                        old=="BLOCK: Hotspot sharing (TTL)" && o.optString("action")=="change-ttl" && o.optString("new-ttl")=="set:1" && o.optString("chain")=="postrouting" -> Addons.TTL_COMMENT
                        old=="aramtek-rest" && o.optString("action")=="accept" && o.optString("in-interface")=="wg-isp" && o.optString("chain")=="input" && o.optString("protocol")=="tcp" -> "ARAM-TEK - Management REST"
                        else -> RouterTags.known(o)?.let { RouterTags.rule(it) }
                    }
                    "/ip/dns/static" -> if(old==o.optString("address-list") && o.optString("type")=="FWD" && Addons.specs.values.any { it.dns?.list==old && it.dns.domains.contains(name) }) RouterTags.dns(old) else null
                    "/queue/simple" -> if((old=="isp-free" && (name=="free-all" || name.startsWith("free-u-"))) ||
                        (old=="FREE: "+name && Addons.specs.values.any { it.queue?.name==name && it.queue.mark==o.optString("packet-marks") })) RouterTags.queue(name) else null
                    "/system/scheduler" -> if(old.isEmpty() && name in setOf("aramtek-heartbeat","aramtek-backup","aramtek-backup-bin","aramtek-traffic",TempOpen.SWEEP,HotspotScripts.MONITOR) &&
                        (o.optString("on-event").contains("/routers/") || o.optString("on-event")==name)) RouterTags.scheduler(name) else null
                    "/system/script" -> if(old.isEmpty() && (name==TempOpen.SWEEP && o.optString("source").contains("aramtek-temp:") || name==HotspotScripts.MONITOR && o.optString("source").contains("first="))) RouterTags.scheduler(name) else null
                    "/interface/wireguard" -> if(old=="ARAM-TEK" && name=="wg-isp") "ARAM-TEK - Management Tunnel" else null
                    "/interface/wireguard/peers","/ip/address" -> if(old in setOf("aramtek-server","aramtek") && o.optString("interface")=="wg-isp") "ARAM-TEK - Management Tunnel" else null
                    else -> if(old=="ARAM-TEK return" && o.optString("gateway")=="wg-isp" && o.optString("dst-address")=="10.99.0.0/16") "ARAM-TEK - Management Tunnel - Return" else null
                }
                if(tag!=null && tag!=old) call("PATCH",path+"/"+o.getString(".id"),JSONObject().put("comment",tag))
            }
        }
    }

    suspend fun timedSpeed(user:String,ip:String,minutes:Int,hotspot:Boolean=false) {
        require(TempOpen.isIp(ip) && minutes in listOf(5,15,30,60))
        require(user.isNotBlank() && !user.contains(" until=") && user.none { it.code<32 })
        val name=(if(hotspot) "free-h-" else "free-u-")+user
        ensureTempSweeper()
        val existing=listFreeQueues().firstOrNull { it.name==name }
        if(existing!=null) require(existing.disabled) { "Restore package speed first" }
        if(existing!=null) call("DELETE","/queue/simple/"+existing.id)
        fun quoted(v:String)=v.replace("\\","\\\\").replace("\"","\\\"").replace("\$","\\\$")
        val source=""":local deadline [:tostr ([:timestamp] + [:totime "${minutes}m"])]
:local note ("${quoted(RouterTags.queue(name))} until=" . ${'$'}deadline)
:do { /queue simple add name="${quoted(name)}" target=$ip/32 max-limit=1G/1G comment=${'$'}note place-before=0 } on-error={ /queue simple add name="${quoted(name)}" target=$ip/32 max-limit=1G/1G comment=${'$'}note }"""
        runTemporaryScript("aramtek-speed-"+TempOpen.newToken(),source,"read,write,policy,test")
    }

    suspend fun trafficEnabled(): Boolean? = aramtekSchedulers().firstOrNull { it.optString("name")=="aramtek-traffic" }?.let { !it.optBoolean("disabled") }
    suspend fun enableTraffic(on:Boolean) {
        val id=findId("/system/scheduler","aramtek-traffic") ?: throw RouterException("Run router repair first")
        call("PATCH","/system/scheduler/$id",JSONObject().put("disabled",(!on).toString()))
    }

    suspend fun inspectSetup(specs: List<SchedulerSpec>): SetupReport {
        val tunnel = hasInterface(RouterSetup.TUNNEL_IF)
        val rows = aramtekSchedulers()
        val token = SetupHealth.tokenFrom(rows.map { it.optString("on-event") })
        return SetupReport(tunnel, token, SetupHealth.problems(specs, rows, token))
    }

    /** Puts the schedulers in [problems] right with the router's own [token]. Returns the scheduler names it fixed. */
    suspend fun repairSchedulers(problems: List<SchedulerProblem>, token: String): List<String> {
        val start = soonOnRouterClock()
        val fixed = mutableListOf<String>()
        for (p in problems) {
            labelled(tr("Could not correct the %s", SetupHealth.label(p.spec.name))) { putScheduler(p, token, start) }
            fixed += p.spec.name
        }
        return fixed
    }

    /** A time about a minute from now on the router's clock, so a corrected scheduler runs soon, not after a full interval. */
    private suspend fun soonOnRouterClock(): String? =
        try {
            val parts = JSONObject(call("GET", "/system/clock")).optString("time").split(':').map { it.trim().toInt() }
            if (parts.size != 3) null
            else {
                val s = (parts[0] * 3600 + parts[1] * 60 + parts[2] + 60) % 86400
                String.format(java.util.Locale.US, "%02d:%02d:%02d", s / 3600, s % 3600 / 60, s % 60)
            }
        } catch (e: RouterUnreachable) {
            throw e
        } catch (e: Exception) {
            null
        }

    private fun schedulerBody(spec: SchedulerSpec, token: String, start: String?): JSONObject =
        JSONObject().put("comment",RouterTags.scheduler(spec.name)).put("interval", spec.interval).put("on-event", spec.onEvent.replace(SetupHealth.PLACEHOLDER, token))
            .put("disabled", "false").also { b -> if (start != null) b.put("start-time", start) }

    private suspend fun putScheduler(p: SchedulerProblem, token: String, start: String?) {
        val spec = p.spec
        if (p.id == null) {
            call("PUT", "/system/scheduler", schedulerBody(spec, token, start).put("name", spec.name).put("policy", spec.policy))
            return
        }
        try {
            call("PATCH", "/system/scheduler/${p.id}", schedulerBody(spec, token, start))
        } catch (e: RouterUnreachable) {
            throw e
        } catch (e: RouterException) {
            // A scheduler with more rights than the app's user holds can refuse a change. Build the new one under a
            // temporary name first, so the old one is never gone before its replacement exists.
            val temp = spec.name + "-new"
            findId("/system/scheduler", temp)?.let { call("DELETE", "/system/scheduler/$it") }
            val created = JSONObject(
                call("PUT", "/system/scheduler", schedulerBody(spec, token, start).put("name", temp).put("policy", spec.policy))
            ).optString(".id")
            try {
                call("DELETE", "/system/scheduler/${p.id}")
                call("PATCH", "/system/scheduler/$created", JSONObject().put("name", spec.name))
            } catch (inner: RouterException) {
                // Do not leave a second scheduler behind.
                if (inner !is RouterUnreachable) {
                    try { call("DELETE", "/system/scheduler/$created") } catch (_: Exception) { /* leave it */ }
                }
                throw inner
            }
        }
    }

    suspend fun matchesHubIdentity(key: String): Boolean {
        if (key.isBlank()) return false
        val iface = objects(call("GET", "/interface/wireguard?name=wg-isp&.proplist=public-key,disabled")).singleOrNull()
            ?: return false
        return !iface.optBoolean("disabled") && iface.optString("public-key") == key
    }

    suspend fun ensureHubRoute(tunnelIp: String) {
        val net = RouterSetup.TUNNEL_NET
        val iface = RouterSetup.TUNNEL_IF
        val addresses = objects(call("GET", "/ip/address?interface=$iface&.proplist=address,disabled"))
        if (addresses.none { !it.optBoolean("disabled") && it.optString("address").substringBefore('/') == tunnelIp })
            throw RouterException(tr("Router tunnel address does not match the account."))
        val path = "/ip/route"
        val query = "$path?dst-address=" + enc(net) + "&.proplist=.id,dst-address,gateway,disabled,routing-table,comment,active"
        fun main(rows: List<JSONObject>) = rows.filter { it.optString("routing-table", "main") == "main" && it.optString("dst-address")==net }
        val routes = main(objects(call("GET", query)))
        routes.firstOrNull { !it.optBoolean("disabled") && it.optString("gateway").trim()!=iface }?.let {
            throw RouterException(tr("Another route already uses the tunnel network.")+" "+it.optString("gateway","?"))
        }
        if (routes.none { !it.optBoolean("disabled") && it.optString("gateway") == iface }) {
            call("PUT", path, JSONObject().put("dst-address", net).put("gateway", iface).put("comment", "ARAM-TEK - Management Tunnel - Return"))
        }
        if (main(objects(call("GET", query))).none { it.optString("gateway") == iface && it.optBoolean("active") })
            throw RouterException(tr("Cannot verify the WireGuard return route"))
    }

    /** Lets phones that come through the tunnel reach the router's secure web service. The rule goes first in the input chain. */
    suspend fun ensureTunnelRule(port: Int, tunnelNet: String, tunnelInterface: String) {
        if (!hasInterface(tunnelInterface)) {
            throw RouterException(tr("The router has no tunnel interface called %s. Run the setup again to link it.", tunnelInterface))
        }
        val comment = "ARAM-TEK - Management REST"
        val rule = JSONObject().put("chain", "input").put("action", "accept").put("protocol", "tcp")
            .put("dst-port", port.toString()).put("src-address", tunnelNet).put("in-interface", tunnelInterface)
            .put("comment", comment).put("disabled", "false")
        val existing = objects(call("GET", "/ip/firewall/filter")).firstOrNull { it.optString("comment") in setOf(comment,"aramtek-rest") &&
            it.optString("chain")=="input" && it.optString("protocol")=="tcp" && it.optString("action")=="accept" && it.optString("in-interface")==tunnelInterface }
        if (existing != null) {
            call("PATCH", "/ip/firewall/filter/" + existing.optString(".id"), rule)
            return
        }
        try {
            call("PUT", "/ip/firewall/filter", JSONObject(rule.toString()).put("place-before", "0"))
        } catch (e: RouterUnreachable) {
            throw e
        } catch (e: RouterException) {
            // No rule to go before, or this version does not take place-before: add it, then move it to the top.
            val created = JSONObject(call("PUT", "/ip/firewall/filter", rule))
            val first = objects(call("GET", "/ip/firewall/filter?.proplist=.id")).firstOrNull()?.optString(".id")
            val mine = created.optString(".id")
            if (first != null && mine.isNotBlank() && first != mine) {
                call("POST", "/ip/firewall/filter/move", JSONObject().put("numbers", mine).put("destination", first))
            }
        }
    }

    /** Turns on the secure web service (the REST API) with the given certificate and port. */
    suspend fun enableRestOverTls(certificate: String, port: Int) {
        val id = findId("/ip/service", "www-ssl") ?: throw RouterException(tr("The router has no secure web service (www-ssl)."))
        call(
            "PATCH", "/ip/service/$id",
            JSONObject().put("certificate", certificate).put("port", port.toString()).put("disabled", "false")
        )
    }

    /**
     * Saves a script on the router, runs it once, and removes it again. Throws what the router answers if the run fails.
     * [policy] is what the script may do; the setup wizard (admin login) needs everything, the app's own user does not.
     */
    suspend fun runTemporaryScript(
        name: String, source: String,
        policy: String = "ftp,reboot,read,write,policy,test,password,sniff,sensitive,romon",
        enrollment:Boolean=false
    ) {
        if(!enrollment)findId("/system/script", name)?.let { call("DELETE", "/system/script/$it") }
        suspend fun <T> stage(label:String,action:suspend ()->T):T = try { action() }
        catch(e:RouterException){
            if(!enrollment)throw e
            throw SetupFailure(enrollmentFailure(label,e,I18n.current==Lang.AR))
        }
        val id=stage("create"){
            val created=JSONObject(call("PUT","/system/script",JSONObject().put("name",name)
                .put("comment",RouterTags.scheduler(name)).put("source",source).put("policy",policy)))
            created.optString(".id")
        }
        var ran=false
        try {
            stage("run"){call("POST","/system/script/run",JSONObject().put("number",id.ifBlank{name}))}
            ran=true
        } finally {
            try {
                withContext(kotlinx.coroutines.NonCancellable){
                    stage("cleanup"){
                        val target=id.ifBlank{findId("/system/script",name).orEmpty()}
                        if(target.isNotBlank())call("DELETE","/system/script/$target")
                    }
                }
            } catch(e:Exception){if(enrollment && ran)throw e}
        }
    }

    // ---- temporary opening of a device inside the network ------------------------------------

    /** Installs (or refreshes) the cleanup that runs every minute and closes the openings whose time has passed. */
    suspend fun ensureTempSweeper() {
        val policy = "read,write,policy,test"
        val name = TempOpen.SWEEP
        val sid = findId("/system/script", name)
        val sb = JSONObject().put("name", name).put("comment",RouterTags.scheduler(name)).put("source", TempOpen.sweepSource()).put("policy", policy)
        if (sid == null) call("PUT", "/system/script", sb)
        else call("PATCH", "/system/script/$sid", sb)
        val scheduler = findId("/system/scheduler", name)
        val body = JSONObject().put("name", name).put("comment",RouterTags.scheduler(name)).put("on-event", name).put("interval", "1m")
            .put("policy", policy).put("start-time", "00:00:00").put("disabled", "false")
        if (scheduler == null) call("PUT", "/system/scheduler", body)
        else call("PATCH", "/system/scheduler/$scheduler", body)
    }

    /** The openings that are on the router now (all phones of this account share them). */
    suspend fun listTempOpenings(): List<TempOpening> =
        objects(call("GET", "/ip/firewall/nat?chain=dstnat&.proplist=.id,comment,dst-port,to-addresses,to-ports")).mapNotNull { o ->
            val c = o.optString("comment")
            if (TempOpen.prefixes.none { c.startsWith(it) }) null
            else TempOpening(
                token = c.removePrefix(TempOpen.PREFIX).removePrefix(TempOpen.LEGACY).substringBefore(' '),
                listenPort = o.optString("dst-port").toIntOrNull() ?: 0,
                deviceIp = o.optString("to-addresses"),
                devicePort = o.optString("to-ports").toIntOrNull() ?: 0
            )
        }

    /**
     * Opens [deviceIp]:[devicePort] to the tunnel for [minutes] minutes. The router closes it by itself when the time ends.
     * Only the rules for this one device and port are added.
     */
    suspend fun openDeviceTemporarily(deviceIp: String, devicePort: Int, minutes: Int, phone: String): TempOpening {
        if (!TempOpen.isIp(deviceIp)) throw RouterException(tr("The device address is not a valid IP address."))
        ensureTempSweeper()
        val port = TempOpen.pickPort(listTempOpenings().map { it.listenPort }.toSet())
            ?: throw RouterException(tr("No free port was found. Close an open device first."))
        val token = TempOpen.newToken()
        runTemporaryScript(
            TempOpen.scriptName(token), TempOpen.openSource(token, deviceIp, devicePort, port, minutes, phone, conn.host),
            policy = "read,write,policy,test"
        )
        return listTempOpenings().firstOrNull { it.token == token }
            ?: throw RouterException(tr("The router did not open the device. Try again."))
    }

    /** Closes one opening now: removes its three rules. */
    suspend fun closeTempOpening(token: String) {
        for (path in listOf("/ip/firewall/nat", "/ip/firewall/filter")) {
            objects(call("GET", "$path?.proplist=.id,comment"))
                .filter { row -> TempOpen.prefixes.any { row.optString("comment").startsWith(it + token + " ") } }
                .forEach { call("DELETE", "$path/" + it.optString(".id")) }
        }
    }

    // ---- add-ons ---------------------------------------------------------------------------
    // What each add-on puts on the router is described in Addons.kt. Here is how it is read, switched on and removed.

    /** Runs one router step. An answer with an error gets [what] in front, so the person can tell which step the router refused. */
    private suspend fun <T> labelled(what: String, block: suspend () -> T): T =
        try {
            block()
        } catch (e: RouterUnreachable) {
            throw e
        } catch (e: RouterException) {
            throw RouterException(what + ": " + (e.message ?: ""), e.code)
        }

    /** Adds a rule or queue at the top of its list. If the router will not take place-before, adds it and moves it up. */
    private suspend fun addFirst(path: String, body: JSONObject) {
        try {
            call("POST", "$path/add", JSONObject(body.toString()).put("place-before", "0"))
        } catch (e: RouterUnreachable) {
            throw e
        } catch (e: RouterException) {
            // An empty list has nothing to go before: add it normally, then try to move it first.
            val created = JSONObject(call("PUT", path, body))
            val mine = created.optString(".id")
            val first = objects(call("GET", "$path?.proplist=.id")).firstOrNull()?.optString(".id")
            if (first != null && mine.isNotBlank() && first != mine) {
                try {
                    call("POST", "$path/move", JSONObject().put("numbers", mine).put("destination", first))
                } catch (e2: RouterUnreachable) {
                    throw e2
                } catch (e2: RouterException) {
                    // It stays where it is; the owner can drag it up in WinBox.
                }
            }
        }
    }

    private fun ruleBody(rule: AddonRule): JSONObject {
        val o = JSONObject()
        rule.fields.forEach { (k, v) -> o.put(k, v) }
        return o.put("comment", RouterTags.rule(rule.comment))
    }

    /** Reads what the router has for all the add-ons in a few requests. */
    suspend fun addonSnapshot(): AddonSnapshot {
        val dns = HashMap<String, MutableSet<String>>()
        for (o in objects(call("GET", "/ip/dns/static?.proplist=name,address-list"))) {
            val list = o.optString("address-list")
            if (list.isNotBlank()) dns.getOrPut(list) { HashSet() }.add(o.optString("name").lowercase())
        }
        val mangle = objects(call("GET", "/ip/firewall/mangle"))
        val ttl = mangle.filter {
            it.optString("comment") in setOf(Addons.TTL_COMMENT,"BLOCK: Hotspot sharing (TTL)") && it.optString("chain") == "postrouting" && it.optString("action") == "change-ttl" &&
                it.optString("new-ttl") == "set:1" && it.optString("out-interface").isNotBlank()
        }.map { it.optString("out-interface") }
        val filter = objects(call("GET", "/ip/firewall/filter")).mapNotNull { RouterTags.known(it) }
        val nat = objects(call("GET", "/ip/firewall/nat?.proplist=comment")).map { it.optString("comment") }
        val queues = objects(call("GET", "/queue/simple?.proplist=name,packet-marks"))
            .associate { it.optString("name") to it.optString("packet-marks") }
        // Package profiles whose customers' queues go to the top of the list, above the exemption queues. Not needed for the rest.
        val profilesFirst = try {
            objects(call("GET", "/ip/hotspot/user/profile?.proplist=name,rate-limit,insert-queue-before"))
                .filter { Addons.limitedCard(it.optString("rate-limit")) && it.optString("insert-queue-before") != "bottom" }
                .map { it.optString("name") }
        } catch (e: RouterUnreachable) {
            throw e
        } catch (e: RouterException) {
            emptyList()
        }
        return AddonSnapshot(
            dns = dns,
            mangleComments = mangle.mapNotNull { RouterTags.known(it) }.filter { it.isNotBlank() }.toSet(),
            filterComments = filter.filter { it.isNotBlank() }.toSet(),
            queues = queues,
            natComments = nat.filter { it.isNotBlank() }.toSet(),
            ttlInterfaces = ttl.distinct(),
            profilesFirst = profilesFirst
        )
    }

    // Reconcile only ARAM-TEK rules. Replace a legacy list matcher rather than
    // PATCHing it, which would leave two mutually exclusive matchers on RouterOS.
    internal suspend fun ensureDnsPrereqs() {
        val scheduler = "aramtek-dns-clients"
        val prior=objects(call("GET","/system/scheduler?name=$scheduler&.proplist=comment,name"))
        require(prior.none { it.optString("name")==scheduler && it.optString("comment")!="ARAM-TEK - DNS Subscribers" }) { "Scheduler name already used" }
        val config = JSONObject().put("interval","20s").put("on-event",RouterTags.sources)
            .put("comment","ARAM-TEK - DNS Subscribers").put("disabled","no")
        val sid = findId("/system/scheduler",scheduler)
        if (sid == null) call("PUT","/system/scheduler",config.put("name",scheduler).put("policy","read,write,test"))
        else call("PATCH","/system/scheduler/$sid",config)
        runTemporaryScript("aramtek-dns-init", RouterTags.sources, "read,write,test")
        val guardPath="/ip/firewall/filter"
        val guards=objects(call("GET",guardPath))
        for(proto in listOf("udp","tcp")) {
            val tag="ARAM-TEK - Protect DNS " + proto.uppercase()
            val guard=JSONObject().put("chain","input").put("protocol",proto).put("dst-port","53")
                .put("action","drop").put("connection-state","new").put("src-address-list","!ARAMTEK-DNS-CLIENTS").put("comment",tag)
            if(guards.none { row -> !row.optBoolean("disabled") && guard.keys().asSequence().all { key -> row.optString(key)==guard.optString(key) } })
                addFirst(guardPath,guard)
        }
        val path = "/ip/firewall/nat"
        val existing = objects(call("GET", "$path?.proplist=.id,chain,action,protocol,dst-port,to-ports,src-address-list,in-interface,out-interface,in-interface-list,out-interface-list,comment,disabled,dynamic"))
        val cur = JSONObject(call("GET", "/ip/dns"))
        val body = JSONObject()
        Addons.dnsSettings.forEach { (k, v) -> body.put(k, v) }
        // Never make the router's DNS smaller than it is, and keep the servers it already has.
        val cache = cur.optString("cache-size").filter { it.isDigit() }.toLongOrNull() ?: 0L
        body.put("cache-size", maxOf(cache, Addons.CACHE_SIZE_KIB).toString() + "KiB")
        val queries = cur.optString("max-concurrent-queries").toLongOrNull() ?: 0L
        body.put("max-concurrent-queries", maxOf(queries, Addons.MAX_QUERIES).toString())
        if (cur.optString("servers").isBlank()) body.put("servers", Addons.FALLBACK_DNS_SERVERS)
        // /ip/dns is a single settings page, not a list: it has no id to PATCH. RouterOS 7 sets it with POST .../set.
        labelled(tr("Could not set the router's DNS")) { call("POST", "/ip/dns/set", body) }
        for ((comment, protocol) in listOf(Addons.DNS_TCP to "tcp", Addons.DNS_UDP to "udp")) {
            val fields = Addons.forceDnsRule(protocol)
            val old = existing.filter { it.optString("comment") in setOf(comment,"Force DNS to local router (" + protocol.uppercase() + ")") && !it.optBoolean("dynamic") &&
                it.optString("chain") == "dstnat" && it.optString("action") == "redirect" &&
                it.optString("protocol") == protocol && it.optString("dst-port") == "53" }
            val keep = old.firstOrNull { rule ->
                rule.optString("comment")==comment && listOf("in-interface","out-interface","in-interface-list","out-interface-list").all { rule.optString(it).isBlank() } && !rule.optBoolean("disabled") &&
                    fields.all { (k, v) -> rule.optString(k) == v }
            }
            if (keep == null) {
                val rule = JSONObject().put("comment", comment)
                fields.forEach { (k, v) -> rule.put(k, v) }
                labelled(tr("Could not add the DNS redirect rule")) { addFirst(path, rule) }
            }
            for (rule in old) if (rule !== keep) call("DELETE", "$path/" + rule.getString(".id"))
        }
    }

    /** The first DNS server the router uses, for routers that want a forwarder on every forwarding name. */
    private suspend fun routerDnsServer(): String {
        val cur = JSONObject(call("GET", "/ip/dns"))
        return cur.optString("servers").ifBlank { cur.optString("dynamic-servers") }
            .split(',').map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: Addons.FALLBACK_DNS_SERVERS.substringBefore(',')
    }

    /**
     * Adds the names that are missing, one request each (four at a time), so the router's own words come back if it refuses one.
     * The first name is added alone: if this router wants a forwarder (forward-to) on every forwarding name, it is found out there.
     */
    private suspend fun addDnsNames(dns: AddonDns, have: Set<String>) {
        val missing = dns.domains.filter { it !in have }
        if (missing.isEmpty()) return
        fun body(name: String, forwardTo: String?): JSONObject {
            val o = JSONObject().put("name", name).put("type", "FWD").put("match-subdomain", "yes")
                .put("address-list", dns.list).put("comment", RouterTags.dns(dns.list))
            if (forwardTo != null) o.put("forward-to", forwardTo)
            return o
        }
        var forwardTo: String? = null
        val first = missing.first()
        try {
            call("PUT", "/ip/dns/static", body(first, null))
        } catch (e: RouterUnreachable) {
            throw e
        } catch (e: RouterException) {
            if (!e.message.orEmpty().contains("forward", ignoreCase = true)) {
                throw RouterException(tr("Could not add the DNS name %s", first) + ": " + e.message, e.code)
            }
            forwardTo = routerDnsServer()
            labelled(tr("Could not add the DNS name %s", first)) { call("PUT", "/ip/dns/static", body(first, forwardTo)) }
        }
        for (chunk in missing.drop(1).chunked(4)) {
            coroutineScope {
                chunk.map { n ->
                    async { labelled(tr("Could not add the DNS name %s", n)) { call("PUT", "/ip/dns/static", body(n, forwardTo)) } }
                }.awaitAll()
            }
        }
    }

    /** Removes every name that carries the list's comment. */
    private suspend fun removeDnsNames(list: String) {
        val ids = objects(call("GET", "/ip/dns/static?.proplist=.id,name,type,address-list,comment"))
            .filter { it.optString("comment") in setOf(list,RouterTags.dns(list)) && it.optString("address-list")==list && it.optString("type")=="FWD" && Addons.specs.values.any { spec -> spec.dns?.list==list && spec.dns.domains.contains(it.optString("name")) } }.map { it.optString(".id") }
        for (chunk in ids.chunked(4)) {
            coroutineScope { chunk.map { id -> async { call("DELETE", "/ip/dns/static/$id") } }.awaitAll() }
        }
    }

    /**
     * The exemption queue: a simple queue that only matches a packet mark, with a 1G limit. The owner's own routers have it with
     * target="" ; if this router does not take that through the web service, an omitted target and then 0.0.0.0/0 are tried
     * (the same thing, since the packet mark is what the queue matches).
     */
    private suspend fun addExemptQueue(q: AddonQueue) {
        var firstError: RouterException? = null
        for (target in listOf("", null, "0.0.0.0/0")) {
            val body = JSONObject().put("name", q.name).put("packet-marks", q.mark).put("max-limit", "1G/1G")
                .put("comment", RouterTags.queue(q.name))
            if (target != null) body.put("target", target)
            try {
                addFirst("/queue/simple", body)
                return
            } catch (e: RouterUnreachable) {
                throw e
            } catch (e: RouterException) {
                if (firstError == null) firstError = e
            }
        }
        throw firstError ?: RouterException(tr("Request failed"))
    }

    private suspend fun hotspotServers(): List<JSONObject> =
        objects(call("GET", "/ip/hotspot/profile?.proplist=.id,name,install-hotspot-queue"))

    private suspend fun verifyCardQueueSafety() {
        val path = "/ip/hotspot/profile"
        val before = hotspotServers()
        if (before.isEmpty()) throw RouterException(tr("Could not verify Hotspot queues. Card order was not changed."))
        for (profile in before) {
            when (profile.optString("install-hotspot-queue")) {
                "false", "no" -> Unit
                "true", "yes" -> call("PATCH", "$path/" + profile.getString(".id"),
                    JSONObject().put("install-hotspot-queue", "no"))
                else -> throw RouterException(tr("Could not verify Hotspot queues. Card order was not changed."))
            }
        }
        val after = hotspotServers()
        if (before.map { it.getString(".id") }.toSet() != after.map { it.getString(".id") }.toSet() ||
            after.any { it.optString("install-hotspot-queue") !in setOf("no", "false") }) {
            throw RouterException(tr("Could not verify Hotspot queues. Card order was not changed."))
        }
    }

    internal suspend fun placeCardQueuesLast() {
        val path = "/ip/hotspot/user/profile"
        val limited = objects(call("GET", "$path?.proplist=.id,name,rate-limit,insert-queue-before"))
            .filter { Addons.limitedCard(it.optString("rate-limit")) }
        if (limited.isEmpty()) return
        verifyCardQueueSafety()
        for (p in limited.filter { it.optString("insert-queue-before") != "bottom" }) {
            labelled(tr("Could not change the package profile %s", p.optString("name"))) {
                call("PATCH", "$path/" + p.getString(".id"), JSONObject().put("insert-queue-before", "bottom"))
            }
        }
    }

    suspend fun refreshAddonSettings() {
        migrateTags()
        val snapshot=addonSnapshot()
        val states = Addons.states(snapshot)
        if(listOf(Addons.SPEED_FREE,Addons.SPEED_BLOCK).any { states[it]==AddonState.PARTIAL }) {
            val dns=requireNotNull(Addons.specs.getValue(Addons.SPEED_FREE).dns)
            addDnsNames(dns,snapshot.dns[dns.list].orEmpty())
        }
        val refreshed=if(states.values.contains(AddonState.PARTIAL)) Addons.states(addonSnapshot()) else states
        val active = Addons.specs.values.filter { refreshed[it.id] == AddonState.ON }
        if (active.any { it.needsDns }) ensureDnsPrereqs()
        if (active.any { it.queue != null }) placeCardQueuesLast()
    }

    /** Removes what the add-on made. A DNS list that another add-on still needs stays. */
    private suspend fun removeAddonParts(spec: AddonSpec, keepLists: Set<String>) {
        labelled(tr("Could not remove the firewall rules")) {
            removeByComment("/ip/firewall/mangle", spec.mangle.map { it.comment }.toSet())
            removeByComment("/ip/firewall/filter", spec.filter.map { it.comment }.toSet())
        }
        spec.queue?.let { q ->
            labelled(tr("Could not remove the queue %s", q.name)) {
                objects(call("GET", "/queue/simple?.proplist=.id,name,packet-marks,comment"))
                    .filter { it.optString("comment") in setOf(RouterTags.queue(q.name),"FREE: "+q.name) && it.optString("name") == q.name && it.optString("packet-marks").split(',').contains(q.mark) }
                    .forEach { call("DELETE", "/queue/simple/" + it.optString(".id")) }
            }
        }
        spec.dns?.let { d ->
            if (d.list !in keepLists) labelled(tr("Could not remove the DNS names")) { removeDnsNames(d.list) }
        }
    }

    private suspend fun removeByComment(path: String, comments: Set<String>) {
        if (comments.isEmpty()) return
        objects(call("GET", path))
            .filter { RouterTags.known(it) in comments }
            .forEach { call("DELETE", "$path/" + it.optString(".id")) }
    }

    /**
     * Turns one add-on on. Every step first looks at what is already there, so it can be repeated to finish a half-made one.
     * DNS redirects match subscribers by source address.
     */
    suspend fun enableAddon(id: String) {
        val spec = Addons.specs[id] ?: throw RouterException(tr("Unknown add-on."))
        val snap = addonSnapshot()
        if (spec.needsDns) ensureDnsPrereqs()
        spec.conflict?.let { other ->
            removeAddonParts(Addons.specs.getValue(other), setOfNotNull(spec.dns?.list))
        }
        if (spec.queue != null) placeCardQueuesLast()
        spec.dns?.let { d ->
            val have = snap.dns[d.list].orEmpty()
            if (d.domains.any { it !in have }) {
                addDnsNames(d, have)
                val now = addonSnapshot().dns[d.list].orEmpty()
                val added = d.domains.count { it in now }
                if (added < d.domains.size) {
                    throw RouterException(tr("The router added only %s of %s DNS names.", added, d.domains.size))
                }
            }
        }
        spec.queue?.let { q ->
            if (snap.queues[q.name]?.split(',')?.contains(q.mark) != true) {
                labelled(tr("Could not add the queue %s", q.name)) { addExemptQueue(q) }
            }
        }
        for (r in spec.mangle.filter { it.comment !in snap.mangleComments }) {
            labelled(tr("Could not add the rule \"%s\"", r.comment)) { addFirst("/ip/firewall/mangle", ruleBody(r)) }
        }
        for (r in spec.filter.filter { it.comment !in snap.filterComments }) {
            labelled(tr("Could not add the rule \"%s\"", r.comment)) { addFirst("/ip/firewall/filter", ruleBody(r)) }
        }
        if (Addons.state(spec, addonSnapshot()) != AddonState.ON) {
            throw RouterException(tr("The router did not finish setting this up. Open it again to finish."))
        }
    }

    /** Turns one add-on off: removes only what it made. */
    suspend fun disableAddon(id: String, keepLists: Set<String>) {
        val spec = Addons.specs[id] ?: throw RouterException(tr("Unknown add-on."))
        removeAddonParts(spec, keepLists)
        val snap = addonSnapshot()
        val left = spec.mangle.count { it.comment in snap.mangleComments } +
            spec.filter.count { it.comment in snap.filterComments } +
            (if (spec.queue != null && snap.queues[spec.queue.name]?.split(',')?.contains(spec.queue.mark) == true) 1 else 0)
        if (left > 0) throw RouterException(tr("The router did not remove everything. Try again."))
    }

    /** Stops a phone from sharing the hotspot connection: packets that leave through [iface] get a time-to-live of 1. */
    suspend fun addTtlBlock(iface: String) {
        if (iface.isBlank()) throw RouterException(tr("Choose the port first."))
        if (iface in addonSnapshot().ttlInterfaces) return
        labelled(tr("Could not add the rule \"%s\"", Addons.TTL_COMMENT)) {
            call(
                "PUT", "/ip/firewall/mangle",
                JSONObject().put("chain", "postrouting").put("action", "change-ttl").put("new-ttl", "set:1")
                    .put("out-interface", iface).put("comment", Addons.TTL_COMMENT)
            )
        }
    }

    suspend fun removeTtlBlock(iface: String) {
        objects(call("GET", "/ip/firewall/mangle?.proplist=.id,chain,action,new-ttl,out-interface,comment"))
            .filter {
                it.optString("comment") in setOf(Addons.TTL_COMMENT,"BLOCK: Hotspot sharing (TTL)") && it.optString("chain") == "postrouting" && it.optString("action") == "change-ttl" &&
                    it.optString("new-ttl") == "set:1" && it.optString("out-interface") == iface
            }
            .forEach { call("DELETE", "/ip/firewall/mangle/" + it.optString(".id")) }
    }

    // ---- cards ---------------------------------------------------------------------------

    suspend fun manageHs(row:HsEntry,session:Boolean,action:String,value:String):HotspotCard? {
        require(row.id.matches(Regex("[*][a-fA-F0-9]+")))
        val users="/ip/hotspot/user"
        val active="/ip/hotspot/active"
        if(session){
            val current=JSONObject(call("GET","$active/"+row.id))
            require(current.optString("user")==row.name && current.optString("address")==row.address && current.optString("mac-address")==row.mac)
            if(action=="Disconnect"){call("DELETE","$active/"+row.id);return null}
            if(action=="Temporary speed"){
                timedSpeed(row.name,row.address,value.toInt(),true)
                return null
            }
        }
        val id=if(session) (findId(users,row.name) ?: error(tr("Local account not found"))) else row.id
        val path="$users/$id"
        val o=JSONObject(call("GET",path))
        require(o.optString("name")==row.name && !o.optBoolean("default"))
        val card=toCard(o)
        val email=o.optString("email")
        val changes=JSONObject()
        suspend fun kick(){
            for(item in objects(call("GET","$active?user="+enc(row.name))))
                if(item.optString("user")==row.name) call("DELETE","$active/"+item.getString(".id"))
        }
        suspend fun reset(){call("POST","$users/reset-counters",JSONObject().put("numbers",id))}
        when(action){
            "Share / print" -> {
                require(CardCodec.isCard(email) && o.has("password") && card.password!="*****")
                return card
            }
            "Delete" -> { kick();call("DELETE",path);return null }
            "Reset usage" -> { reset();return null }
            "Enable" -> { require(!card.expired){tr("Extend or renew the expired card")}; changes.put("disabled","no") }
            "Disable" -> changes.put("disabled","yes")
            "Change username" -> {require(value.isNotBlank());changes.put("name",value)}
            "Change password" -> {require(value.isNotEmpty());changes.put("password",value)}
            "Change profile" -> {
                require(listHotspotProfiles().any { it.name==value && (!CardCodec.isCard(email) || it.hasOurScript) }) {tr("Check profile and login script")}
                changes.put("profile",value)
            }
            "Data limit (MB)" -> {val n=value.toLong(); require(n in 0L..100000000L);changes.put("limit-bytes-total",n*1048576L)}
            "Bind MAC" -> {require(Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}").matches(value));changes.put("mac-address",value)}
            "Unbind MAC" -> changes.put("mac-address","00:00:00:00:00:00")
            "New validity","Extend validity","Renew as new" -> {
                require(CardCodec.isCard(email)){tr("Not a managed card")}
                val renew=action=="Renew as new"
                val validity=if(renew) card.validity else CardCodec.changePeriod(card.validity,value,action=="Extend validity")
                val meta=if(email.endsWith(CardCodec.SUFFIX)) CardCodec.metadata(card.batch,card.price)
                    else Regex("<aram=[^>]*>").find(card.comment)?.value.orEmpty()
                changes.put("email",CardCodec.encode(validity))
                if(renew) {
                    require(card.comment.isBlank() || card.comment.startsWith("<aram=") || "first" in CardCodec.tokens(card.comment)) { "Review existing comment first" }
                    kick()
                    reset()
                    changes.put("comment",meta).put("disabled","no")
                } else {
                    val comment=card.comment.replace(Regex("(^| )expired=1(?= |$)"),"").trim()
                    val saved=if(email.endsWith(CardCodec.SUFFIX)) (meta+" "+comment).trim() else comment
                    if(saved!=card.comment) changes.put("comment",saved)
                    if(card.expired) {
                        val end=card.firstTime?.plusSeconds(rosSeconds(validity))
                        require(end!=null && end.isAfter(java.time.LocalDateTime.now())) {tr("Extension must cover the elapsed period")}
                        changes.put("disabled","no")
                    }
                }
            }
            else -> error("Unknown card action")
        }
        call("PATCH",path,changes)
        if(action=="Disable" || action=="Change profile") kick()
        return null
    }

    suspend fun listCards(): List<HotspotCard> =
        objects(call("GET", "/ip/hotspot/user?.proplist=.id,name,password,profile,email,comment,disabled,uptime"))
            .filter { CardCodec.isCard(it.optString("email")) }
            .map { toCard(it) }

    /** Name, profile and comment only: what the background monitor needs to notice first use and expiry. */
    suspend fun cardStates(): Map<String, Pair<String, CardState>> =
        objects(call("GET", "/ip/hotspot/user?.proplist=name,profile,email,comment"))
            .filter { CardCodec.isCard(it.optString("email")) }
            .associate {
                val t = CardCodec.tokens(it.optString("comment"))
                it.optString("name") to (it.optString("profile") to when {
                    "expired" in t -> CardState.EXPIRED
                    "first" in t || "at" in t -> CardState.USED
                    else -> CardState.NEW
                })
            }

    private fun toCard(o: JSONObject): HotspotCard {
        val comment = o.optString("comment")
        val t = CardCodec.tokens(comment)
        val d = CardCodec.details(o.optString("email"), comment)
        return HotspotCard(
            id = o.optString(".id"), name = o.optString("name"), password = o.optString("password"),
            profile = o.optString("profile"), disabled = o.optString("disabled") == "true", comment = comment,
            validity = d.first, batch = d.second, price = d.third, firstAt = t["at"].orEmpty(),
            expired = "expired" in t, uptime = o.optString("uptime")
        )
    }

    suspend fun addCard(name: String, password: String, profile: String, validity: String, batch: String, price: String, limitUptime: String, limitBytes: String) {
        val b = JSONObject().put("name", name).put("profile", profile).put("email", CardCodec.encode(validity))
            .put("comment", CardCodec.metadata(batch, price))
        if (password.isNotEmpty()) b.put("password", password)
        if (limitUptime.isNotBlank()) b.put("limit-uptime", limitUptime)
        if (limitBytes.isNotBlank()) b.put("limit-bytes-total", limitBytes)
        call("PUT", "/ip/hotspot/user", b)
    }

    suspend fun hotspotUserNames(): Set<String> =
        objects(call("GET", "/ip/hotspot/user?.proplist=name")).map { it.optString("name") }.toSet()

    suspend fun deleteHotspotUser(id: String) {
        call("DELETE", "/ip/hotspot/user/$id")
    }

    suspend fun listBindings(): List<Binding> = objects(call("GET", "/ip/hotspot/ip-binding")).map {
        Binding(
            it.optString(".id"), it.optString("address"), CommentCodec.normalizeMac(it.optString("mac-address")),
            it.optString("server"), it.optString("type").ifBlank { "regular" }, it.optString("comment"),
            it.optString("disabled") == "true"
        )
    }

    /** Adds or changes a binding. Type "bypassed" lets the device skip the hotspot login. */
    suspend fun saveBinding(id: String?, address: String, mac: String, type: String, comment: String) {
        val body = JSONObject().put("type", type).put("comment", if(!comment.startsWith("ARAM-TEK - Hotspot Binding - ")) "ARAM-TEK - Hotspot Binding - "+comment else comment)
        if (address.isNotBlank()) body.put("address", address)
        if (mac.isNotBlank()) body.put("mac-address", mac)
        if (id == null) call("PUT", "/ip/hotspot/ip-binding", body) else call("PATCH", "/ip/hotspot/ip-binding/$id", body)
    }

    suspend fun deleteBinding(id: String) {
        call("DELETE", "/ip/hotspot/ip-binding/$id")
    }

    suspend fun bridgeNames(): List<String> = try {
        objects(call("GET", "/interface/bridge?.proplist=name")).map { it.optString("name") }
    } catch (e: RouterException) {
        emptyList()
    }

    private suspend fun interfaceMac(name: String): String =
        objects(call("GET", "/interface?name=" + enc(name))).firstOrNull()?.optString("mac-address").orEmpty()

    suspend fun listDhcpGuards(): List<DhcpGuard> = objects(call("GET", "/ip/dhcp-server/alert")).map {
        DhcpGuard(
            it.optString(".id"), it.optString("interface"), it.optString("valid-server"),
            it.optString("unknown-server").split(',', ' ').map { m -> m.trim() }.filter { m -> m.isNotBlank() }
                .map { m -> CommentCodec.normalizeMac(m) },
            it.optString("disabled") == "true"
        )
    }

    /** Starts watching [iface]. The router's own MAC on it is always valid, so its own DHCP server is not reported. */
    suspend fun addDhcpGuard(iface: String, extraValid: List<String>) {
        val own = interfaceMac(iface)
        val valid = (listOf(own) + extraValid).filter { it.isNotBlank() }.joinToString(",")
        val body = JSONObject().put("interface", iface).put("comment", "ARAM-TEK - DHCP Guard")
        if (valid.isNotBlank()) body.put("valid-server", valid)
        call("PUT", "/ip/dhcp-server/alert", body)
    }

    suspend fun deleteDhcpGuard(id: String) {
        call("DELETE", "/ip/dhcp-server/alert/$id")
    }

    /** Physical port of each MAC address, from the bridge host table. */
    suspend fun bridgePorts(): Map<String, String> = try {
        objects(call("GET", "/interface/bridge/host")).associate {
            CommentCodec.normalizeMac(it.optString("mac-address")) to it.optString("on-interface")
        }
    } catch (e: RouterException) {
        emptyMap()
    }

    /** Unknown DHCP servers reported by the alerts that are on right now, with their ports. */
    suspend fun rogueDhcp(): List<RogueDhcp> {
        val guards = try { listDhcpGuards() } catch (e: RouterException) { return emptyList() }
        val found = guards.filter { !it.disabled }.flatMap { g -> g.unknown.map { g.iface to it } }
        if (found.isEmpty()) return emptyList()
        val ports = bridgePorts()
        return found.distinct().map { (iface, mac) -> RogueDhcp(iface, mac, ports[mac].orEmpty()) }
    }

    suspend fun listProfiles(): List<Profile> = objects(call("GET", "/ppp/profile")).map {
        val comment=it.optString("comment")
        val price=profilePrice(comment)
        Profile(
            id = it.optString(".id"),
            name = it.optString("name"),
            rateLimit = it.optString("rate-limit"),
            localAddress = it.optString("local-address"),
            remoteAddress = it.optString("remote-address"),
            price = price?.amount,
            currency = price?.unit ?: "$",
            extraComment = comment.split("|").map { t -> t.trim() }
                .filter { t -> t.isNotEmpty() && !t.startsWith("price:",true) && !t.startsWith("aram-unit:",true) }.joinToString(" | ")
        )
    }

    private fun priceOf(comment: String): Double? =
        comment.split("|").map { it.trim() }.firstOrNull { it.lowercase().startsWith("price:") }
            ?.substringAfter(":")?.let { billingAmountOrNull(it) }

    private fun profileBody(p: Profile): JSONObject {
        val b = JSONObject().put("name", p.name).put("rate-limit", p.rateLimit)
        if (p.localAddress.isNotBlank()) b.put("local-address", p.localAddress)
        if (p.remoteAddress.isNotBlank()) b.put("remote-address", p.remoteAddress)
        val parts = listOfNotNull(p.extraComment.ifBlank { null }, p.price?.let { profilePriceText(it,p.currency) })
        b.put("comment", parts.joinToString(" | "))
        return b
    }

    suspend fun addProfile(p: Profile) {
        call("PUT", "/ppp/profile", profileBody(p))
    }

    suspend fun updateProfile(p: Profile) {
        call("PATCH", "/ppp/profile/${p.id}", profileBody(p))
    }

    suspend fun deleteProfile(id: String) {
        call("DELETE", "/ppp/profile/$id")
    }

    // ---- open speed (simple queues placed first with a 1G limit) ------------------

    suspend fun listFreeQueues(): List<FreeQueue> =
        objects(call("GET", "/queue/simple?.proplist=.id,name,target,time,disabled,comment"))
            .filter { (it.optString("name")=="free-all" || it.optString("name").startsWith("free-u-") || it.optString("name").startsWith("free-h-")) && it.optString("comment").substringBeforeLast(" until=") in setOf("isp-free",RouterTags.queue(it.optString("name"))) }
            .map {
                FreeQueue(
                    it.optString(".id"), it.optString("name"), it.optString("target"),
                    it.optString("time"), it.optString("disabled") == "true"
                )
            }

    /** Creates or updates a queue and keeps new ones at the top of the list so they match first. */
    suspend fun saveFreeQueue(existingId: String?, name: String, target: String, time: String, disabled: Boolean) {
        val body = JSONObject()
            .put("name", name)
            .put("target", target)
            .put("max-limit", "1G/1G")
            .put("time", time)
            .put("disabled", disabled.toString())
            .put("comment", RouterTags.queue(name))
        if (existingId != null) {
            call("PATCH", "/queue/simple/$existingId", body)
            return
        }
        try {
            call("POST", "/queue/simple/add", JSONObject(body.toString()).put("place-before", "0"))
        } catch (e: Exception) {
            // Empty queue list or an older build: add it normally, then try to move it first.
            call("PUT", "/queue/simple", body)
            try {
                val id = objects(call("GET", "/queue/simple?.proplist=.id,name")).first { it.optString("name") == name }.optString(".id")
                val first = objects(call("GET", "/queue/simple?.proplist=.id")).first().optString(".id")
                if (id != first) call("POST", "/queue/simple/move", JSONObject().put("numbers", id).put("destination", first))
            } catch (e2: Exception) {
                // Left where it is; the user can drag it up in WinBox.
            }
        }
    }

    suspend fun deleteQueue(id: String) {
        call("DELETE", "/queue/simple/$id")
    }
}
