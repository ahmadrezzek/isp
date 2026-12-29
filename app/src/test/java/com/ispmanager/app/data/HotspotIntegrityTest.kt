package com.ispmanager.app.data

import com.ispmanager.app.ui.CardDraft
import com.ispmanager.app.ui.CardSpec
import com.ispmanager.app.ui.decodeCardDraft
import com.ispmanager.app.ui.encodeCardDraft
import com.ispmanager.app.ui.validateCardSpec
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class HotspotIntegrityTest {
    private val expected=CardExpectation("batch","basic","2d","10 SYP","1h","1048576")
    private fun card(name:String="a",pass:String="p")=HotspotCard("*A",name,pass,"basic",false,
        CardCodec.issuanceComment("batch","10 SYP",name),"2d","batch","10 SYP","",false,"0s",
        email="2@nobind.com",limitUptime="01:00:00",limitBytes="1048576")

    @Test fun strictDurationAndExactIssuance() {
        assertEquals(3600L,cardDuration("1h"))
        assertEquals(3600L,cardDuration("01:00:00"))
        assertEquals(788400L,cardDuration("1w2d03:00:00"))
        assertNull(cardDuration("1h garbage"))
        assertNull(cardDuration("9223372036854775807d"))
        assertNull(cardDuration("01:60:00"))
        val c=card()
        assertTrue(expected.matches(c,"a","p"))
        assertEquals(emptyList<Pair<String,String>>(),remainingDraftCodes(listOf("a" to "p"),setOf("a"),listOf(c),"batch","basic",expected))
        for(bad in listOf(c.copy(validity="3d"),c.copy(price="20 SYP"),c.copy(limitBytes="0"),
            c.copy(limitUptime="2h"),c.copy(comment=c.comment+" other=changed"),c.copy(bytesIn=1),
            c.copy(passwordReadable=false),c.copy(email="3@nobind.com"))) {
            assertFalse(expected.matches(bad,"a","p"))
            assertNull(remainingDraftCodes(listOf("a" to "p"),setOf("a"),listOf(bad),"batch","basic",expected))
        }
        assertTrue(runCatching{CardCodec.changePeriod("36500d","1d",true)}.isFailure)
    }

    @Test fun stableReceiptsAndSeparateRenewalCycles() {
        val c=card()
        val stamp="2026-12-18_12:30:00"
        val used=c.copy(firstAt=stamp,comment=stamp+c.comment+" first=2w at="+stamp)
        val receipt=cardSaleEntry(used)!!
        assertEquals("2026-12-18",receipt.date)
        assertEquals("SYP",receipt.currency)
        assertEquals(receipt.id,cardSaleEntry(used.copy(name="renamed"))!!.id)
        val renewed=CardCodec.renewalComment(used.copy(comment=used.comment+" note=keep"))
        assertEquals(cardIdentity(used.comment)!!.first,cardIdentity(renewed)!!.first)
        assertNotEquals(cardIdentity(used.comment)!!.second,cardIdentity(renewed)!!.second)
        assertTrue(renewed.contains("note=keep"))
        assertFalse(renewed.contains("first="))
        assertNotEquals(receipt.id,cardSaleKey(c.copy(comment=renewed)))
        assertNull(cardSaleEntry(c.copy(comment=renewed)))
        assertTrue(runCatching{cardSaleEntry(used.copy(firstAt="bad"))}.isFailure)
        assertTrue(runCatching{cardSaleEntry(used.copy(comment=used.comment+" cid=bad"))}.isFailure)
        assertTrue(runCatching{cardSaleEntry(c.copy(uptime="2s"))}.isFailure)
        assertEquals("hs:a:batch",cardSaleKey(c.copy(comment=CardCodec.metadata("batch","10 SYP"))))
    }

    @Test fun durableDraftRoundTripRejectsCorruptAndDuplicateCodes() {
        val spec=CardSpec("basic",2,"AB","10 SYP",3,0,0,6,0,2,"d",1,1)
        val draft=CardDraft(spec,"batch",listOf("AB123" to "AB123","AB456" to "AB456"),"a".repeat(64))
        assertEquals(draft,decodeCardDraft(JSONObject(encodeCardDraft(draft).toString())))
        val duplicate=JSONArray().put(JSONArray().put("AB123").put("AB123")).put(JSONArray().put("AB123").put("AB123"))
        assertTrue(runCatching{decodeCardDraft(encodeCardDraft(draft).put("codes",duplicate))}.isFailure)
        assertTrue(runCatching{decodeCardDraft(encodeCardDraft(draft).put("router",""))}.isFailure)
        assertTrue(runCatching{validateCardSpec(spec.copy(count=501))}.isFailure)
        assertTrue(runCatching{validateCardSpec(spec.copy(limitHours=0))}.isFailure)
    }

    private fun live(c:HotspotCard)=JSONObject().put(".id",c.id).put("name",c.name).put("password",c.password)
        .put("profile",c.profile).put("email",c.email).put("comment",c.comment).put("disabled","false")
        .put("uptime",c.uptime).put("limit-uptime",c.limitUptime).put("limit-bytes-total",c.limitBytes)

    private fun server(block:(MockWebServer,RouterApi)->Unit) {
        val http=MockWebServer()
        http.start(InetAddress.getByName("127.0.0.1"),0)
        try { block(http,RouterApi(RouterConn("test","test","127.0.0.1",http.port,"u","p",false,null),allowPlainHttp=true)) }
        finally {http.shutdown()}
    }

    @Test fun lostWriteReplyReadsBackInsteadOfRepeatingPut()=server{http,api->
        http.enqueue(MockResponse().setBody("[]"))
        http.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        http.enqueue(MockResponse().setBody(JSONArray().put(live(card())).toString()))
        runBlocking{api.addConfirmedCard("a","p",expected)}
        assertEquals(listOf("GET","PUT","GET"),List(3){http.takeRequest().method})
        http.enqueue(MockResponse().setBody(JSONArray().put(live(card().copy(limitBytes="0"))).toString()))
        assertTrue(runCatching{runBlocking{api.addConfirmedCard("a","p",expected)}}.isFailure)
        assertEquals(4,http.requestCount)
    }

    @Test fun missingReadbackKeepsIssuanceUnconfirmed()=server{http,api->
        http.enqueue(MockResponse().setBody("[]"))
        http.enqueue(MockResponse().setBody("{}"))
        http.enqueue(MockResponse().setBody("[]"))
        assertTrue(runCatching{runBlocking{api.addConfirmedCard("a","p",expected)}}.isFailure)
        assertEquals(3,http.requestCount)
    }

    @Test fun foreignExpiryScriptIsNeverOverwritten()=server{http,api->
        http.enqueue(MockResponse().setBody("""[{".id":"*1","name":"isp-expiry","source":"# foreign","comment":"operator"}]"""))
        http.enqueue(MockResponse().setBody("[]"))
        assertTrue(runCatching{runBlocking{api.installMonitor()}}.isFailure)
        assertEquals(2,http.requestCount)
        assertEquals(listOf("GET","GET"),List(2){http.takeRequest().method})
    }

    @Test fun countsOnlyManagedCards()=server{http,api->
        http.enqueue(MockResponse().setBody("""[{"name":"managed","email":"2@nobind.com"},{"name":"other","email":"x@y"},{"name":"default","default":"true","email":"2@nobind.com"}]"""))
        http.enqueue(MockResponse().setBody("""[{"user":"managed"},{"user":"other"}]"""))
        assertEquals(1 to 1,runBlocking{api.cardCounts()})
    }
}
