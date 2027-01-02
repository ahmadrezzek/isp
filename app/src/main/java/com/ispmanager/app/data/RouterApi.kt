package com.ispmanager.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.ConnectionPool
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

// Synchronous OkHttp calls bypass the dispatcher limit. Share the phone's budget
// between dashboards, route probes and monitors, separate from RouterOS max-sessions.
private val routerRequests = Semaphore(5)

/** Thin wrapper over the RouterOS v7 REST API (/rest). */
class RouterApi(
    private val conn: RouterConn,
    /** Seconds to wait for an answer. The setup wizard waits longer: signing a certificate can take a while. */
    readSeconds: Long = 20,
    connectSeconds: Long = 8,
    private val routeCurrent: () -> Boolean = { true },
    private val allowPlainHttp:Boolean=false,
    private val retryReads: Boolean = true
) {
    private val trust = PinningTrustManager(conn.certFingerprint)
    private val base = "${if (conn.useHttps) "https" else "http"}://${conn.host}:${conn.port}/rest"

    val seenFingerprint: String? get() = trust.seen

    /** The connection this object was made with. */
    fun connection(): RouterConn = conn
    internal fun ensureCurrentRoute(){if(!routeCurrent())throw kotlinx.coroutines.CancellationException("Router route changed")}

    @Volatile private var client: OkHttpClient = OkHttpClient.Builder().apply {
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

    /** Retire stale pooled sockets without cancelling other in-flight requests. */
    @Synchronized private fun retire(failed: OkHttpClient) {
        if (client !== failed) return
        client = failed.newBuilder().connectionPool(ConnectionPool()).build()
        failed.connectionPool.evictAll()
    }

    internal suspend fun call(method: String, path: String, body: JSONObject? = null): String {
        try {
            return routerRequests.withPermit { executeRequest(method, path, body, retry = false) }
        } catch (e: RouterUnreachable) {
            // No replay of a mutation, HTTP rejection, TLS problem or cancelled request.
            if (method != "GET" || !retryReads || e.cause is javax.net.ssl.SSLException) throw e
            delay(250)
            return routerRequests.withPermit { executeRequest(method, path, body, retry = true) }
        }
    }

    private suspend fun executeRequest(method: String, path: String, body: JSONObject?, retry: Boolean): String =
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
            val transport = client
            val requestCall = transport.newCall(request)
            if (retry) requestCall.timeout().timeout(6, TimeUnit.SECONDS)
            fun send(): String = requestCall.execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw RouterException(errorText(response.code, text), response.code,setupEndpoint(path))
                text
            }
            try {
                if (method != "GET") send() else suspendCancellableCoroutine<String> { result ->
                    result.invokeOnCancellation { requestCall.cancel() }
                    result.resumeWith(runCatching { send() })
                }
            } catch (e: IOException) {
                if (!requestCall.isCanceled()) retire(transport)
                val fp=trust.seen
                if(conn.useHttps && fp!=null && !certificatePinMatches(conn.certFingerprint,fp))
                    throw VerifyHttps(conn.host,conn.port,fp,conn.certFingerprint)
                if(conn.useHttps && e is javax.net.ssl.SSLException && (fp!=null || !conn.certFingerprint.isNullOrBlank()))
                    throw RouterTlsFailure(tr("Router TLS verification failed. Check the certificate and device clock."))
                throw RouterUnreachable(tr("Cannot reach the router: %s", e.message ?: e.javaClass.simpleName)).also { it.initCause(e) }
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
            .map {
                val name=it.optString("name")
                val disabled=routerBoolean(it.optString("disabled"))
                if(name.isBlank() || disabled==null)throw RouterException("Subscriber status unreadable")
                Triple(name,it.optString("comment"),disabled)
            }.also{rows->if(rows.map{it.first}.distinct().size!=rows.size)throw RouterException("Duplicate subscriber names")}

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
        for (o in objects(call("GET", "/tool/netwatch?.proplist=.id,host,comment,interval,disabled,status,since"))) {
            val comment = o.optString("comment")
            if (SectorCodec.isSector(comment)) {
                SectorCodec.parse(
                    o.optString(".id"), o.optString("host"), comment,
                    o.optString("interval"), if(o.optBoolean("disabled"))"disabled" else o.optString("status"), o.optString("since")
                )?.let { sectors += it }
            } else if (comment.startsWith("Dish |")) {
                dishes += DishWatch(
                    id = o.optString(".id"),
                    host = o.optString("host"),
                    user = comment.substringAfter("|").trim(),
                    status = if(o.optBoolean("disabled"))"disabled" else o.optString("status"),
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
        .mapNotNull {
            val running=routerBoolean(it.optString("running")) ?: return@mapNotNull null
            val disabled=routerBoolean(it.optString("disabled")) ?: return@mapNotNull null
            val name=it.optString("name").takeIf{n->n.isNotBlank()} ?: return@mapNotNull null
            Port(name,it.optString("type"),running,disabled,it.optString("comment"))
        }.groupBy{it.name}.values.mapNotNull{it.singleOrNull()}

    /** Link speed and duplex for ethernet ports. Returns name -> (rate, fullDuplex). */
    suspend fun ethernetStatus(names: List<String>): Map<String, Pair<String, Boolean?>> {
        if (names.isEmpty()) return emptyMap()
        val body = JSONObject().put("numbers", names.joinToString(",")).put("once", "")
        return objects(call("POST", "/interface/ethernet/monitor", body)).groupBy{it.optString("name")}
            .mapNotNull{(name,rows)->
                if(name !in names || rows.size!=1)return@mapNotNull null
                val row=rows.single()
                name to (row.optString("rate") to routerBoolean(row.optString("full-duplex")))
            }.toMap()
    }

    /** Current rx/tx bits per second. Returns name -> (rx, tx). */
    suspend fun trafficNow(names: List<String>): Map<String, Pair<Long, Long>> {
        if (names.isEmpty()) return emptyMap()
        val body = JSONObject().put("interface", names.joinToString(",")).put("once", "")
        return trafficMeasurements(objects(call("POST", "/interface/monitor-traffic", body)),names)
    }

    // ---- Ping from the router -----------------------------------------------
    suspend fun ping(address: String, count: Int = 4): PingResult {
        require(count in 1..100)
        val body = JSONObject().put("address", address).put("count", count.toString())
        return pingMeasurement(objects(call("POST", "/ping", body)),count)
    }

    // ---- Default gateway (for the connection checks on the main screen) ---------------------

    private fun isIpv4(s:String)=s.split('.').let{parts->parts.size==4 && parts.all{it.isNotBlank() && it.all(Char::isDigit) && it.toIntOrNull()?.let{n->n in 0..255}==true}}

    /**
     * The address of the next hop on the router's active default route, or null if it cannot be found.
     * A PPP connection has the interface name as its gateway, so then the address at the other end of the link is used.
     */
    private suspend fun activeDefaultRoutes(): List<JSONObject> =
        defaultRouteRows(objects(call("GET", "/ip/route?dst-address=" + enc("0.0.0.0/0") +
            "&.proplist=dst-address,gateway,immediate-gw,distance,active,disabled,routing-table")))

    suspend fun defaultGateway(): String? {
        val candidates=activeDefaultRoutes().map { r ->
            val immediate=r.optString("immediate-gw").substringBefore('%').trim()
            val gateway=r.optString("gateway").substringBefore('%').trim()
            when {
                isIpv4(immediate)->immediate
                isIpv4(gateway)->gateway
                gateway.isNotBlank()->peerAddress(gateway)
                else->null
            }
        }
        return agreedMeasurement(candidates)
    }

    /** The interface the active default route leaves through: the WAN port, or the connection's own name for PPPoE. */


    /** The address at the far end of a point-to-point interface (PPPoE, L2TP ...), taken from its address entry. */
    private suspend fun peerAddress(iface: String): String? =
        objects(call("GET", "/ip/address?interface=" + enc(iface) + "&.proplist=interface,address,network"))
            .filter{it.optString("interface")==iface}.mapNotNull { o ->
                val own = o.optString("address").substringBefore('/')
                o.optString("network").takeIf { isIpv4(it) && it != own }
            }.distinct().singleOrNull()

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
        return agreedMeasurement(activeDefaultRoutes().map {
            Addons.gatewayInterface(it.optString("immediate-gw"), it.optString("gateway"))
        })
    }

    private val backupFileFields=".id,name,size,creation-time,last-modified"
    private suspend fun backupFileByName(name:String):RouterFile? {
        val rows=objects(call("GET","/file?name="+enc(name)+"&.proplist="+backupFileFields))
            .filter{it.optString("name")==name}
        require(rows.size<=1){"Duplicate router file name"}
        return rows.singleOrNull()?.let(::backupFile)
    }

    /** Save a new binary and text export. Never overwrite a previous file or report an unconfirmed pair. */
    suspend fun createBackup(name: String):List<RouterFile> {
        require(validBackupBase(name))
        require(backupFileByName("$name.backup")==null && backupFileByName("$name.rsc")==null){"Backup name already exists"}
        call("POST", "/system/backup/save", JSONObject().put("name", name))
        val binary=backupFileByName("$name.backup")
        require(binary!=null && binary.sizeBytes>0 && validBackupId(binary.id)){"Binary backup not confirmed"}
        require(backupFileByName("$name.rsc")==null){"Export filename changed"}
        call("POST", "/export", JSONObject().put("file", name))
        val files=listBackupFiles()
        val pair=exactBackupPair(files,name)
        require(pair!=null && pair.first()==binary){"Backup pair not confirmed"}
        return files
    }

    suspend fun listBackupFiles(): List<RouterFile> = objects(call("GET", "/file?.proplist="+backupFileFields))
        .filter { val n=it.optString("name");n.endsWith(".backup") || n.endsWith(".rsc") }
        .map(::backupFile).sortedByDescending{it.created}

    internal suspend fun deleteOwnedAutoBackup(pair:List<RouterFile>) {
        require(pair.size==2)
        val name=pair.first().name.substringBeforeLast('.')
        require(exactBackupPair(pair,name)==pair && name.matches(Regex("isp-auto-[0-9]{8}-[0-9]{6}"))){"Not an owned automatic backup"}
        val current=listBackupFiles()
        require(exactBackupPair(current,name)==pair){"Backup pair changed"}
        for(f in pair){
            require(backupFileByName(f.name)==f && validBackupId(f.id)){"Backup file changed"}
            call("DELETE","/file/"+f.id)
        }
    }

    /** Transfer once, then stream bytes from RouterOS in base64 pieces to verify SHA-256 on the phone.
     * No binary bytes are saved to phone storage or logged, and an unsupported read command blocks restore.
     */
    internal suspend fun stageRestoreFile(name:String,plan:RestorePlan,current:()->Boolean,progress:(Long)->Unit):VerifiedRestoreFile {
        require(name.matches(Regex("aram-restore-[0-9]+-[a-f0-9]{16}[.]backup")) && current())
        require(backupFileByName(name)==null){"Restore filename already exists"}
        val url="http://10.99.0.1:8080/routers/${plan.router}/backups/${plan.copy}/restore"
        try {
            call("POST","/tool/fetch",JSONObject().put("url",url).put("http-header-field","X-Restore: "+plan.ticket)
                .put("dst-path",name).put("http-max-redirect-count","0"))
        } catch(e:VerifyHttps){throw e}
        catch(e:RouterTlsFailure){throw e}
        catch(e:RouterException){if(e.code in listOf(401,403))throw e /* ambiguous response: read only */}
        check(current())
        val before=backupFileByName(name)
        require(before!=null && before.sizeBytes==plan.size && validBackupId(before.id)){"Transfer size not confirmed"}
        val valid=verifyBackupDigest(plan.size,plan.digest,current,{offset,count->
            val script=":local d [/file/read file=\"$name\" offset=$offset chunk-size=$count as-value]; :put [:convert (\$d->\"data\") from=raw to=base64]"
            call("POST","/execute",JSONObject().put("script",script).put("as-string",""))
        },progress)
        require(valid && current() && backupFileByName(name)==before){"Transfer SHA-256 not confirmed"}
        return VerifiedRestoreFile(before,plan)
    }

    internal suspend fun loadVerifiedBackup(staged:VerifiedRestoreFile,current:()->Boolean):RestoreOutcome {
        val file=staged.file
        val plan=staged.plan
        require(file.sizeBytes==plan.size && backupHash(plan.digest))
        require(file.name.matches(Regex("aram-restore-[0-9]+-[a-f0-9]{16}[.]backup")) && validBackupId(file.id))
        require(current()){"Restore target changed"}
        val live=identity()
        require(live.serial==plan.serial && live.version==plan.version && current()){"Restore identity changed"}
        require(backupFileByName(file.name)==file && current()){"Staged backup changed"}
        return requestRestore(current){call("POST","/system/backup/load",JSONObject().put("name",file.name).put("password",""))}
    }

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

    /** Only an exact, successful file-list read can establish absence. Never confuse a failed read with no file. */
    internal suspend fun readHotspotFile(name:String):String? {
        val matches=objects(call("GET","/file?name="+enc(name)+"&.proplist=.id,name,size"))
            .filter{it.optString("name")==name}
        if(matches.isEmpty())return null
        val row=matches.single()
        val id=row.getString(".id")
        require(id.matches(Regex("[*][a-fA-F0-9]+"))){"Invalid router file identity"}
        val size=row.getString("size").toLongOrNull()?.takeIf{it>=0} ?: error("Router file size is unknown")
        val live=JSONObject(call("GET","/file/$id"))
        require(live.optString(".id")==id && live.optString("name")==name && live.has("contents") && !live.isNull("contents")) {
            "Router file contents not confirmed"
        }
        val contents=live.getString("contents")
        require(contents.toByteArray(Charsets.UTF_8).size.toLong()==size){"Router file contents may be incomplete"}
        return contents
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
     * refuse the write rather than writing to the wrong place.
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
        objects(call("GET", "/ppp/active?.proplist=name")).map {
            it.optString("name").takeIf{n->n.isNotBlank()} ?: throw RouterException("PPP session name unreadable")
        }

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
        val names = objects(call("GET", "/ip/hotspot/user?.proplist=name,email,default"))
            .filter { !it.optBoolean("default") && CardCodec.isCard(it.optString("email")) }.map { it.optString("name") }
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
        val servers = objects(call("GET", "/ip/hotspot")).map {
            HotspotServer(it.optString(".id"),it.optString("name"),it.optString("interface"),
                it.optString("profile"),it.optString("address-pool"),it.optBoolean("disabled"))
        }
        val profiles = listHotspotProfiles()
        val users = objects(call("GET", "/ip/hotspot/user?.proplist=name,default")).count{!it.optBoolean("default")}
        val active = objects(call("GET", "/ip/hotspot/active?.proplist=user")).size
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
            val queues = objects(call("GET", "/queue/simple?.proplist=name,packet-marks,disabled,comment"))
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
        val profile=listHotspotProfiles().singleOrNull{it.id==id} ?: error("Profile not found")
        require(objects(call("GET","/ip/hotspot/user?.proplist=profile")).none{it.optString("profile")==profile.name}){"Profile still in use"}
        call("DELETE", "/ip/hotspot/user/profile/$id")
    }

    /** Adds this app's part to the profile's login script, keeping whatever script was already there. */
    private suspend fun updateLoginScript(profile:HotspotProfile,install:Boolean) {
        val live=listHotspotProfiles().singleOrNull{it.id==profile.id && it.name==profile.name}
        require(live?.onLogin==profile.onLogin){"Profile changed; refresh before editing"}
        if(!install)require(listCards().none{it.profile==profile.name && !it.expired}){"This profile still has managed cards"}
        val desired=if(install)HotspotScripts.withOurs(profile.onLogin) else HotspotScripts.strip(profile.onLogin)
        call("PATCH", "/ip/hotspot/user/profile/${profile.id}", JSONObject().put("on-login",desired))
        require(listHotspotProfiles().singleOrNull{it.id==profile.id && it.name==profile.name}?.onLogin?.trim()==desired.trim()){"Login script not confirmed"}
    }
    suspend fun installLoginScript(profile:HotspotProfile)=updateLoginScript(profile,true)
    suspend fun removeLoginScript(profile:HotspotProfile)=updateLoginScript(profile,false)

    private suspend fun findId(path: String, name: String): String? =
        objects(call("GET", path + "?name=" + enc(name))).firstOrNull()?.optString(".id")

    private suspend fun expiryPart(path:String):JSONObject? {
        val matches=objects(call("GET",path+"?name="+enc(HotspotScripts.MONITOR))).filter{it.optString("name")==HotspotScripts.MONITOR}
        require(matches.size<=1){"Duplicate expiry components"}
        return matches.singleOrNull()?.also{require(it.optString(".id").matches(Regex("[*][a-fA-F0-9]+")))}
    }
    private fun expiryScript(o:JSONObject)=o.optString("source").replace("\r\n","\n").trim()==HotspotScripts.MONITOR_SOURCE.trim()
    private fun expirySchedule(o:JSONObject)=o.optString("on-event")==HotspotScripts.MONITOR && cardDuration(o.optString("interval"))==60L
    private fun ownedExpiry(o:JSONObject,script:Boolean)=o.optString("comment")==RouterTags.scheduler(HotspotScripts.MONITOR) ||
        (o.optString("comment").isBlank() && if(script)expiryScript(o) else expirySchedule(o))
    suspend fun monitorInstalled(): Boolean {
        val script=expiryPart("/system/script") ?: return false
        val scheduler=expiryPart("/system/scheduler") ?: return false
        return ownedExpiry(script,true) && ownedExpiry(scheduler,false) && expiryScript(script) &&
            expirySchedule(scheduler) && !scheduler.optBoolean("disabled")
    }
    suspend fun requireCardProfile(name:String) {
        require(listHotspotProfiles().singleOrNull{it.name==name}?.hasOurScript==true && monitorInstalled()) {
            "Confirm the profile login script and expiry scheduler before creating or renewing cards"
        }
    }

    /** Refuse to overwrite similarly named components installed by another administrator. */
    suspend fun installMonitor() {
        val script=expiryPart("/system/script")
        val scheduler=expiryPart("/system/scheduler")
        require(script==null || ownedExpiry(script,true)){"Expiry script belongs to another configuration"}
        require(scheduler==null || ownedExpiry(scheduler,false)){"Expiry scheduler belongs to another configuration"}
        val policy = "read,write,policy,test"
        val sb = JSONObject().put("name", HotspotScripts.MONITOR).put("comment",RouterTags.scheduler(HotspotScripts.MONITOR)).put("source", HotspotScripts.MONITOR_SOURCE).put("policy", policy)
        if(script==null)call("PUT","/system/script",sb) else call("PATCH","/system/script/"+script.getString(".id"),sb)
        val cb = JSONObject().put("name", HotspotScripts.MONITOR).put("comment",RouterTags.scheduler(HotspotScripts.MONITOR)).put("on-event", HotspotScripts.MONITOR)
            .put("interval", "1m").put("disabled", "no").put("policy", policy).put("start-time", "00:00:00")
        if(scheduler==null)call("PUT","/system/scheduler",cb) else call("PATCH","/system/scheduler/"+scheduler.getString(".id"),cb)
        require(monitorInstalled()){"Expiry installation not confirmed"}
    }

    suspend fun removeMonitor() {
        require(listCards().none{!it.expired}){"Managed cards still depend on expiry"}
        val script=expiryPart("/system/script")
        val scheduler=expiryPart("/system/scheduler")
        require(script==null || ownedExpiry(script,true)){"Expiry script belongs to another configuration"}
        require(scheduler==null || ownedExpiry(scheduler,false)){"Expiry scheduler belongs to another configuration"}
        scheduler?.let{call("DELETE","/system/scheduler/"+it.getString(".id"))}
        script?.let{call("DELETE","/system/script/"+it.getString(".id"))}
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
        val service = webService()
        val id = service.getString(".id")
        val change = JSONObject().put("certificate", certificate).put("port", port.toString()).put("disabled", "false")
        change.includeSessionIncrease(service)
        call("PATCH", "/ip/service/$id", change)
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

    private suspend fun shamCashRows(): List<JSONObject> {
        val path = "/ip/firewall/address-list?list=${Addons.SHAM_LIST}&.proplist=.id,list,address,comment,dynamic,disabled"
        val hosts = requireNotNull(Addons.specs.getValue(Addons.SHAM_CASH).dns)
        return objects(call("GET", path)).filter {
            it.optString("list") == hosts.list && it.optString("comment") == Addons.SHAM_TAG &&
                !it.optBoolean("dynamic") && it.optString("address") in hosts.domains
        }
    }

    private suspend fun removeLegacyShamCash() {
        for (row in shamCashRows()) call("DELETE", "/ip/firewall/address-list/" + row.getString(".id"))
        removeObsoleteShamCashDomain()
    }

    private suspend fun removeObsoleteShamCashDomain() {
        val path = "/ip/dns/static"
        for (row in objects(call("GET", "$path?.proplist=.id,type,address-list,comment,name"))) {
            if (row.optString("comment") == RouterTags.dns(Addons.SHAM_LIST) &&
                row.optString("address-list") == Addons.SHAM_LIST && row.optString("type") == "FWD" &&
                row.optString("name") == "shamcash.com") {
                call("DELETE", "$path/" + row.getString(".id"))
            }
        }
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
            profilesFirst = profilesFirst,
            legacyShamCashHosts = shamCashRows().map { it.getString("address") }.toSet()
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
            .filter { it.optString("comment") in setOf(list,RouterTags.dns(list)) && it.optString("address-list")==list && it.optString("type")=="FWD" && (Addons.specs.values.mapNotNull { spec -> spec.dns } + Addons.legacyDns.values).any { dns -> dns.list == list && it.optString("name") in dns.domains } }.map { it.optString(".id") }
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
        if (states[Addons.SHAM_CASH] == AddonState.PARTIAL) enableAddon(Addons.SHAM_CASH)
        for ((id, rules) in Addons.legacyRules) {
            if ((id == Addons.PUBG && states[id] == AddonState.PARTIAL) ||
                rules.any { it.comment in snapshot.mangleComments }) enableAddon(id)
        }
        if(listOf(Addons.SPEED_FREE,Addons.SPEED_BLOCK).any { states[it]==AddonState.PARTIAL }) {
            val dns=requireNotNull(Addons.specs.getValue(Addons.SPEED_FREE).dns)
            addDnsNames(dns,snapshot.dns[dns.list].orEmpty())
        }
        val refreshed=if(states.values.contains(AddonState.PARTIAL)) Addons.states(addonSnapshot()) else states
        val active = Addons.specs.values.filter { refreshed[it.id] == AddonState.ON }
        if (active.any { it.needsDns }) ensureDnsPrereqs()
        if (active.any { it.queue != null }) placeCardQueuesLast()
    }

    private suspend fun removeLegacyMatchers(id: String) {
        val dns = Addons.legacyDns[id] ?: return
        removeDnsNames(dns.list)
        removeByComment("/ip/firewall/mangle", Addons.legacyRules.getValue(id).map { it.comment }.toSet())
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
        if (id == Addons.SHAM_CASH) removeLegacyShamCash()
        removeLegacyMatchers(id)
        if (Addons.state(spec, addonSnapshot()) != AddonState.ON) {
            throw RouterException(tr("The router did not finish setting this up. Open it again to finish."))
        }
    }

    /** Turns one add-on off: removes only what it made. */
    suspend fun disableAddon(id: String, keepLists: Set<String>) {
        val spec = Addons.specs[id] ?: throw RouterException(tr("Unknown add-on."))
        removeLegacyMatchers(id)
        removeAddonParts(spec, keepLists)
        if (id == Addons.SHAM_CASH) removeLegacyShamCash()
        val snap = addonSnapshot()
        val left = spec.mangle.count { it.comment in snap.mangleComments } +
            spec.filter.count { it.comment in snap.filterComments } +
            (if (spec.queue != null && snap.queues[spec.queue.name]?.split(',')?.contains(spec.queue.mark) == true) 1 else 0)
        if (left > 0 || (id == Addons.SHAM_CASH && snap.legacyShamCashHosts.isNotEmpty())) throw RouterException(tr("The router did not remove everything. Try again."))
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

    suspend fun manageHs(row:HsEntry,session:Boolean,action:String,value:String,archive:(HotspotCard)->Unit):HotspotCard? {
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
        val id=if(session) (objects(call("GET","$users?name="+enc(row.name))).filter{it.optString("name")==row.name && !it.optBoolean("default")}.singleOrNull()?.optString(".id") ?: error(tr("Local account not found"))) else row.id
        require(id.matches(Regex("[*][a-fA-F0-9]+")))
        val path="$users/$id"
        val o=JSONObject(call("GET",path))
        require(o.optString("name")==row.name && !o.optBoolean("default"))
        require(o.optString(".id")==id){"Account identity changed"}
        if(!session)require(row.rawComment==o.optString("comment") && row.email==o.optString("email") &&
            row.profile==o.optString("profile") && row.disabled==o.optBoolean("disabled")){"Account changed; refresh the list"}
        val card=toCard(o)
        val email=o.optString("email")
        val managed=CardCodec.isCard(email)
        if(managed && action!="Share / print")require(!hasAmbiguousMetadata(card.comment)){"Card metadata needs review"}
        suspend fun archiveLive(allowFirstUse:Boolean=false){
            if(!managed)return
            val all=listCards()
            val live=all.singleOrNull{it.id==card.id && it.name==card.name} ?: error("Card changed; refresh the list")
            val key=cardSaleKey(live)
            val cid=cardIdentity(live.comment)?.first
            require(all.count{cardSaleKey(it)==key || cid!=null && cardIdentity(it.comment)?.first==cid}==1){"Duplicate card identity; review before editing"}
            require(live.email==card.email && live.profile==card.profile &&
                (live.comment==card.comment && live.state==card.state ||
                 allowFirstUse && card.state==CardState.NEW && cardIdentity(live.comment)==cardIdentity(card.comment) &&
                 live.batch==card.batch && live.price==card.price)){"Card changed; refresh the list"}
            archive(live)
        }
        val changes=JSONObject()
        suspend fun kick(){
            for(item in objects(call("GET","$active?user="+enc(row.name)))) {
                if(item.optString("user")!=row.name)continue
                val activeId=item.getString(".id")
                require(activeId.matches(Regex("[*][a-fA-F0-9]+")))
                val current=JSONObject(call("GET","$active/$activeId"))
                require(current.optString("user")==row.name && current.optString("address")==item.optString("address") &&
                    current.optString("mac-address")==item.optString("mac-address")){"Session changed; refresh the list"}
                call("DELETE","$active/$activeId")
            }
        }
        suspend fun reset(){call("POST","$users/reset-counters",JSONObject().put("numbers",id))}
        when(action){
            "Share / print" -> {
                require(CardCodec.isCard(email) && o.has("password") && card.password!="*****")
                return card
            }
            "Delete" -> {
                if(managed){
                    archiveLive()
                    call("PATCH",path,JSONObject().put("disabled","yes"))
                    require(JSONObject(call("GET",path)).optBoolean("disabled")){"Disable not confirmed"}
                    kick()
                    archiveLive(true)
                } else kick()
                call("DELETE",path)
                return null
            }
            "Reset usage" -> {
                require(!managed || card.state!=CardState.NEW){"Unused managed card does not need a reset"}
                archiveLive();reset();return null
            }
            "Enable" -> {
                if(managed) {
                    requireCardProfile(card.profile)
                    require(!card.expired && (card.state==CardState.NEW || isValidityCurrent(card,card.validity))){tr("Extend or renew the expired card")}
                }
                changes.put("disabled","no")
            }
            "Disable" -> changes.put("disabled","yes")
            "Change username" -> {
                require(value.isNotBlank())
                if(managed) {
                    require(cardIdentity(card.comment)!=null){"Renew the legacy card before renaming it"}
                    archiveLive()
                }
                changes.put("name",value)
            }
            "Change password" -> {require(value.isNotEmpty());changes.put("password",value)}
            "Change profile" -> {
                if(managed)requireCardProfile(value)
                else require(listHotspotProfiles().any { it.name==value }) {tr("Check profile and login script")}
                changes.put("profile",value)
            }
            "Data limit (MB)" -> {val n=value.toLong(); require(n in 0L..100000000L);changes.put("limit-bytes-total",n*1048576L)}
            "Bind MAC" -> {require(Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}").matches(value));changes.put("mac-address",value)}
            "Unbind MAC" -> changes.put("mac-address","00:00:00:00:00:00")
            "New validity","Extend validity","Renew as new" -> {
                require(CardCodec.isCard(email)){tr("Not a managed card")}
                requireCardProfile(card.profile)
                archiveLive()
                val renew=action=="Renew as new"
                val validity=if(renew) card.validity else CardCodec.changePeriod(card.validity,value,action=="Extend validity")
                val newEmail=CardCodec.encode(validity)
                val meta=if(email.endsWith(CardCodec.SUFFIX)) CardCodec.metadata(card.batch,card.price)
                    else Regex("<aram=[^>]*>").find(card.comment)?.value.orEmpty()
                changes.put("email",newEmail)
                if(renew) {
                    val newComment=CardCodec.renewalComment(card)
                    // Stop logins before resetting. Failure keeps the account disabled for manual review.
                    try {
                        call("PATCH",path,JSONObject().put("disabled","yes"))
                        require(JSONObject(call("GET",path)).optBoolean("disabled")){"Disable not confirmed"}
                        kick()
                        // Do not reset if first use raced with disable; archive the live cycle first.
                        archiveLive()
                        reset()
                        call("PATCH",path,changes.put("comment",newComment).put("disabled","yes"))
                        val verified=toCard(JSONObject(call("GET",path)))
                        require(verified.name==card.name && verified.id==card.id && verified.comment==newComment &&
                            verified.email==newEmail && verified.disabled && verified.state==CardState.NEW){"Renewal not confirmed"}
                        call("PATCH",path,JSONObject().put("disabled","no"))
                        val enabled=toCard(JSONObject(call("GET",path)))
                        require(enabled.id==card.id && enabled.name==card.name && cardIdentity(enabled.comment)==cardIdentity(newComment) &&
                            enabled.email==newEmail && !enabled.disabled){"Enable not confirmed"}
                    } catch(e:kotlinx.coroutines.CancellationException){throw e}
                      catch(e:Exception){throw IllegalStateException("Renewal not confirmed. Review account status before retrying.")}
                    return null
                } else {
                    require(card.state==CardState.NEW || isValidityCurrent(card,validity)) {tr("Extension must cover the elapsed period")}
                    val comment=card.comment.replace(Regex("(^| )expired=1(?= |$)"),"").trim()
                    val saved=if(email.endsWith(CardCodec.SUFFIX)) (meta+" "+comment).trim() else comment
                    if(saved!=card.comment) changes.put("comment",saved)
                    if(card.expired)changes.put("disabled","no")
                }
            }
            else -> error("Unknown card action")
        }
        call("PATCH",path,changes)
        if(action=="Disable" || action=="Change profile") kick()
        return null
    }

    private suspend fun isValidityCurrent(card:HotspotCard,validity:String):Boolean {
        val clock=setupRead("/system/clock")
        val now=parseRosDateTime(clock.optString("date")+" "+clock.optString("time")) ?: return false
        val first=card.firstTime ?: return false
        if(first.isAfter(now) || cardDuration(CardCodec.tokens(card.comment)["first"].orEmpty())?.let{it>0}!=true)return false
        val duration=cardDuration(validity)?.takeIf{it>0} ?: return false
        return first.plusSeconds(duration).isAfter(now)
    }

    private val cardFields=".id,name,password,profile,email,comment,disabled,uptime,limit-uptime,limit-bytes-total,bytes-in,bytes-out"
    suspend fun listCards(): List<HotspotCard> =
        objects(call("GET", "/ip/hotspot/user?.proplist="+cardFields))
            .filter { CardCodec.isCard(it.optString("email")) }.map { toCard(it) }

    /** Background monitor uses the same state as the card list, without reading credentials. */
    suspend fun cardStates(): Map<String, Pair<String, CardState>> =
        objects(call("GET", "/ip/hotspot/user?.proplist=name,profile,email,comment,uptime,bytes-in,bytes-out"))
            .filter { CardCodec.isCard(it.optString("email")) }.map{toCard(it)}
            .associate { it.name to (it.profile to it.state) }

    private fun toCard(o: JSONObject): HotspotCard {
        val comment = o.optString("comment")
        val t = CardCodec.tokens(comment)
        val email=o.optString("email")
        val d = CardCodec.details(email, comment)
        return HotspotCard(
            id = o.optString(".id"), name = o.optString("name"), password = o.optString("password"),
            profile = o.optString("profile"), disabled = o.optBoolean("disabled"), comment = comment,
            validity = d.first, batch = d.second, price = d.third, firstAt = t["at"].orEmpty(),
            expired = t["expired"]=="1", uptime = o.optString("uptime"),email=email,
            limitUptime=o.optString("limit-uptime"),limitBytes=o.optString("limit-bytes-total"),
            bytesIn=o.optLong("bytes-in"),bytesOut=o.optLong("bytes-out"),passwordReadable=o.has("password") && !o.isNull("password")
        )
    }

    internal suspend fun addConfirmedCard(name:String,password:String,expected:CardExpectation) {
        val path="/ip/hotspot/user"
        suspend fun find()=objects(call("GET",path+"?name="+enc(name)+"&.proplist="+cardFields)).filter{it.optString("name")==name}
        val before=find()
        if(before.isNotEmpty()){
            require(before.singleOrNull()?.let{expected.matches(toCard(it),name,password)}==true){"Card code conflicts with a router account"}
            return
        }
        val b=JSONObject().put("name",name).put("profile",expected.profile).put("email",CardCodec.encode(expected.validity))
            .put("comment",CardCodec.issuanceComment(expected.batch,expected.price,name)).put("password",password)
        if(expected.uptime.isNotBlank())b.put("limit-uptime",expected.uptime)
        if(expected.bytes.isNotBlank())b.put("limit-bytes-total",expected.bytes)
        try { call("PUT",path,b) }
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){ /* response may have been lost; read, do not retry */ }
        require(find().singleOrNull()?.let{it.has("password") && expected.matches(toCard(it),name,password)}==true) {
            "Card creation not confirmed; reopen the saved draft"
        }
    }

    suspend fun hotspotUserNames(): Set<String> =
        objects(call("GET", "/ip/hotspot/user?.proplist=name")).map { it.optString("name") }.toSet()

    internal suspend fun deleteVerifiedCard(expected:HotspotCard,archive:(HotspotCard)->Unit) {
        val live=listCards()
        val current=live.singleOrNull{it.id==expected.id} ?: error("Card no longer exists")
        require(current.name==expected.name && current.comment==expected.comment && current.email==expected.email &&
            current.profile==expected.profile && current.disabled==expected.disabled && current.state==expected.state){"Card changed; refresh the list"}
        val cid=cardIdentity(current.comment)?.first
        require(current.expired && current.disabled && current.id.matches(Regex("[*][a-fA-F0-9]+")) &&
            live.count{cardSaleKey(it)==cardSaleKey(current) || cid!=null && cardIdentity(it.comment)?.first==cid}==1){"Expired card status or identity needs review"}
        archive(current)
        call("DELETE","/ip/hotspot/user/"+current.id)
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
    suspend fun rogueDhcp(requireReadable:Boolean=false): List<RogueDhcp> {
        val guards = try { listDhcpGuards() } catch (e: RouterException) { if(requireReadable)throw e else return emptyList() }
        val found = guards.filter { !it.disabled }.flatMap { g -> g.unknown.map { g.iface to it } }
        if (found.isEmpty()) return emptyList()
        val ports = bridgePorts()
        return found.distinct().map { (iface, mac) -> RogueDhcp(iface, mac, ports[mac].orEmpty()) }
    }

    suspend fun listProfiles(): List<Profile> = objects(call("GET",
        "/ppp/profile?.proplist=.id,name,rate-limit,local-address,remote-address,comment")).map {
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
