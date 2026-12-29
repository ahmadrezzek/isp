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

internal data class DoctorSnmpEvidence(val target:SnmpTarget,val report:SnmpReport,val atMs:Long,val encrypted:Boolean,val networkHandle:Long)
internal fun currentDoctorSnmp(rows:List<DoctorSnmpEvidence>,now:Long,networkHandle:Long?):List<DoctorSnmpEvidence> =
    if(networkHandle==null)emptyList() else rows.filter{it.networkHandle==networkHandle && now-it.atMs in 0L..120_000L}.distinctBy{it.target.host}

internal fun doctorSnmpConflicts(evidence:Map<String,DoctorReach>,nodeHosts:Map<String,String>,rows:List<DoctorSnmpEvidence>):Set<String> {
    val hosts=rows.map{it.target.host}.toSet()
    return evidence.filter{(id,reach)->reach==DoctorReach.DOWN && nodeHosts[id] in hosts}.keys
}
