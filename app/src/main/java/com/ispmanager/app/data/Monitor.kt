package com.ispmanager.app.data

import kotlinx.coroutines.CancellationException

/** A failed read is unknown, not an empty device list. */
internal suspend fun <T:Any> optionalMonitoringRead(read:suspend ()->T):T? =
    try{read()}catch(e:CancellationException){throw e}catch(_:Exception){null}

/** What the router looked like at one moment. Optional sources carry separate validity flags. */
data class Snapshot(
    val sectors: List<Sector>,
    val dishes: List<DishWatch>,
    val subs: Map<String, Pair<String, Int?>>,
    val ports: List<Port>,
    val activeNames: List<String> = emptyList(),
    val activeKnown: Boolean = true,
    val rogueDhcp: List<RogueDhcp> = emptyList(),
    val cards: Map<String, Pair<String, CardState>> = emptyMap(),
    val cardsKnown: Boolean = false,
    val disabledUsers: Set<String> = emptySet(),
    val netwatchKnown:Boolean=true,
    val portsKnown:Boolean=true,
    val rogueKnown:Boolean=true
) {
    val downSectors:Int? get()=sectors.count{it.isDown}.takeIf{
        netwatchKnown && sectors.all{it.isUp || it.isDown || it.status.equals("disabled",true)}
    }
    val incomplete:Boolean get()=!activeKnown || !netwatchKnown || !portsKnown || !rogueKnown || !cardsKnown || downSectors==null
}

object Monitor {
    suspend fun poll(api: RouterApi): Snapshot {
        // A valid subscriber read is the baseline; optional menu failures do not imply a router outage.
        val entries=api.secretComments()
        val subs = entries.associate { (user, comment) ->
            val info = CommentCodec.parse(comment)
            user to (info.name.ifBlank { user } to info.sector)
        }
        val watch=optionalMonitoringRead{api.watchLists()}
        val ports=optionalMonitoringRead{api.listPorts().filter{it.type=="ether" || it.type=="sfp"}}
        val rates=ports?.let{list->optionalMonitoringRead{api.ethernetStatus(list.filter{it.running && !it.disabled}.map{it.name})}}
        val active=optionalMonitoringRead{api.activeNames()}
        val rogue=optionalMonitoringRead{api.rogueDhcp(requireReadable=true)}
        val cards=optionalMonitoringRead{api.cardStates()}
        return Snapshot(watch?.first.orEmpty(),watch?.second.orEmpty(),subs,
            ports.orEmpty().map{p->rates?.get(p.name)?.let{p.copy(rate=it.first,fullDuplex=it.second)} ?: p},
            active.orEmpty(),active!=null,rogue.orEmpty(),cards.orEmpty(),cards!=null,
            entries.filter{it.third}.map{it.first}.toSet(),watch!=null,ports!=null,rogue!=null)
    }

    fun diff(prev: Snapshot?, cur: Snapshot, now: Long = System.currentTimeMillis()): List<AlertEvent> {
        if (prev == null) return emptyList()
        val out = mutableListOf<AlertEvent>()
        if(prev.netwatchKnown && cur.netwatchKnown){
            // RouterOS IDs can be reused and operators can change a host; only compare the same entry.
            fun sectors(snap:Snapshot)=snap.sectors.groupBy{it.num}.values.mapNotNull{it.singleOrNull()}
            val prevSectors=sectors(prev).associateBy{Triple(it.id,it.num,it.host)}
            val downNow=sectors(cur).filter{it.isDown}.map{it.num}.toSet()
            val downBefore=sectors(prev).filter{it.isDown}.map{it.num}.toSet()
            for(s in sectors(cur)){
                val before=prevSectors[Triple(s.id,s.num,s.host)] ?: continue
                val suffix=if(s.name.isNotBlank() && s.name!="-")" · ${s.name}" else ""
                val affected=cur.subs.values.count{it.second==s.num}.toString()
                if(s.isDown && before.isUp)out+=AlertEvent(now,"sector_down",listOf(s.num.toString(),suffix,affected,s.host))
                else if(s.isUp && before.isDown)out+=AlertEvent(now,"sector_up",listOf(s.num.toString(),suffix,affected,s.host))
            }
            fun dishes(snap:Snapshot)=snap.dishes.groupBy{it.user}.values.mapNotNull{it.singleOrNull()}
            val prevDishes=dishes(prev).associateBy{Triple(it.id,it.user,it.host)}
            for(d in dishes(cur)){
                val before=prevDishes[Triple(d.id,d.user,d.host)] ?: continue
                val (label,sector)=cur.subs[d.user] ?: (d.user to null)
                if(d.isDown && before.isUp && (sector==null || sector !in downNow))out+=AlertEvent(now,"dish_down",listOf(label,d.host))
                else if(d.isUp && before.isDown && (sector==null || sector !in downBefore))out+=AlertEvent(now,"dish_up",listOf(label,d.host))
            }
        }
        if(prev.portsKnown && cur.portsKnown){
            val previous=prev.ports.associateBy{it.name to it.type}
            for(p in cur.ports){
                val before=previous[p.name to p.type] ?: continue
                if(p.disabled || before.disabled)continue
                val oldRate=speedValue(before.rate)
                val rate=speedValue(p.rate)
                if(!p.running && before.running)out+=AlertEvent(now,"port_down",listOf(p.name,p.comment))
                else if(p.running && !before.running)out+=AlertEvent(now,"port_up",listOf(p.name,p.rate))
                else if(p.running && oldRate>0 && rate>0 && rate<oldRate)out+=AlertEvent(now,"port_rate",listOf(p.name,before.rate,p.rate))
            }
        }

        if(prev.activeKnown && cur.activeKnown){
            // Count subscribers, not PPP sessions. Do not count deleted/disabled users as network faults.
            val eligible=prev.subs.keys.intersect(cur.subs.keys)-prev.disabledUsers-cur.disabledUsers
            val before=prev.activeNames.toSet().intersect(eligible)
            val current=cur.activeNames.toSet().intersect(eligible)
            val dropped=before.size-current.size
            if(before.size>=8 && dropped>=maxOf(8,before.size*15/100) && out.none{it.kind=="sector_down"})
                out+=AlertEvent(now,"mass_drop",listOf(dropped.toString(),current.size.toString(),before.size.toString()))
            val dupBefore=prev.activeNames.groupingBy{it}.eachCount().filterValues{it>1}.keys
            val dupNow=cur.activeNames.groupingBy{it}.eachCount().filterValues{it>1}.keys
            for(u in (dupNow-dupBefore).intersect(eligible))out+=AlertEvent(now,"dup_session",listOf(cur.subs[u]?.first ?: u))
        }
        if(prev.rogueKnown && cur.rogueKnown){
            val known=prev.rogueDhcp.map{it.iface to it.mac}.toSet()
            for(r in cur.rogueDhcp.distinctBy{it.iface to it.mac})
                if((r.iface to r.mac) !in known)out+=AlertEvent(now,"rogue_dhcp",listOf(r.mac,r.iface,r.port))
        }
        if(prev.cardsKnown && cur.cardsKnown){
            for((name,state) in cur.cards){
                val before=prev.cards[name]?.second ?: continue
                if(before==CardState.NEW && state.second==CardState.USED)out+=AlertEvent(now,"card_used",listOf(name,state.first))
                else if(before!=CardState.EXPIRED && state.second==CardState.EXPIRED)out+=AlertEvent(now,"card_expired",listOf(name,state.first))
            }
        }
        return out
    }

    /** A missing/invalid rate is unknown, never a downgrade to zero. */
    fun speedValue(rate:String):Int {
        val m=Regex("""^([0-9]+(?:\.[0-9]+)?)\s*(Gbps|Mbps|G|M)$""",RegexOption.IGNORE_CASE).matchEntire(rate.trim()) ?: return 0
        val n=m.groupValues[1].toDoubleOrNull() ?: return 0
        return (n*(if(m.groupValues[2].startsWith("G",true))1000 else 1)).takeIf{it.isFinite() && it in 1.0..Int.MAX_VALUE.toDouble()}?.toInt() ?: 0
    }
}
