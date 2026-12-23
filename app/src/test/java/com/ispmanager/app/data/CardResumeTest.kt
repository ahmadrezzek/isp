package com.ispmanager.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

class CardResumeTest {
    @Test fun resumeOnlyMatchingUnusedCards(){
        val codes=listOf("a" to "p","b" to "q")
        val card=HotspotCard("*1","a","p","basic",false,"","1d","batch","1","",false,"")
        fun pending(vararg rows:HotspotCard)=remainingDraftCodes(codes,setOf("a"),rows.toList(),"batch","basic")
        assertEquals(codes.drop(1),pending(card))
        assertEquals(null,pending())
        assertEquals(null,pending(card,card))
        assertEquals(null,pending(card.copy(batch="other")))
        assertEquals(null,pending(card.copy(password="different")))
        assertEquals(null,pending(card.copy(profile="other")))
        assertEquals(null,pending(card.copy(expired=true)))
        assertEquals(null,pending(card.copy(disabled=true)))
        assertEquals(emptyList<Pair<String,String>>(),remainingDraftCodes(codes,setOf("a","b"),
            listOf(card,card.copy(id="*2",name="b",password="q")),"batch","basic"))
    }
}
