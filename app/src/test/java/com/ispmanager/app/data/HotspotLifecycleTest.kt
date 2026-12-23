package com.ispmanager.app.data

import org.junit.Assert.*
import org.junit.Test

class HotspotLifecycleTest {
    private fun expired()=HotspotCard("*1","card","pass","profile",true,
        "<aram=batch_-> first=1d at=2026-12-20_12:00:00 expired=1","1d","batch","",
        "2026-12-20_12:00:00",true,"1h")

    @Test fun deletionRequiresSameExpiredDisabledCard(){
        val card=expired()
        assertTrue(expiredCardMatches(card,card.copy(uptime="2h")))
        for(live in listOf(card.copy(id="*2"),card.copy(name="another"),
            card.copy(disabled=false),card.copy(expired=false),card.copy(comment="renewed"),
            card.copy(batch="another"),card.copy(validity="2d"),card.copy(profile="other")))
            assertFalse(expiredCardMatches(card,live))
    }

    @Test fun malformedFirstLoginNeverAppearsAsNew(){
        assertEquals(CardState.USED,expired().copy(expired=false,firstAt="",comment="first=invalid").state)
        assertEquals(CardState.NEW,expired().copy(expired=false,firstAt="",comment="<aram=batch_->").state)
        assertEquals(null,expired().copy(validity="999999999999999999999d").expiresAt)
    }

    @Test fun durationsAreBoundedAndMustBeFullyValid(){
        assertEquals(86400L,CardCodec.validitySeconds("1d"))
        assertEquals(3600L,CardCodec.validitySeconds("1h"))
        for(value in listOf("0d","1d2h","-1d","999999999999999999999d","36501d"))
            assertEquals(null,CardCodec.validitySeconds(value))
        assertEquals("25h",CardCodec.changePeriod("1d","1h",true))
        assertEquals("2d",CardCodec.changePeriod("1d","1",true))
        assertTrue(runCatching{CardCodec.changePeriod("36500d","1h",true)}.isFailure)
        assertTrue(runCatching{CardCodec.changePeriod("bad","1h",true)}.isFailure)
    }
}
