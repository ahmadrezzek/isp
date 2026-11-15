package com.ispmanager.app.data

import kotlinx.coroutines.Dispatchers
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

class RouterException(message: String) : Exception(message)

/**
 * Router certificates are usually self-signed. We accept the certificate the
 * first time (trust on first use), remember its SHA-256 fingerprint, and reject
 * the connection later if the certificate changes.
 */
class PinningTrustManager(private val pinned: String?) : X509TrustManager {
    @Volatile
    var seen: String? = null

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val fp = fingerprint(chain[0])
        seen = fp
        if (pinned != null && !pinned.equals(fp, ignoreCase = true)) {
            throw CertificateException(
                "The router certificate changed. Test the connection again in the Router tab to trust the new one."
            )
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    companion object {
        fun fingerprint(cert: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                .joinToString(":") { "%02X".format(it) }
    }
}

/** Thin wrapper over the RouterOS v7 REST API (/rest). */
class RouterApi(private val conn: RouterConn) {
    private val trust = PinningTrustManager(conn.certFingerprint)
    private val base = "${if (conn.useHttps) "https" else "http"}://${conn.host}:${conn.port}/rest"

    val seenFingerprint: String? get() = trust.seen

    private val client: OkHttpClient = OkHttpClient.Builder().apply {
        connectTimeout(8, TimeUnit.SECONDS)
        readTimeout(20, TimeUnit.SECONDS)
        writeTimeout(20, TimeUnit.SECONDS)
        if (conn.useHttps) {
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf<TrustManager>(trust), null)
            sslSocketFactory(ctx.socketFactory, trust)
            hostnameVerifier { _, _ -> true }
        }
    }.build()

    private val json = "application/json".toMediaType()

    private suspend fun call(method: String, path: String, body: JSONObject? = null): String =
        withContext(Dispatchers.IO) {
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
                    if (!response.isSuccessful) throw RouterException(errorText(response.code, text))
                    text
                }
            } catch (e: RouterException) {
                throw e
            } catch (e: IOException) {
                throw RouterException("Cannot reach the router: ${e.message ?: e.javaClass.simpleName}")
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
            401 -> "Wrong username or password (401)."
            403 -> "This user has no permission for that action (403)."
            else -> if (detail.isNotBlank()) "Router error $code: $detail" else "Router error $code."
        }
    }

    private fun objects(text: String): List<JSONObject> {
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

    suspend fun listActive(): List<JSONObject> = objects(call("GET", "/ppp/active"))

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
            if (id.isNotBlank()) call("DELETE", "/ppp/active/$id")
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

    // ---- PPP profiles ------------------------------------------------------

    suspend fun listProfiles(): List<Profile> = objects(call("GET", "/ppp/profile")).map {
        Profile(
            id = it.optString(".id"),
            name = it.optString("name"),
            rateLimit = it.optString("rate-limit"),
            localAddress = it.optString("local-address"),
            remoteAddress = it.optString("remote-address")
        )
    }

    private fun profileBody(p: Profile): JSONObject {
        val b = JSONObject().put("name", p.name).put("rate-limit", p.rateLimit)
        if (p.localAddress.isNotBlank()) b.put("local-address", p.localAddress)
        if (p.remoteAddress.isNotBlank()) b.put("remote-address", p.remoteAddress)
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
}
