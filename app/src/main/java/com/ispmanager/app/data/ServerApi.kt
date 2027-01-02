package com.ispmanager.app.data

import com.ispmanager.app.BuildConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** code 0 means the server could not be reached (no network). */
class ServerException(message: String, val code: Int = 0, val retrySeconds:Int = 0) : Exception(message)

/** Calls to the ARAM-TEK licensing server. Blocking: run on Dispatchers.IO. */
object ServerApi {
    @Volatile private var phoneKey:String?=null
    fun identify(context:android.content.Context) {
        phoneKey=runCatching {
            val value=android.provider.Settings.Secure.getString(context.contentResolver,android.provider.Settings.Secure.ANDROID_ID)
            if(value.isNullOrBlank() || value.all { it=='0' } || value=="9774d56d682e549c") null
            else "at1_"+java.security.MessageDigest.getInstance("SHA-256")
                .digest(("aram-tek/login/v1/"+value).toByteArray(Charsets.UTF_8))
                .take(24).joinToString("") { "%02x".format(java.util.Locale.ROOT,it) }
        }.getOrNull()
    }
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private fun call(method: String, path: String, body: JSONObject? = null, token: String? = null): JSONObject {
        val req = Request.Builder().url(BuildConfig.SERVER_URL + path)
        if(token!=null)phoneKey?.let { req.header("X-Aram-Phone",it) }
        if (token != null) req.header("Authorization", "Bearer $token")
        if (method == "GET") req.get()
        else req.method(method, (body ?: JSONObject()).toString().toRequestBody(jsonType))
        val res = try {
            http.newCall(req.build()).execute()
        } catch (e: IOException) {
            throw ServerException("could not reach the server")
        }
        val text = try {
            res.use { it.body?.string().orEmpty() }
        } catch (e: IOException) {
            throw ServerException("could not reach the server")
        }
        val data = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
        if (!res.isSuccessful) throw ServerException(data.optString("error", "HTTP ${res.code}"), res.code, res.header("Retry-After")?.toIntOrNull()?.coerceIn(0,1800) ?: 0)
        return data
    }

    internal fun payments(token:String,router:Int,body:JSONObject):JSONObject =
        call("POST","/routers/$router/payments",body,token)

    internal fun billingArchive(token:String,router:Int,body:JSONObject):JSONObject =
        call("POST","/routers/$router/billing-archive",body,token)

    internal fun cloud(token:String,key:String,value:Any?=null,revision:Long?=null):JSONObject =
        if(value==null)call("GET","/account-cloud/$key",token=token)
        else call("POST","/account-cloud/$key",JSONObject().put("value",value)
            .put("base_revision",requireNotNull(revision)),token)

    fun latestRelease()=call("GET","/download/latest.json")
    fun syncRows(token:String):List<JSONObject>{
        val rows=call("GET","/connection-sync",token=token).getJSONArray("routers")
        return (0 until rows.length()).map { rows.getJSONObject(it) }
    }
    fun syncSave(token:String,body:JSONObject){
        check(call("POST","/connection-sync",body,token).getBoolean("saved"))
    }

    fun checkCertificate(token:String,id:Int,key:String,pin:String,checkOnly:Boolean) {
        try {
            val result=call("POST","/routers/$id/tls-binding",JSONObject()
                .put("fingerprint",pin.replace(":","").lowercase(java.util.Locale.ROOT))
                .put("key",key).put("checkOnly",checkOnly),token)
            if(!result.optBoolean("verified")) throw ServerException(tr("TLS-ID conflict. Check the router key and certificate."))
        } catch(e:ServerException) {
            if(e.code==409) throw ServerException(tr("TLS-ID conflict. Check the router key and certificate."))
            throw e
        }
    }

    fun requireSignedEnrollment(token:String,pem:String?) {
        val capabilities=call("GET","/setup/policy",token=token)
        if(pem.isNullOrBlank() || capabilities.optInt("signed_enrollment")!=1 || capabilities.optInt("tls_binding")!=1)
            throw ServerException(tr("Could not verify the enrollment script. Check the server version."))
    }
    fun setupPolicy(token:String):SetupPolicy {
        val p=call("GET","/setup/policy",token=token)
        return SetupPolicy(p.getInt("revision"),p.getInt("timeout"),p.getInt("retries"))
    }

    fun setupEvent(token:String, run:String, seq:Int, revision:Int, mode:Int, step:SetupStep, state:StepState, reason:String) {
        call("POST","/setup/events",JSONObject().put("run",run).put("seq",seq)
            .put("revision",revision).put("mode",mode).put("stage",step.name)
            .put("state",state.name).put("reason",reason),token)
    }

    fun health():String {
        val data=call("GET","/health")
        return if(data.optString("status")=="ok" && data.optString("database")=="ok") "Healthy" else "Unknown"
    }
    fun traffic(token:String,id:Int,user:String)=call("GET","/routers/$id/traffic?user="+java.net.URLEncoder.encode(user,"UTF-8"),token=token)

    fun publicKey(): String = call("GET", "/licence/public-key").getString("public_key")

    fun login(email:String,password:String,clientId:String,deviceName:String):JSONObject =
        call("POST","/auth/login",JSONObject().put("email",email).put("password",password)
            .put("client_id",phoneKey ?: clientId).put("legacy_id",clientId)
            .put("device_name",deviceName).put("wait_for_activation",true))

    fun signup(email:String,phone:String,fullName:String,networkName:String,password:String,clientId:String):JSONObject =
        call("POST","/auth/signup",JSONObject().put("email",email).put("phone",phone)
            .put("full_name",fullName).put("network_name",networkName).put("password",password)
            .put("client_id",phoneKey ?: clientId).put("wait_for_activation",true))

    fun activation(ticket:String,clientId:String,statusOnly:Boolean=false,cancel:Boolean=false,retryId:String?=null):JSONObject =
        call("POST","/auth/activation",JSONObject().put("activation_ticket",ticket)
            .put("client_id",phoneKey ?: clientId).put("device_name",android.os.Build.MODEL ?: "phone")
            .put("retry_id",retryId).put("status_only",statusOnly).put("cancel",cancel))

    /** One signed licence token per active licence of the account. */
    fun licenceResponse(token:String):JSONObject = call("GET","/licence/tokens",token=token)
    fun licenceTokens(token: String): JSONArray = licenceResponse(token).getJSONArray("licences")

    internal fun removalGrant(token:String,id:Int,body:JSONObject) {
        call("POST","/routers/$id/removal-grant",body,token=token)
    }

    internal fun unlinkExact(token:String,id:Int,revision:String) {
        require(revision.matches(Regex("[a-f0-9]{64}")))
        call("DELETE","/routers/$id",JSONObject().put("expected_revision",revision),token=token)
    }

    fun support(token:String,chat:Boolean,body:String?=null)=call(if(body==null)"GET" else "POST","/support?chat="+(if(chat)"1" else "0"),body?.let{JSONObject().put("body",it)},token)
    fun prepareRestore(token:String,id:Int,copy:Long,version:String)=call("POST","/routers/$id/backups/$copy/prepare",JSONObject().put("version",version),token)
    internal fun validateRestore(token:String,plan:RestorePlan)=call("POST","/routers/${plan.router}/backups/${plan.copy}/validate",
        JSONObject().put("version",plan.version).put("size",plan.size).put("sha256",plan.digest),token)
    fun pushDevice(session:String,registration:String?,binding:String,revision:Long) {
        call("POST","/push-device",JSONObject().put("token",registration?:JSONObject.NULL)
            .put("binding",binding).put("build",BuildConfig.VERSION_CODE).put("revision",revision),session)
    }

    fun logout(token: String) {
        call("DELETE", "/auth/device", token = token)
    }

    /** Routers of this account: id, name, serial, tunnel_ip, last_seen (ISO time or null), latency_ms. */
    fun routers(token: String): JSONArray {
        val req = Request.Builder().url(BuildConfig.SERVER_URL + "/routers")
            .header("Authorization", "Bearer $token").get().build()
        val res = try { http.newCall(req).execute() } catch (e: IOException) {
            throw ServerException("could not reach the server")
        }
        val text = try { res.use { it.body?.string().orEmpty() } } catch (e: IOException) {
            throw ServerException("could not reach the server")
        }
        if (!res.isSuccessful) throw ServerException("HTTP ${res.code}", res.code)
        return JSONArray(text)
    }

    /** Adds a router by serial. The serial must have a licence of this account. Returns the router id. */
    fun addRouter(token: String, serial: String, name: String): Int =
        call("POST", "/routers", JSONObject().put("serial", serial).put("name", name), token = token).getInt("id")

    /**
     * The code of the router's three ARAM-TEK schedulers (heartbeat and two backups) as the server wants them,
     * with [SetupHealth.PLACEHOLDER] where the router's token goes. The app checks the router against it.
     */
    fun schedulerSpecs(token: String, routerId: Int): List<SchedulerSpec> {
        val arr = call("GET", "/routers/$routerId/schedulers", token = token).getJSONArray("schedulers")
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            SchedulerSpec(o.getString("name"), o.getString("interval"), o.getString("policy"), o.getString("on_event"))
        }
    }

    /** Enrollment script for one router. Paste it into the router's terminal. Valid for a limited time. */
    fun routerScript(token: String, routerId: Int, pem:String?): String {
        if(pem.isNullOrBlank()) throw ServerException(tr("Sign in again"))
        val challenge=java.util.UUID.randomUUID().toString().replace("-","")
        val req = Request.Builder().url(BuildConfig.SERVER_URL + "/routers/$routerId/script").header("X-Aram-Challenge",challenge)
            .header("Authorization", "Bearer $token").get().build()
        val res = try { http.newCall(req).execute() } catch (e: IOException) {
            throw ServerException("could not reach the server")
        }
        val text = try { res.use { it.body?.string().orEmpty() } } catch (e: IOException) {
            throw ServerException("could not reach the server")
        }
        if (!res.isSuccessful) {
            val msg = try { JSONObject(text).optString("error", "HTTP ${res.code}") } catch (_: Exception) { "HTTP ${res.code}" }
            throw ServerException(msg, res.code)
        }
        if(!LicenceCheck.verifyEnrollment(text,routerId,challenge,res.header("X-Aram-Signature").orEmpty(),pem))
            throw ServerException(tr("Could not verify the enrollment script. Check the server version."))
        return text
    }

    /** Registers this phone's public key. The server returns the tunnel address and hub settings. */
    fun registerVpn(token: String, publicKey: String): JSONObject =
        call("POST", "/account/vpn", JSONObject().put("public_key", publicKey), token = token)

    /** The copies of the router's settings that the server holds (list with source and note, no file contents). */
    fun routerBackups(token: String, routerId: Int): JSONObject =
        call("GET", "/routers/$routerId/backups", token = token)

    /** Reports what the client did in the app. Events: id, at (ISO time), action (code), label, router. Idempotent by id. */
    fun postActions(token: String, events: JSONArray): JSONObject =
        call("POST", "/account/actions", JSONObject().put("events", events).put("protocol",2), token = token)

    /** The reported actions of this account, newest first. [before] is the `next_before` of the previous page. */
    fun getActions(token: String, limit: Int, before: Long?): JSONObject =
        call("GET", "/account/actions?limit=$limit" + (if (before != null) "&before=$before" else ""), token = token)
}
