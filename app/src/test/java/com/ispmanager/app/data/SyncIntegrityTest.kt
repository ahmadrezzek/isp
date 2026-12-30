package com.ispmanager.app.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SyncIntegrityTest {
    @Test fun exactReceiptsOnlyAndConflictsAreDistinct(){
        val events=listOf("event-a","event-b","event-c","event-d")
        val reply=JSONObject().put("accepted",1).put("duplicates",1).put("rejected",2)
            .put("receipts",JSONArray().apply{
                events.zip(listOf("accepted","duplicate","conflict","rejected")).forEach{(id,status)->
                    put(JSONObject().put("id",id).put("status",status))
                }
            })
        assertEquals("conflict",ActionReceipts.parse(events,reply)["event-c"])
        assertTrue(runCatching{ActionReceipts.parse(events,JSONObject(reply.toString()).put("accepted",2))}.isFailure)
        val wrong=JSONObject(reply.toString())
        wrong.getJSONArray("receipts").getJSONObject(0).put("id","another-event")
        assertTrue(runCatching{ActionReceipts.parse(events,wrong)}.isFailure)
        val duplicate=JSONObject(reply.toString())
        duplicate.getJSONArray("receipts").getJSONObject(0).put("id","event-b")
        assertTrue(runCatching{ActionReceipts.parse(events,duplicate)}.isFailure)
        assertTrue(runCatching{ActionReceipts.parse(events,JSONObject().put("accepted",4))}.isFailure)
    }

    @Test fun pendingActivityIsNotPrunedByNewerSyncedHistoryOrClear(){
        val pending=(1..700).map{ActivityEntry(it.toLong(),"offline","p$it")}
        val synced=(1000..2000).map{ActivityEntry(it.toLong(),"remote","s$it",sent=true)}
        val all=ActionReceipts.retain(synced.reversed()+pending,0)
        assertEquals(700,all.count{!it.sent})
        assertEquals(500,all.count{it.sent})
        assertEquals(pending.map{it.id}.toSet(),ActionReceipts.retain(all,3000).map{it.id}.toSet())
        assertTrue(runCatching{ActionReceipts.retain((1..5001).map{ActivityEntry(it.toLong(),"pending","p$it")},0)}.isFailure)
    }

    @Test fun concurrentChangesRequireExplicitDecisionButIndependentFieldsCanSync(){
        assertEquals(CloudMerge.Decision.SEND,CloudMerge.decide(true,2,true,1,1))
        assertEquals(CloudMerge.Decision.CONFLICT,CloudMerge.decide(true,2,true,0,1))
        assertEquals(CloudMerge.Decision.APPLY,CloudMerge.decide(true,2,true,0,2))
        assertEquals(CloudMerge.Decision.APPLY,CloudMerge.decide(false,0,true,0,1))
        assertEquals(CloudMerge.Decision.CONFLICT,CloudMerge.decide(true,"my note",false,null,"server note"))
        assertEquals(CloudMerge.Decision.CONFLICT,CloudMerge.decide(true,"old note",true,"original",""))
        assertEquals(CloudMerge.Decision.SEND,CloudMerge.decide(true,"new note",true,"",""))
        assertEquals(CloudMerge.Decision.SEND,CloudMerge.decide(true,"new note",false,null,null))
        assertNull(CloudMerge.unpack(CloudMerge.pack(null)))
        assertEquals("",CloudMerge.unpack(CloudMerge.pack("")))
    }

    @Test fun registrationRevisionIsMonotonicWithBackwardClockAndSessionKeyChanges(){
        assertEquals(1000L,PushIdentity.nextRevision(0,1000))
        assertEquals(1001L,PushIdentity.nextRevision(1000,900))
        assertNotEquals(PushIdentity.sessionKey(1,"a"),PushIdentity.sessionKey(1,"b"))
        assertNotEquals(PushIdentity.sessionKey(1,"a"),PushIdentity.sessionKey(2,"a"))
        assertEquals(64,PushIdentity.sessionKey(1,"a").length)
    }

    @Test fun expiredMalformedOrRepeatedPushIsNotDisplayed(){
        val event="a".repeat(64)
        assertTrue(PushIdentity.accepts(event,"101",100,emptyList()))
        assertFalse(PushIdentity.accepts(event,"100",100,emptyList()))
        assertFalse(PushIdentity.accepts(event,null,100,emptyList()))
        assertFalse(PushIdentity.accepts("bad","101",100,emptyList()))
        assertFalse(PushIdentity.accepts(event,"101",100,listOf(event)))
        val seen=PushIdentity.remember(event,(1..300).map{it.toString()})
        assertEquals(256,seen.size)
        assertEquals(event,seen.first())
    }
}
