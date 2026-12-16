package com.ispmanager.app.data

import org.junit.Assert.*
import org.junit.Test

class PublicAccessTest {
    private val token="abcdefghijkm"
    @Test fun restoreOnlyTaggedRows() {
        val start=PublicHotspot.source(token,0)
        val stop=PublicHotspot.source(token,-1)
        assertTrue(start.contains("/ip hotspot find where disabled=no"))
        assertTrue(start.contains("disabled=yes"))
        assertFalse(start.contains("/system scheduler add"))
        assertTrue(stop.contains("ARAM-TEK - Public Hotspot $token|"))
        assertTrue(stop.contains("disabled=no comment=[:pick"))
        assertFalse(stop.contains("disabled=yes"))
        assertFalse(stop.contains("ZZ"))
    }
    @Test fun timedModeAndValidation() {
        val timed=PublicHotspot.source(token,15)
        assertTrue(timed.contains("/system scheduler add"))
        assertTrue(timed.contains("[:timestamp]"))
        assertTrue(timed.contains("15m"))
        assertFalse(timed.contains("ZZ"))
        assertTrue(runCatching { PublicHotspot.source(token,1441) }.isFailure)
        assertTrue(runCatching { PublicHotspot.source("bad;token",1) }.isFailure)
    }
    @Test fun fastAndVideoDomainsAreShared() {
        val expected=setOf("fast.com","netflix.com","netflix.net","nflxvideo.net","nflxso.net","nflxext.com","nflximg.net","nflximg.com","netflixdnstest10.com","nflxsearch.net")
        for(id in listOf(Addons.SPEED_BLOCK,Addons.SPEED_FREE)) {
            val dns=requireNotNull(Addons.specs.getValue(id).dns)
            assertEquals(Addons.SPEED_LIST,dns.list)
            assertTrue(dns.domains.containsAll(expected))
        }
    }
}
