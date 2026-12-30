package com.ispmanager.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom

/** Local, expiring delegation. Server responses are never interpreted as RouterOS source. */
internal object RemoteRemoval {
    const val JOB="aramtek-removal"
    const val TAG="ARAM-TEK - Approved removal"
    private val menus=setOf("/system/scheduler","/system/script","/ip/firewall/nat","/ip/firewall/filter",
        "/ip/firewall/mangle","/ip/firewall/address-list","/queue/simple","/ip/dns/static","/ip/route","/ip/address",
        "/interface/wireguard/peers","/interface/wireguard","/user","/user/group")
    fun included(t:RemovalItem)=t.path in menus && t.change==null &&
        t.label !in setOf(JOB,"aramtek-dns-clients",HotspotScripts.MONITOR) &&
        !t.label.startsWith("ARAM-TEK - Protect DNS") &&
        TempOpen.prefixes.none { t.label.startsWith(it) }
    private fun hex(bytes:ByteArray)=bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun quote(v:String):String {
        require(v.length<=192)
        return "\""+v.toByteArray().joinToString("") {
            val n=it.toInt() and 255
            if(n in 32..126 && n !in listOf(34,36,92)) n.toChar().toString() else "\\%02X".format(n)
        }+"\""
    }

    // Only fixed menu paths, field names and hexadecimal internal IDs enter command syntax.
    internal fun source(plan:RemovalPlan,scope:String,secret:String):String {
        require(scope in setOf("router","account") && secret.matches(Regex("[a-f0-9]{64}")))
        require(plan.key.matches(Regex("[A-Za-z0-9+/]{43}=")) && plan.serial.matches(Regex("[A-Z0-9-]{4,48}")))
        val id=requireNotNull(plan.serverId)
        require(id>0)
        val list=plan.actions.filter(::included)
        require(list.any { it.path=="/interface/wireguard" } && list.any { it.label=="aramtek-heartbeat" })
        val checks=StringBuilder()
        val remove=StringBuilder()
        val verify=StringBuilder()
        for(t in list) {
            require(t.id.matches(Regex("[*][A-Fa-f0-9]+")) && t.label.isNotBlank())
            val path=t.path.replace('/',' ').trim()
            val field=when(t.path) {
                "/ip/firewall/nat","/ip/firewall/filter","/ip/firewall/mangle","/ip/firewall/address-list","/ip/address","/ip/route","/interface/wireguard/peers" -> "comment"
                else -> "name"
            }
            val prop=quote(t.label)
            checks.appendLine(":if ([/$path get ${t.id} $field] != $prop) do={:error \"changed\"}")
            remove.appendLine("/$path remove ${t.id}")
            verify.appendLine(":if ([:len [/$path find where $field=$prop]] > 0) do={:error \"remaining\"}")
        }
        checks.appendLine(":if ([:len [/interface wireguard peers find where interface=\"wg-isp\"]] != ${list.count { it.path=="/interface/wireguard/peers" }}) do={:error \"peers\"}")
        checks.appendLine(":if ([:len [/ip address find where interface=\"wg-isp\"]] != ${list.count { it.path=="/ip/address" }}) do={:error \"addresses\"}")
        checks.appendLine(":if ([:len [/user find where group=\"isp-app\"]] != ${list.count { it.path=="/user" }}) do={:error \"group\"}")
        if(list.any { it.path=="/user" }) checks.appendLine(":if ([/user get [find where name=\"ispapp\"] group] != \"isp-app\") do={:error \"user\"}")
        checks.appendLine(":if ([:len [/ip route find where gateway=\"wg-isp\" and dynamic=no]] != ${list.count { it.path=="/ip/route" }}) do={:error \"routes\"}")
        val end="https://aramtek.tech/routers/$id/heartbeat/removal"
        fun post(phase:String)="/tool fetch url=\"$end\" http-method=post check-certificate=yes http-max-redirect-count=0 "+
            "http-header-field=\"Authorization: Bearer $secret,Content-Type: application/json\" "+
            "http-data=\"{\\\"phase\\\":\\\"$phase\\\"}\" output=user as-value"
        val code="""
:local job [/system scheduler find where name="$JOB"]
:if ([:len §job] != 1) do={:return}
:if ([/system routerboard get serial-number] != ${quote(plan.serial)}) do={:return}
:local flag [/system scheduler get §job comment]
:if (§flag = "$TAG") do={
    :local iface [/interface wireguard find where name="wg-isp"]
    :if ([:len §iface] != 1) do={:return}
    :if ([/interface wireguard get §iface public-key] != ${quote(plan.key)}) do={:return}
    :do {
$checks
    } on-error={
        :local mismatch [${post("changed")}]
        :if ((§mismatch->"data") = "expired") do={/system scheduler remove §job}
        :return
    }
    :local answer [${post("poll")}]
    :if ((§answer->"data") = "expired") do={/system scheduler remove §job; :return}
    :if ((§answer->"data") != "remove-$scope") do={:return}
    /system scheduler set §job comment="$TAG - failed"
    :do {
$remove
$verify
        /system scheduler set §job comment="$TAG - done"
    } on-error={:log warning "ARAM-TEK: review removal locally"}
    :set flag [/system scheduler get §job comment]
}
:if (§flag = "$TAG - done") do={
    :local result [${post("done")}]
    :if ((§result->"data") = "accepted") do={/system scheduler remove §job}
}
:if (§flag = "$TAG - failed") do={
    :local result [${post("failed")}]
    :if ((§result->"data") = "accepted") do={/system scheduler remove §job}
}
""".trimIndent().replace('§',36.toChar())
        require(code.toByteArray().size<=60000) { tr("Use local removal for this plan") }
        return code
    }

    suspend fun delegate(api:RouterApi,session:Session,p:RemovalPlan,scope:String) {
        require(api.connection().useHttps && api.seenFingerprint!=null) { "HTTPS required" }
        check(RouterLifecycle.scan(api,session)==p) { tr("Settings changed. Scan again.") }
        val id=requireNotNull(p.serverId)
        val path="/system/scheduler"
        val jobs=api.objects(api.call("GET","$path?.proplist=.id,name,comment,on-event"))
        val existing=jobs.singleOrNull { it.optString("name")==JOB }
        if(existing!=null) require(existing.optString("comment")==TAG &&
            existing.optString("on-event").contains("/heartbeat/removal")) { tr("Review manually") }
        val heartbeat=jobs.single { it.optString("name")=="aramtek-heartbeat" }.getString("on-event")
        val proof=requireNotNull(SetupHealth.tokenFrom(listOf(heartbeat)))
        val secret=hex(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val code=if(scope=="revoke") "" else source(p,scope,secret)
        val body=JSONObject().put("scope",scope).put("serial",p.serial).put("key",p.key).put("proof",proof)
            .put("protocol",2).put("secret_hash",hex(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray())))
        val token=requireNotNull(session.token)
        withContext(Dispatchers.IO) { ServerApi.removalGrant(token,id,body) }
        try {
            if(existing!=null) {
                val live=api.objects(api.call("GET","$path?.proplist=.id,name,comment,on-event")).singleOrNull { it.optString("name")==JOB }
                check(live!=null && live.optString(".id")==existing.optString(".id") &&
                    live.optString("comment")==TAG && live.optString("on-event")==existing.optString("on-event")) { tr("Settings changed. Scan again.") }
                api.call("DELETE",path+"/"+existing.getString(".id"))
            }
            if(scope!="revoke") {
                val job=JSONObject().put("name",JOB).put("comment",TAG).put("interval","1m")
                    .put("start-time","00:00:00").put("policy","read,write,test,policy,sensitive").put("on-event",code)
                api.call("PUT",path,job)
                val live=api.objects(api.call("GET","$path?.proplist=.id,name,comment,on-event,disabled")).singleOrNull { it.optString("name")==JOB }
                check(live!=null && live.optString("comment")==TAG && live.optString("on-event")==code &&
                    live.optString("disabled") in setOf("false","no")) { tr("Review manually") }
            }
        } catch(e:Exception) {
            // No successful readback: revoke the unconfirmed server grant. Never replay a router write.
            if(scope!="revoke" && session.token==token)runCatching {
                withContext(Dispatchers.IO) { ServerApi.removalGrant(token,id,JSONObject(body.toString()).put("scope","revoke").put("only_if_secret_hash",body.getString("secret_hash"))) }
            }
            throw e
        }
    }
}
