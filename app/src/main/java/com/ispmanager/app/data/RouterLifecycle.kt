package com.ispmanager.app.data

import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class RemovalPlan(
    val serial:String, val model:String, val host:String, val key:String,
    val actions:List<RemovalItem>, val review:List<String>, val serverId:Int?, val serverRevision:String?=null
)
internal data class RemovalItem(val path:String,val id:String,val label:String,val change:String?=null, val fields:List<String> = emptyList(), val before:String = "")

internal object RouterLifecycle {
    const val wg="wg-isp"
    const val tag="ARAM-TEK - Management Tunnel"
    private val jobs=mapOf("aramtek-heartbeat" to "/heartbeat","aramtek-backup" to "/backups/part",
        "aramtek-backup-bin" to "/backups/part","aramtek-traffic" to "/traffic")
    private fun JSONObject.v(k:String)=if(isNull(k)) "" else optString(k)
    private fun JSONObject.hasFields(vararg fields:Pair<String,String>)=fields.all { v(it.first)==it.second }
    private suspend fun RouterApi.rows(path:String,props:String="") =
        objects(call("GET",path+if(props.isEmpty()) "" else "?.proplist=.id,$props"))

    // Stable configuration only: never include running counters, last-seen times or credentials
    // in the removal plan. Script text is hashed in memory, not returned to the UI or server.
    private val stableFields=setOf(".id","name","comment","disabled","dynamic","on-event","source","interval",
        "policy","start-time","interface","public-key","allowed-address","endpoint-address","endpoint-port",
        "persistent-keepalive","listen-port","address","network","chain","action","protocol","src-address",
        "dst-address","src-address-list","dst-address-list","src-port","dst-port","to-addresses","to-ports",
        "in-interface","out-interface","in-interface-list","out-interface-list","connection-state",
        "connection-mark","packet-mark","new-packet-mark","passthrough","new-ttl","routing-table","gateway",
        "distance","type","list","address-list","forward-to","packet-marks","target","max-limit","limit-at","queue",
        "parent","group","common-name","certificate","port","insert-queue-before","install-hotspot-queue","on-login")
    internal fun fingerprint(row:JSONObject,fields:List<String>):String {
        val values=org.json.JSONArray()
        for(field in fields) values.put(org.json.JSONArray().put(field).put(if(row.has(field))row.v(field) else JSONObject.NULL))
        return java.security.MessageDigest.getInstance("SHA-256").digest(values.toString().toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun planned(path:String,row:JSONObject,label:String,change:String?=null):RemovalItem {
        val changed=change?.let { JSONObject(it).keys().asSequence().toSet() }.orEmpty()
        val fields=row.keys().asSequence().filter{it in stableFields || it in changed}.sorted().toList()
        return RemovalItem(path,row.v(".id"),label,change,fields,fingerprint(row,fields))
    }
    internal fun owned(path:String,o:JSONObject):Boolean {
        if(o.optBoolean("dynamic")) return false
        val n=o.v("name")
        val c=o.v("comment")
        val a=o.v("action")
        val e=o.v("on-event")
        val proto=o.v("protocol")
        val temporary=TempOpen.prefixes.any { c.startsWith(it) } && c.contains(" until=") && proto=="tcp" && o.v("src-address").startsWith("10.99.200.")
        return when(path) {
            "/system/scheduler" -> when(n) {
                RemoteRemoval.JOB -> c==RemoteRemoval.TAG && e.contains("/heartbeat/removal")
                in jobs -> (c.isBlank() || c==RouterTags.scheduler(n)) && e.contains("/routers/") && e.contains(jobs.getValue(n))
                TempOpen.SWEEP, HotspotScripts.MONITOR -> e==n && (c.isBlank() || c==RouterTags.scheduler(n))
                "aramtek-dns-clients" -> c=="ARAM-TEK - DNS Subscribers" && e.contains("ARAMTEK-DNS-CLIENTS")
                else -> false
            }
            "/system/script" -> (n==TempOpen.SWEEP && o.v("source").contains("aramtek-temp:") ||
                n==HotspotScripts.MONITOR && o.v("source").trim()==HotspotScripts.MONITOR_SOURCE.trim()) &&
                (c.isBlank() || c==RouterTags.scheduler(n))
            "/ip/firewall/nat" -> temporary && ((a=="dst-nat" && o.v("in-interface")==wg) || a=="masquerade") ||
                proto in setOf("tcp","udp") && c=="ARAM-TEK - Force DNS "+proto.uppercase() &&
                o.hasFields("chain" to "dstnat","action" to "redirect","dst-port" to "53","to-ports" to "53","src-address-list" to "ARAMTEK-DNS-CLIENTS")
            "/ip/firewall/filter" -> RouterTags.known(o)!=null ||
                temporary && o.hasFields("chain" to "forward","in-interface" to wg,"action" to "accept") ||
                c in setOf("aramtek-rest","ARAM-TEK - Management REST") && proto=="tcp" &&
                o.hasFields("chain" to "input","in-interface" to wg,"action" to "accept","src-address" to RouterSetup.TUNNEL_NET) ||
                proto in setOf("udp","tcp") && c=="ARAM-TEK - Protect DNS "+proto.uppercase() &&
                o.hasFields("chain" to "input","action" to "drop","dst-port" to "53","src-address-list" to "!ARAMTEK-DNS-CLIENTS")
            "/ip/firewall/mangle" -> RouterTags.known(o)!=null ||
                c in setOf(Addons.TTL_COMMENT,"BLOCK: Hotspot sharing (TTL)") &&
                o.hasFields("chain" to "postrouting","action" to "change-ttl","new-ttl" to "set:1")
            "/ip/firewall/address-list" -> Addons.specs.values.mapNotNull { it.addresses }.any {
                it.list==o.v("list") && o.v("address") in it.entries && c in it.comments }
            "/ip/dns/static" -> o.v("type")=="FWD" && Addons.specs.values.flatMap { listOfNotNull(it.dns,it.retiredDns) }.any {
                it.list==o.v("address-list") && n in it.domains && c==RouterTags.dns(it.list) }
            "/queue/simple" -> Addons.specs.values.mapNotNull { it.queue }.any {
                it.name==n && it.mark==o.v("packet-marks") && c in setOf(RouterTags.queue(n),"FREE: $n") } ||
                (n=="free-all" || n.startsWith("free-u-") || n.startsWith("free-h-")) &&
                (c==RouterTags.queue(n) || c.startsWith(RouterTags.queue(n)+" until=")) && o.v("max-limit")=="1G/1G"
            "/ip/route" -> o.hasFields("dst-address" to RouterSetup.TUNNEL_NET,"gateway" to wg,"routing-table" to "main") &&
                c in setOf("ARAM-TEK return","$tag - Return")
            "/ip/address" -> o.v("interface")==wg && c in setOf("aramtek",tag) && o.v("address").matches(Regex("10[.]99[.][0-9]+[.][0-9]+/32"))
            "/interface/wireguard/peers" -> o.v("interface")==wg && c in setOf("aramtek-server",tag) && o.v("allowed-address")==RouterSetup.TUNNEL_NET
            "/interface/wireguard" -> n==wg && c in setOf("ARAM-TEK",tag)
            "/user" -> n=="ispapp" && o.v("group")=="isp-app" && c in setOf("","ARAM-TEK - Management Account")
            else -> false
        }
    }

    private suspend fun interfaces(api:RouterApi)=api.rows("/interface/wireguard","name,comment,public-key").filter { it.v("name")==wg }
    private suspend fun users(api:RouterApi)=api.rows("/user","name,group,comment")
    private suspend fun checkTunnel(api:RouterApi):Boolean {
        val iface=interfaces(api)
        if(iface.any { !owned("/interface/wireguard",it) }) throw SetupFailure("wg-isp: ownership unknown")
        for(path in listOf("/interface/wireguard/peers","/ip/address","/ip/route")) {
            val fields=when(path) {
                "/ip/route" -> "gateway,dst-address,routing-table,dynamic,comment"
                "/ip/address" -> "interface,address,comment,dynamic"
                else -> "interface,allowed-address,comment,dynamic"
            }
            val rows=api.objects(api.call("GET",path+"?"+(if(path=="/ip/route") "gateway" else "interface")+"=wg-isp&.proplist=.id,$fields"))
            if(rows.any { (it.v("interface")==wg || it.v("gateway")==wg) && !it.optBoolean("dynamic") && !owned(path,it) })
                throw SetupFailure("wg-isp: $path — "+tr("Review manually"))
        }
        return iface.isNotEmpty()
    }
    suspend fun checkNetwork(api:RouterApi,expectedKey:String,expectedIp:String):Int {
        val tunnels=api.rows("/interface/wireguard","name,listen-port,public-key")
        val local=tunnels.firstOrNull { it.v("name")==wg }
        if(local!=null && expectedKey.isNotBlank() && local.v("public-key")!=expectedKey)
            throw SetupFailure(tr("WireGuard public key mismatch"))
        if(tunnels.any { it.v("name")!=wg && it.v("listen-port")=="13231" })
            throw SetupFailure(tr("WireGuard port 13231 is in use. Review the other tunnel in WinBox."))
        for(row in api.rows("/ip/address","address,interface,disabled")){
            if(row.optBoolean("disabled"))continue
            val address=row.v("address")
            if(row.v("interface")==wg){
                if(expectedIp.isNotBlank() && address!="$expectedIp/32")
                    throw SetupFailure(tr("Check the assigned wg-isp address before repair."))
            } else if(overlapsManagementAddress(address))
                throw SetupFailure(tr("A local address overlaps 10.99.0.0/16. Review IP > Addresses."))
        }
        val services=api.rows("/ip/service","name,port,disabled,proto,certificate,dynamic")
        val ssl=services.firstOrNull { it.v("name")=="www-ssl" && !it.optBoolean("dynamic") }
            ?: throw SetupFailure(tr("The router has no secure web service (www-ssl)."))
        val current=ssl.v("port").toIntOrNull()
        val port=when {
            api.connection().useHttps -> api.connection().port
            current!=null && current in 1..65535 && current!=443 -> current
            else -> RouterSetup.REST_PORT
        }
        if(!api.connection().useHttps && services.any {
            it.v("name")!="www-ssl" && !it.optBoolean("disabled") && it.v("proto")!="udp" && it.v("port")==port.toString()
        })throw SetupFailure(tr("Port %s is busy. Check www-ssl in IP > Services.",port))
        return port
    }
    internal enum class SetupMode { Install, Repair, Review }

    // Called only after checking tunnel, user, scheduler and certificate ownership.
    internal fun setupMode(registered:Boolean, tunnel:Boolean, scheduler:Boolean,
                           userComment:String?, certificate:Boolean, groupOnly:Boolean,
                           baseline:Boolean):SetupMode {
        if (!tunnel && !scheduler && !baseline && userComment?.isBlank()==true)
            return SetupMode.Review
        if (groupOnly && !baseline) return SetupMode.Review
        if (registered || tunnel || scheduler || userComment!=null || certificate || groupOnly)
            return SetupMode.Repair
        return SetupMode.Install
    }

    suspend fun prepare(api:RouterApi,session:Session,serial:String,registered:Boolean,allowRepair:Boolean=true):Boolean {
        if(api.connection().username=="ispapp") throw SetupFailure(tr("Use local admin access"))
        val tunnel=checkTunnel(api)
        val routes=api.objects(api.call("GET","/ip/route?dst-address=10.99.0.0%2F16&.proplist=dst-address,routing-table,gateway,disabled,comment"))
        for(r in routes) {
            if(r.v("dst-address")==RouterSetup.TUNNEL_NET && r.v("routing-table")=="main" &&
                !r.optBoolean("disabled") && r.v("gateway")!=wg) throw SetupFailure(tr("Another route already uses the tunnel network.")+" "+r.v("gateway"))
        }
        val people=users(api)
        val app=people.firstOrNull { it.v("name")=="ispapp" }
        if(app!=null && !owned("/user",app) || people.any { it.v("group")=="isp-app" && it.v("name")!="ispapp" })
            throw SetupFailure("ispapp / isp-app: "+tr("Review manually"))
        val schedules=api.rows("/system/scheduler","name,on-event,comment")
        val existing=schedules.filter { it.v("name") in jobs || it.v("name")==TempOpen.SWEEP }
        if(existing.any { !owned("/system/scheduler",it) }) throw SetupFailure("Scheduler: "+tr("Review manually"))
        val cert=api.rows("/certificate","name,common-name").firstOrNull { it.v("name")==RouterSetup.CERT }
        if(cert!=null && cert.v("common-name")!="ARAM-TEK router") throw SetupFailure("aramtek-rest: "+tr("Review manually"))
        val baseline=session.baseline(serial)!=null
        val groupOnly=!registered && !tunnel && app==null && existing.isEmpty() && cert==null &&
            api.rows("/user/group","name").any { it.v("name")=="isp-app" }
        val repairing=when(setupMode(registered,tunnel,existing.isNotEmpty(),app?.v("comment"),cert!=null,groupOnly,baseline)) {
            SetupMode.Review -> throw SetupFailure("ispapp / isp-app: "+tr("Review manually"))
            SetupMode.Repair -> true
            SetupMode.Install -> false
        }
        if(repairing && !allowRepair) throw SetupFailure(tr("Review manually"))
        if(!repairing) {
            val service=api.rows("/ip/service","name,disabled,port,certificate").first { it.v("name")=="www-ssl" }
            val dns=JSONObject(api.call("GET","/ip/dns"))
            val saved=JSONObject()
            for(k in Addons.dnsSettings.map { it.first }+listOf("cache-size","max-concurrent-queries","servers"))
                if(dns.has(k)) saved.put(k,dns.v(k))
            val originals=JSONObject().put("tls",service).put("dns",saved)
            for((path,field) in listOf("/ip/hotspot/user/profile" to "insert-queue-before","/ip/hotspot/profile" to "install-hotspot-queue")) {
                val entries=JSONObject()
                for(profile in api.rows(path,"name,$field")) {
                    if(profile.v(field).isNotBlank()) entries.put(profile.getString(".id"),profile)
                }
                originals.put(path,entries)
            }
            session.saveBaseline(serial,originals.toString())
        }
        return repairing
    }

    internal fun sameRegistration(row:JSONObject,serial:String,key:String):Boolean =
        serial.isNotBlank() && row.v("serial").equals(serial,true) &&
            (row.v("public_key").isBlank() || row.v("public_key")==key)

    private suspend fun registration(session:Session,serial:String,key:String):Pair<Int,String>? {
        val token=session.token ?: return null
        return withContext(Dispatchers.IO) {
            val list=ServerApi.routers(token)
            (0 until list.length()).map { list.getJSONObject(it) }.singleOrNull {
                sameRegistration(it,serial,key)
            }?.let { row ->
                val revision=row.v("identity_revision")
                if(revision.matches(Regex("[a-f0-9]{64}"))) row.getInt("id") to revision else null
            }
        }
    }
    suspend fun scan(api:RouterApi,session:Session):RemovalPlan {
        val conn=api.connection()
        if(conn.username=="ispapp" || conn.host.startsWith("10.99.")) throw SetupFailure(tr("Use local admin access"))
        val ident=api.identity()
        val serial=ident.serial?.uppercase() ?: throw SetupFailure(tr("Hardware serial required"))
        if(PublicHotspot.read(api).token!=null) throw SetupFailure(tr("Close the public hotspot before removal."))
        val key=interfaces(api).singleOrNull()?.v("public-key").orEmpty()
        checkTunnel(api)
        val tasks=mutableListOf<RemovalItem>()
        val review=mutableListOf<String>()
        val baseline=session.baseline(serial)?.let { JSONObject(it) }
        val dns=JSONObject(api.call("GET","/ip/dns"))
        val was=baseline?.optJSONObject("dns")
        val activeDns=dns.v("allow-remote-requests") !in setOf("no","false")
        val paths=listOf("/system/scheduler","/system/script","/ip/firewall/nat","/ip/firewall/filter",
            "/ip/firewall/mangle","/ip/firewall/address-list","/queue/simple","/ip/dns/static","/ip/route","/ip/address",
            "/interface/wireguard/peers","/interface/wireguard")
        val items=paths.associateWith { path ->
            when(path) {
                "/interface/wireguard" -> interfaces(api)
                "/interface/wireguard/peers" -> api.rows(path,"interface,comment,allowed-address,public-key,disabled,endpoint-address,endpoint-port,persistent-keepalive")
                "/ip/route" -> api.objects(api.call("GET","/ip/route?gateway=wg-isp&.proplist=.id,dst-address,comment,gateway,routing-table,dynamic"))
                "/system/scheduler" -> api.rows(path,"name,comment,on-event,disabled,policy,interval,start-time")
                "/system/script" -> api.rows(path,"name,comment,source,policy")
                else -> api.rows(path)
            }
        }
        val guards=items.getValue("/ip/firewall/filter").filter { owned("/ip/firewall/filter",it) && it.v("comment").startsWith("ARAM-TEK - Protect DNS") }
        val restore=JSONObject()
        if(guards.map { it.v("protocol") }.toSet()==setOf("tcp","udp") && was!=null) {
            for((k,v) in Addons.dnsSettings+listOf("servers" to Addons.FALLBACK_DNS_SERVERS,
                "cache-size" to Addons.CACHE_SIZE_KIB.toString(),"max-concurrent-queries" to Addons.MAX_QUERIES.toString())) {
                val now=dns.v(k)
                val original=was.v(k)
                if(!was.has(k) || now==original || (k=="servers" && original.isNotEmpty())) continue
                if(now==v || (k=="allow-remote-requests" && now=="true") || (k=="cache-size" && now==v+"KiB"))
                    restore.put(k,original)
                else review.add("DNS: $k")
            }
        }
        val retain=activeDns && restore.v("allow-remote-requests") !in setOf("no","false")
        if(restore.length()>0) tasks.add(planned("/ip/dns/set",dns,"DNS",restore.toString()))
        for((path,rows) in items) for(o in rows) {
            val c=o.v("comment")
            val n=o.v("name")
            if(!owned(path,o)) {
                if(!o.optBoolean("dynamic") && (c.startsWith("ARAM-TEK") || n.startsWith("aramtek-"))) review.add("$path $n")
                continue
            }
            if(retain && (o in guards || n=="aramtek-dns-clients")) {
                review.add("DNS: "+n.ifBlank { c })
                continue
            }
            tasks.add(planned(path,o,n.ifBlank { c }))
        }
        val hasQueues=tasks.any { it.path=="/queue/simple" }
        if(hasQueues && baseline==null) review.add("Hotspot: insert-queue-before / install-hotspot-queue")
        if(hasQueues && baseline!=null) {
            val queued=mutableListOf<RemovalItem>()
            var uncertain=false
            for((path,field) in listOf("/ip/hotspot/user/profile" to "insert-queue-before","/ip/hotspot/profile" to "install-hotspot-queue")) {
                val saved=baseline.optJSONObject(path) ?: continue
                for(row in api.rows(path,"name,$field")) {
                    val id=row.getString(".id")
                    val prior=saved.optJSONObject(id) ?: continue
                    if(prior.v("name")!=row.v("name") || prior.v(field)==row.v(field)) continue
                    if((field=="insert-queue-before" && row.v(field)=="bottom" && prior.v(field)=="first") ||
                        (field=="install-hotspot-queue" && row.v(field) in setOf("no","false") && prior.v(field) in setOf("true","yes")))
                        queued.add(planned(path,row,row.v("name"),JSONObject().put(field,prior.v(field)).toString()))
                    else { uncertain=true; review.add(field+" "+row.v("name")) }
                }
            }
            if (!uncertain) tasks.addAll(queued)
        }
        for(o in api.rows("/ip/hotspot/user/profile","name,on-login")) {
            val code=o.v("on-login")
            if(code.contains(HotspotScripts.BEGIN) && !code.contains(HotspotScripts.END)) review.add("Hotspot: "+o.v("name"))
            if(code.contains(HotspotScripts.BEGIN) && code.contains(HotspotScripts.END))
                tasks.add(planned("/ip/hotspot/user/profile",o,o.v("name"),
                    JSONObject().put("on-login",HotspotScripts.strip(code)).toString()))
        }
        val people=users(api)
        val user=people.singleOrNull { owned("/user",it) }
        val proof=key.isNotEmpty() || baseline!=null || tasks.any { it.label=="aramtek-heartbeat" }
        if(user!=null && (proof || user.v("comment").isNotEmpty())) {
            tasks.add(planned("/user",user,"ispapp"))
            if(people.none { it.v("group")=="isp-app" && it.v("name")!="ispapp" })
                api.rows("/user/group","name").singleOrNull { it.v("name")=="isp-app" }?.let {
                    tasks.add(planned("/user/group",it,"isp-app"))
                }
        } else if(people.any { it.v("name")=="ispapp" }) review.add("ispapp")
        val tls=api.rows("/ip/service","name,disabled,certificate,port").firstOrNull { it.v("name")=="www-ssl" }
        val cert=api.rows("/certificate","name,common-name").singleOrNull { it.hasFields("name" to "aramtek-rest","common-name" to "ARAM-TEK router") }
        val previous=baseline?.optJSONObject("tls")
        if(cert!=null) {
            if(tls!=null && tls.v("certificate")=="aramtek-rest" && previous!=null &&
                previous.v("certificate")!="aramtek-rest" && tls.v("port")==baseline?.optString("port") &&
                !tls.optBoolean("disabled") && !previous.optBoolean("disabled") && previous.v("port")==tls.v("port") &&
                previous.v("certificate").isNotBlank() && previous.v("certificate")!="none") {
                // Changing the live REST certificate prevents verified cleanup over this pinned connection.
                review.add("www-ssl / aramtek-rest")
            } else if(tls!=null && tls.v("certificate")!="aramtek-rest" && previous!=null && previous.v("certificate")!="aramtek-rest")
                tasks.add(planned("/certificate",cert,"aramtek-rest"))
            else review.add("www-ssl / aramtek-rest")
        }
        val registered=try { registration(session,serial,key) } catch(e:ServerException) { review.add("Server"); null }
        return RemovalPlan(serial,ident.model,conn.host,key,tasks,review.distinct(),registered?.first,registered?.second)
    }

    suspend fun apply(api:RouterApi,session:Session,plan:RemovalPlan,unlink:Boolean,progress:(String)->Unit) {
        val token=session.token
        val account=session.accountId
        fun checkSession(){check(session.token==token && session.accountId==account){tr("Settings changed. Scan again.")}}
        if(scan(api,session)!=plan) throw SetupFailure(tr("Settings changed. Scan again."))
        if(unlink && (plan.review.isNotEmpty() || plan.actions.any { it.path=="/ip/service" } || plan.serverRevision==null || token==null))
            throw SetupFailure(tr("Review manually"))
        for(t in plan.actions) {
            checkSession()
            if(t.path=="/interface/wireguard")checkTunnel(api)
            if(t.path=="/user/group" && users(api).any{it.v("group")=="isp-app"})throw SetupFailure(tr("Review manually"))
            progress(t.path)
            val live=if(t.path=="/ip/dns/set") JSONObject(api.call("GET","/ip/dns")) else {
                if(!t.id.matches(Regex("[*][A-Fa-f0-9]+")))throw SetupFailure(tr("Review manually"))
                JSONObject(api.call("GET",t.path+"/"+t.id))
            }
            if(t.fields.isEmpty() || fingerprint(live,t.fields)!=t.before)throw SetupFailure(tr("Settings changed. Scan again."))
            checkSession()
            when {
                t.path=="/ip/dns/set" -> {
                    val body=JSONObject(requireNotNull(t.change))
                    api.call("POST",t.path,body)
                    if(body.has("allow-remote-requests") &&
                        JSONObject(api.call("GET","/ip/dns")).v("allow-remote-requests") !in setOf("false","no"))
                        throw SetupFailure("DNS: "+tr("Review manually"))
                }
                t.change!=null -> api.call("PATCH",t.path+"/"+t.id,JSONObject(t.change))
                else -> api.call("DELETE",t.path+"/"+t.id)
            }
        }
        run {
            progress(tr("Verify cleanup"))
            val after=scan(api,session)
            if(after.serial!=plan.serial || (unlink && (after.review.isNotEmpty() || after.actions.isNotEmpty())) || after.actions.any { item -> plan.actions.any {
                it.path==item.path && it.id==item.id
            } }) throw SetupFailure(tr("Review manually"))
        }
        if(unlink) {
            progress("Server")
            val id=requireNotNull(plan.serverId)
            checkSession()
            val revision=requireNotNull(plan.serverRevision)
            if(registration(session,plan.serial,plan.key)!=(id to revision)) throw SetupFailure(tr("Settings changed. Scan again."))
            checkSession()
            withContext(Dispatchers.IO) { checkSession(); ServerApi.unlinkExact(requireNotNull(token),id,revision) }
        }
    }
}
