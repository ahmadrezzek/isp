package com.ispmanager.app.data

internal enum class DoctorReach { UP, DOWN, UNKNOWN }
internal enum class DoctorReason { FIRST_UNREACHABLE, DOWNSTREAM_REACHABLE, UPSTREAM_UNKNOWN }
internal data class DoctorFinding(val node:MapNode,val affected:Int,val reason:DoctorReason)
internal data class DoctorResult(val findings:List<DoctorFinding>,val up:Int,val down:Int,val unknown:Int)

internal fun doctorNetwatch(statuses:List<String>):DoctorReach {
    val normalized=statuses.map{it.trim().lowercase()}.distinct()
    return when(normalized.singleOrNull()){
        "up"->DoctorReach.UP
        "down"->DoctorReach.DOWN
        else->DoctorReach.UNKNOWN
    }
}

/** Interpret only a completed read-only snapshot. A configured path is a hypothesis, not proof. */
internal fun diagnoseNetwork(layout:MapLayout,evidence:Map<String,DoctorReach>,groups:Set<String>):DoctorResult {
    val byId=layout.nodes.associateBy{it.id}
    val children=layout.nodes.groupBy{it.parent}
    fun reach(id:String)=evidence[id]?:DoctorReach.UNKNOWN
    val tested=layout.nodes.filter{it.id !in groups}
    fun ancestors(n:MapNode):List<MapNode>{
        val out=mutableListOf<MapNode>();val seen=mutableSetOf(n.id)
        var p=n.parent
        while(p!=null && seen.add(p)){
            val parent=byId[p]?:break
            if(parent.id !in groups)out+=parent
            p=parent.parent
        }
        return out
    }
    fun descendants(n:MapNode):List<MapNode>{
        val out=mutableListOf<MapNode>();val seen=mutableSetOf(n.id)
        val q=ArrayDeque<MapNode>()
        children[n.id].orEmpty().forEach{q.add(it)}
        while(q.isNotEmpty()){
            val item=q.removeFirst()
            if(!seen.add(item.id))continue
            if(item.id !in groups)out+=item
            children[item.id].orEmpty().forEach{q.add(it)}
        }
        return out
    }
    val findings=tested.filter{reach(it.id)==DoctorReach.DOWN}.mapNotNull{node->
        val parents=ancestors(node)
        // Do not blame descendants for a failure already present upstream.
        if(parents.any{reach(it.id)==DoctorReach.DOWN})return@mapNotNull null
        val downstream=descendants(node)
        val reason=when{
            downstream.any{reach(it.id)==DoctorReach.UP}->DoctorReason.DOWNSTREAM_REACHABLE
            parents.any{reach(it.id)==DoctorReach.UNKNOWN}->DoctorReason.UPSTREAM_UNKNOWN
            else->DoctorReason.FIRST_UNREACHABLE
        }
        DoctorFinding(node,downstream.count{reach(it.id)==DoctorReach.DOWN},reason)
    }.sortedWith(compareBy<DoctorFinding>{it.reason.ordinal}.thenByDescending{it.affected}.thenBy{it.node.name})
    return DoctorResult(findings,tested.count{reach(it.id)==DoctorReach.UP},tested.count{reach(it.id)==DoctorReach.DOWN},
        tested.count{reach(it.id)==DoctorReach.UNKNOWN})
}
