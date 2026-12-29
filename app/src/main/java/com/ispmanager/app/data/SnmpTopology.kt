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

/** A cycle-safe breadth-first graph, preserving cross-links in the independent edge list. */
internal fun snmpTopologyLayout(graph:SnmpTopology):MapLayout {
    val adjacency=mutableMapOf<String,MutableSet<String>>()
    graph.edges.forEach{e->
        adjacency.getOrPut(e.from){linkedSetOf()}.add(e.to)
        adjacency.getOrPut(e.to){linkedSetOf()}.add(e.from)
    }
    val assigned=mutableSetOf<String>()
    val nodes=mutableListOf<MapNode>()
    var rowBase=0
    var columns=1
    val byId=graph.nodes.associateBy{it.id}
    for(start in graph.nodes){
        if(!assigned.add(start.id))continue
        val queue=ArrayDeque<Pair<String,Int>>()
        val levels=sortedMapOf<Int,MutableList<String>>()
        queue.add(start.id to 0)
        while(queue.isNotEmpty()){
            val (id,depth)=queue.removeFirst()
            levels.getOrPut(depth){mutableListOf()}.add(id)
            adjacency[id].orEmpty().forEach{if(assigned.add(it))queue.add(it to depth+1)}
        }
        val width=levels.values.maxOf{it.size}
        columns=maxOf(columns,width)
        levels.forEach{(depth,ids)->
            ids.forEachIndexed{i,id->
                val n=byId.getValue(id)
                nodes+=MapNode(id,n.name,MapKind.ROOT,null,90f+(i+(width-ids.size)/2f)*180f,48f+(rowBase+depth)*110f)
            }
        }
        rowBase+=levels.size+1
    }
    return MapLayout(nodes,columns*180f,maxOf(110f,(rowBase-1)*110f))
}
