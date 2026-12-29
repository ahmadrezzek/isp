package com.ispmanager.app.data

import android.content.Context

/** Session credentials are never serialized or persisted. No protocol fallback. */
internal sealed interface LocalSnmpCredentials {
    class V2(val community:String):LocalSnmpCredentials
    class V3(val user:String,val auth:String,val privacy:String,val algorithm:LocalSnmpAuth):LocalSnmpCredentials
}
internal suspend fun readSnmpSession(context:Context,host:String,credentials:LocalSnmpCredentials,
    ports:Boolean,neighbors:Boolean,diagnostics:Boolean,allowed:()->Boolean):SnmpReport =
    when(credentials){
        is LocalSnmpCredentials.V2->readLocalSnmpReport(context,host,credentials.community,ports,neighbors,diagnostics,allowed)
        is LocalSnmpCredentials.V3->readLocalSnmpV3Report(context,host,credentials.user,credentials.auth,credentials.privacy,credentials.algorithm,ports,neighbors,diagnostics,allowed)
    }

/** Use only explicitly registered management addresses, not PPP session addresses or discovered hosts. */
internal fun registeredSnmpTargets(router:SnmpTarget?,sectors:List<Sector>,watches:List<DishWatch>,subscribers:List<Subscriber>):List<SnmpTarget> {
    val accounts=subscribers.associateBy{it.username}
    return buildList {
        router?.let{add(it)}
        sectors.forEach { s -> add(SnmpTarget(s.name.trim().takeIf{it.isNotEmpty() && it!="-"} ?: "Sector ${s.num}",s.host)) }
        watches.filter{it.user.isNotBlank()}.forEach { w ->
            add(SnmpTarget(accounts[w.user]?.label ?: w.user,w.host))
        }
        subscribers.forEach { s -> add(SnmpTarget(s.label,s.info.dishIp)) }
    }.filter{snmpPrivateIp(it.host)}.distinctBy{it.host}
}
