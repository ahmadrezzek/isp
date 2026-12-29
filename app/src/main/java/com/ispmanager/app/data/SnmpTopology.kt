package com.ispmanager.app.data

internal data class SnmpObservation(val target:SnmpTarget,val report:SnmpReport?)
internal data class SnmpTopologyNode(val id:String,val name:String,val responded:Boolean?,val host:String?=null)
internal data class SnmpTopologyEdge(val from:String,val to:String,val localPort:String,val remotePort:String)
internal data class SnmpTopology(val nodes:List<SnmpTopologyNode>,val edges:List<SnmpTopologyEdge>)

/** Match only unique subtype + raw chassis ID, never a name, IP guess or LLDP port number. */
internal fun snmpTopology(observations:List<SnmpObservation>):SnmpTopology {
    val rows=observations.distinctBy{it.target.host}
    val nodes=linkedMapOf<String,SnmpTopologyNode>()
    val edges=linkedSetOf<SnmpTopologyEdge>()
    val chassis=rows.filter{it.report?.localChassisKey!=null}.groupBy{it.report!!.localChassisKey!!}
    rows.forEach{r->
        nodes[r.target.host]=SnmpTopologyNode(r.target.host,r.report?.identity?.name?.ifBlank{r.target.name} ?: r.target.name,r.report!=null,r.target.host)
    }
    rows.forEach{r->
        r.report?.neighbors.orEmpty().forEachIndexed{i,n->
            val matches=n.chassisKey?.let{chassis[it]}.orEmpty()
            val known=matches.singleOrNull()?.target?.host
            // Conflicting identities and missing identifiers must remain unverified.
            val remote=known ?: if(n.chassisKey!=null && matches.isEmpty()) "chassis:"+n.chassisKey else "unknown:"+r.target.host+":"+i
            if(remote!=r.target.host){
                if(remote !in nodes)nodes[remote]=SnmpTopologyNode(remote,n.remoteName,null)
                edges+=SnmpTopologyEdge(r.target.host,remote,n.localLabel,n.remotePort)
            }
        }
    }
    return SnmpTopology(nodes.values.toList(),edges.toList())
}

/** Breadth-first spanning forest; the edge list still contains every reported LLDP link. */
internal fun snmpTopologyLayout(graph:SnmpTopology):MapLayout {
    val byId=graph.nodes.associateBy{it.id}
    val adjacency=mutableMapOf<String,MutableSet<String>>()
    graph.edges.forEach{e->
        if(e.from in byId && e.to in byId && e.from!=e.to){
            adjacency.getOrPut(e.from){linkedSetOf()}.add(e.to)
            adjacency.getOrPut(e.to){linkedSetOf()}.add(e.from)
        }
    }
    val assigned=mutableSetOf<String>()
    val entries=mutableListOf<MapNode>()
    // Prefer the first responding registered device as a root, not an unverified neighbor.
    for(start in graph.nodes.sortedByDescending{it.responded==true}){
        if(!assigned.add(start.id))continue
        val queue=ArrayDeque<Pair<String,String?>>()
        queue.add(start.id to null)
        while(queue.isNotEmpty()){
            val (id,parent)=queue.removeFirst()
            val n=byId.getValue(id)
            entries+=MapNode(id,n.name,MapKind.ROOT,parent,0f,0f)
            adjacency[id].orEmpty().forEach{if(assigned.add(it))queue.add(it to id)}
        }
    }
    return layoutMapForest(entries)
}

internal fun snmpCrossLinks(graph:SnmpTopology,layout:MapLayout):List<Pair<String,String>> {
    val parents=layout.nodes.associate{it.id to it.parent}
    return graph.edges.map{if(it.from<it.to)it.from to it.to else it.to to it.from}.distinct()
        .filter{(a,b)->parents[a]!=b && parents[b]!=a}
}
