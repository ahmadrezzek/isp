package com.ispmanager.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** The signed-in account on this phone. Encrypted at rest. The subscriber data never lives here. */
internal fun Context.accountFile(base:String)=base+getSharedPreferences("aram-scope",0).getString("suffix","").orEmpty()
class Session(private val context: Context) {
    /** Account identity belongs to this authenticated session, never to the previously used scope. */
    internal val accountId:Long get()=prefs.getLong("verified-account",0)
    private fun accountKey(base:String):String?=accountId.takeIf{it>0L && token!=null}?.let{"account:$it:$base"}
    internal fun cacheLicences(raw:String,response:JSONObject):Boolean=synchronized(Session::class.java){
        val id=response.optLong("account_id",0)
        if(token!=raw||id<=0||(accountId>0&&accountId!=id))return@synchronized false
        val list=response.optJSONArray("licences")?:return@synchronized false
        val scope=context.getSharedPreferences("aram-scope",0)
        val first=scope.getLong("first",id)
        if(!scope.edit().putLong("first",first).putString("suffix",if(first==id) "" else "_account_$id").commit())return@synchronized false
        prefs.edit().putLong("verified-account",id).putString("licences",list.toString()).commit()
    }
    internal fun invalidateLicences(raw:String)=synchronized(Session::class.java){
        if(token==raw)prefs.edit().remove("licences").apply()
    }
    fun windows():List<LicenceCheck.Window> = synchronized(Session::class.java){
        if(token==null||accountId<=0)return@synchronized emptyList()
        runCatching {
            LicenceCheck.windows(JSONArray(licenceTokens ?: "[]"),publicKeyPem.orEmpty(),accountId)
        }.getOrDefault(emptyList())
    }
    fun hasActiveLicence():Boolean {
        if(token==null)return false
        val now=System.currentTimeMillis()
        return windows().any { now<it.end && now<it.offline }
    }
    internal fun permitsRouter(router:RouterConn,actual:String?=null):Boolean {
        if(token==null)return false
        val known=router.certFingerprint?.takeIf{it.isNotBlank()}?.let{knownBoard(it)}
        if(known!=null && actual!=null && !known.equals(actual,true))return false
        return windows().routerGrants(router.tunnelHost,known ?: actual,System.currentTimeMillis()).isNotEmpty()
    }

    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "account_prefs",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    internal fun rememberBoard(pin:String,serial:String) {
        accountKey("board:$pin")?.let{prefs.edit().putString(it,serial).apply()}
    }
    internal fun knownBoard(pin:String)=accountKey("board:$pin")?.let{prefs.getString(it,null)}

    internal fun baseline(serial:String)=accountKey("router-original-$serial")?.let{prefs.getString(it,null)}
    internal fun saveBaseline(serial:String,value:String) {
        check(prefs.edit().putString(requireNotNull(accountKey("router-original-$serial")),value).commit())
    }

    private fun pendingKey(c:RouterConn)=context.accountFile("sync-pending-"+c.id)
    internal fun pendingSync(c:RouterConn)=prefs.getBoolean(pendingKey(c),false)
    internal fun markSync(c:RouterConn,pending:Boolean){
        val edit=prefs.edit()
        if(pending)edit.putBoolean(pendingKey(c),true) else edit.remove(pendingKey(c))
        edit.apply()
    }

    internal var vaultKey:String?
        get()=prefs.getString("sync-v1",null)
        set(value){prefs.edit().putString("sync-v1",value).apply()}

    val token: String?
        get() = prefs.getString("token", null)

    /** Last licence list received from the server, used while offline within the grace period. */
    val licenceTokens: String?
        get() = prefs.getString("licences", null)

    /** The licence server's public key (PEM). Public, so it is cached for offline checks. */
    var publicKeyPem: String?
        get() = prefs.getString("pubkey", null)
        set(v) { prefs.edit().putString("pubkey", v).apply() }

    /** Stable id for this phone, sent at login so the server can count devices. */
    val clientId: String
        get() = prefs.getString("client_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("client_id", it).apply()
        }

    val waitingTicket get() = prefs.getString("wait-ticket",null)
    val waitingMessage get() = prefs.getString("wait-message",null)

    fun waitForApproval(ticket:String,message:String,key:String?) = synchronized(Session::class.java) {
        prefs.edit().remove("wait-retry").putString("wait-ticket",ticket).putString("wait-message",message)
            .putString("wait-key",key).remove("token").remove("licences").remove("verified-account").remove("sync-v1").apply()
        com.ispmanager.app.service.PushReceiver.reset(context)
    }

    // Called under approvalExchange. Persist before sending the first exchange attempt.
    fun activationRetryId():String = prefs.getString("wait-retry",null)
        ?: UUID.randomUUID().toString().replace("-","").also {
            check(prefs.edit().putString("wait-retry",it).commit())
        }

    fun forgetWait() {
        prefs.edit().remove("wait-retry").remove("wait-ticket").remove("wait-message").remove("wait-key").apply()
    }

    fun completeLogin(raw:String,key:String? = prefs.getString("wait-key",null)) = synchronized(Session::class.java) {
        require(raw.isNotBlank())
        check(prefs.edit().putString("token",raw).putString("sync-v1",key).remove("licences").remove("verified-account")
            .remove("wait-retry").remove("wait-ticket").remove("wait-message").remove("wait-key").commit())
        com.ispmanager.app.service.PushReceiver.reset(context)
    }

    fun clearSession() = synchronized(Session::class.java) {
        forgetWait()
        prefs.edit().remove("sync-v1").remove("token").remove("licences").remove("verified-account").apply()
        com.ispmanager.app.service.PushReceiver.reset(context)
    }

    /** The phone's WireGuard private key. Generated on this phone and never sent anywhere. */
    var vpnPrivateKey: String?
        get() = prefs.getString(context.accountFile("vpn_private"), null)
        set(v) { check(prefs.edit().putString(context.accountFile("vpn_private"), v).commit()) }

    /** Hub settings and tunnel address returned by the server, as JSON. */
    var vpnInfo: String?
        get() = prefs.getString(context.accountFile("vpn_info"), null)
        set(v) { prefs.edit().putString(context.accountFile("vpn_info"), v).apply() }
}
