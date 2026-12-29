package com.ispmanager.app.data

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.util.io.pem.PemReader
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader
import java.time.Instant
import java.util.Base64

/**
 * Verifies licence tokens from the server with its Ed25519 public key.
 * Token format: base64url(JSON payload) "." base64url(signature). The signature covers the base64url text.
 * A licence counts only while now is before both its expiry and its offline_until (the grace limit).
 */
object LicenceCheck {
    /** The last 32 bytes of an SPKI-encoded Ed25519 key are the raw public key. */
    private fun rawKey(pem: String): ByteArray {
        val der = PemReader(StringReader(pem)).use { it.readPemObject().content }
        return der.copyOfRange(der.size - 32, der.size)
    }

    fun verifyEnrollment(script:String,routerId:Int,challenge:String,signature:String,pem:String):Boolean =
        runCatching {
            val hash=java.security.MessageDigest.getInstance("SHA-256")
                .digest(script.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(java.util.Locale.ROOT,it) }
            val bytes="ARAM-TEK/enroll/v1\n$routerId\n$challenge\n$hash".toByteArray(Charsets.UTF_8)
            val verifier=Ed25519Signer()
            verifier.init(false, Ed25519PublicKeyParameters(rawKey(pem),0))
            verifier.update(bytes,0,bytes.size)
            verifier.verifySignature(Base64.getUrlDecoder().decode(signature))
        }.getOrDefault(false)

    /** Returns the payload if the signature is valid, otherwise null. */
    fun verify(token: String, pem: String): JSONObject? {
        val dot = token.indexOf('.')
        if (dot <= 0) return null
        return try {
            val body = token.substring(0, dot)
            val sig = Base64.getUrlDecoder().decode(token.substring(dot + 1))
            val signer = Ed25519Signer()
            signer.init(false, Ed25519PublicKeyParameters(rawKey(pem), 0))
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            signer.update(bodyBytes, 0, bodyBytes.size)
            if (!signer.verifySignature(sig)) null
            else JSONObject(String(Base64.getUrlDecoder().decode(body), Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    data class Window(val serial:String,val paid:Long,val end:Long,val offline:Long,val ip:String)
    fun windows(list:JSONArray,pem:String,accountId:Long?=null):List<Window> = (0 until list.length()).mapNotNull { i ->
        val payload=verify(list.optJSONObject(i)?.optString("token").orEmpty(),pem) ?: return@mapNotNull null
        if(accountId!=null && (accountId<=0 || payload.optLong("account_id",-1)!=accountId))return@mapNotNull null
        runCatching {
            val paid=Instant.parse(payload.getString("licence_expires_at")).toEpochMilli()
            val end=if(payload.has("access_until")) Instant.parse(payload.getString("access_until")).toEpochMilli() else paid
            Window(payload.optString("serial").takeUnless{it=="null"}.orEmpty(),paid,minOf(paid+259200000L,end),
                Instant.parse(payload.getString("offline_until")).toEpochMilli(),payload.optString("tunnel_ip"))
        }.getOrNull()
    }

    /** Number of licences in [list] (items with a "token" field) that are valid right now. */
    fun validCount(list: JSONArray, pem: String, now: Long = System.currentTimeMillis()): Int {
        return windows(list,pem).count{now<it.end && now<it.offline}
    }

    /** The latest expiry (epoch ms) among the correctly signed licences in [list], or null when there is none. */
    fun latestExpiry(list: JSONArray, pem: String): Long? {
        var best: Long? = null
        for (i in 0 until list.length()) {
            val token = list.optJSONObject(i)?.optString("token").orEmpty()
            val payload = verify(token, pem) ?: continue
            val expires = runCatching { Instant.parse(payload.getString("licence_expires_at")).toEpochMilli() }.getOrNull() ?: continue
            if (best == null || expires > best) best = expires
        }
        return best
    }
}
