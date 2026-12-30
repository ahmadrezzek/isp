package com.ispmanager.app.data

import org.json.JSONObject

internal object ActionReceipts {
    const val MAX_PENDING=5000
    private val outcomes=setOf("accepted","duplicate","rejected","conflict")
    fun parse(ids:List<String>,reply:JSONObject):Map<String,String>{
        require(ids.distinct().size==ids.size)
        val entries=reply.getJSONArray("receipts")
        require(entries.length()==ids.size)
        val result=linkedMapOf<String,String>()
        for(i in 0 until entries.length()){
            val item=entries.getJSONObject(i)
            val id=item.getString("id")
            val status=item.getString("status")
            require(id in ids && status in outcomes && result.put(id,status)==null)
        }
        require(result.keys==ids.toSet())
        require(reply.getInt("accepted")==result.values.count{it=="accepted"} &&
            reply.getInt("duplicates")==result.values.count{it=="duplicate"} &&
            reply.getInt("rejected")==result.values.count{it in setOf("rejected","conflict")})
        return result
    }

    fun retain(items:List<ActivityEntry>,cleared:Long):List<ActivityEntry>{
        val pending=items.filter{!it.sent&&!it.rejected}
        require(pending.size<=MAX_PENDING)
        val visible=items.filter{(it.sent||it.rejected)&&it.time>cleared}.take(500)
        return (pending+visible).sortedByDescending{it.time}
    }
}
