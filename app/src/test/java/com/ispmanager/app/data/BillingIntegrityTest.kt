package com.ispmanager.app.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class BillingIntegrityTest {
    @Test fun editPreservesAllYearsOpaqueFieldsAndIdentity() {
        val raw="Client | 123 | fee:12.5 | custom:keep | bid:1234567890abcdef | 2024: paid12 old-token | 2025: paid1 | 2026: unpaid2"
        val next=subscriberEditComment(raw,CommentCodec.parse(raw).copy(dishIp="10.0.0.2",day=31))
        assertTrue(next.contains("custom:keep"))
        assertTrue(next.contains("2024: paid12 old-token"))
        assertEquals("1234567890abcdef",billingIdentity(next))
        assertEquals(CommentCodec.parse(raw).months,CommentCodec.parse(next).months)
        assertEquals(31,CommentCodec.parse(next).day)
        assertEquals("10.0.0.2",CommentCodec.parse(next).dishIp)
    }

    @Test fun strictMoneyAndAmbiguousHistoryDoNotSilentlyRoundOrCut() {
        for(value in listOf("1e300","0.0000001","1000000000000000","1.000000000000001","-1","NaN"))
            assertNull(billingAmountOrNull(value))
        assertEquals(0.000001,billingAmountOrNull("0.000001"))
        assertEquals(0.2,PayInfo(fee=0.3,discount=0.1).net)
        assertEquals(0.0,PayInfo(fee=0.3,discount=0.5).net)
        assertNull(profilePrice("price:12 | aram-unit:bad123"))
        for(raw in listOf("A | - | fee:NaN","A | - | day:0","A | - | day:15 | day:20","A | - | 2026: paid1 unpaid01","A | - | 2026: paid13")){
            assertTrue(runCatching{paymentComment(raw,2026,2,true)}.isFailure)
        }
        assertTrue(runCatching{checkedSubscriberComment(PayInfo(name="ع".repeat(130)))}.isFailure)
        assertTrue(runCatching{checkedSubscriberComment(PayInfo(name="A | B"))}.isFailure)
    }

    @Test fun stableBillingIdentitySurvivesRenameAndSeparatesReusedUsername() {
        val raw=withBillingIdentity("A | -","0123456789abcdef")
        val other=withBillingIdentity("A | -","abcdef0123456789")
        assertEquals(broadbandKey(raw,"old",2026,12),broadbandKey(raw,"new",2026,12))
        assertNotEquals(broadbandKey(raw,"old",2026,12),broadbandKey(other,"old",2026,12))
        assertEquals("bb:old:2026-12",broadbandKey("A | -","old",2026,12))
        assertEquals(raw,withBillingIdentity(raw,"abcdef0123456789"))
        assertTrue(runCatching{billingIdentity(raw+" | bid:abcdef0123456789")}.isFailure)
        assertEquals("sales_v1_no_router",SalesStore.ledgerName(null,"A"))
    }

    @Test fun durableIntentRoundTripAndRecoveryDistinguishExactStates() {
        val entry=SaleEntry("bb2:0123456789abcdef:2026-12","2026-12-04",SaleEntry.BROADBAND,12.50,"client","€")
        val before="Client | - | 2026: unpaid12 | bid:0123456789abcdef"
        val after=paymentComment(before,2026,12,true)
        val pending=PendingPayment("*A","client",entry.id,before,after,null,entry)
        assertEquals(pending,decodePending(JSONObject(encodePending(pending).toString())))
        assertEquals(PaymentResolution.APPLIED,paymentResolution(pending,after))
        assertEquals(PaymentResolution.NOT_APPLIED,paymentResolution(pending,before))
        assertEquals(PaymentResolution.CONFLICT,paymentResolution(pending,after+" | external:changed"))
        val other=SaleEntry("hs:test:1","2026-12-04",SaleEntry.HOTSPOT,1.5,"test")
        val committed=restoreSale(listOf(other),pending.key,pending.afterEntry)
        assertEquals(committed,restoreSale(committed,pending.key,pending.afterEntry))
        val undo=PendingPayment("*A","client",entry.id,after,before,entry,null)
        assertEquals(undo,decodePending(JSONObject(encodePending(undo).toString())))
        assertEquals(listOf(other),restoreSale(committed,undo.key,undo.afterEntry))
    }

    @Test fun csvValidatesRatherThanCoercingAndKeepsCurrency() {
        val (rows,errors)=Csv.parse("name,phone,username,password,profile,day,fee,paid,currency\n"+
            "A,-,a,p,10M,31,12.50,yes,€\n"+
            "B,-,b,p,10M,0,12.50,yes,€\n"+
            "C,-,c,p,10M,15,NaN,yes,€\n"+
            "D,-,d,p,10M,15,12.50,maybe,€")
        assertEquals(1,rows.size)
        assertEquals(3,errors.size)
        assertEquals(31,rows.single().day)
        assertEquals(12.5,rows.single().fee)
        assertEquals("€",rows.single().currency)
    }

    @Test fun salesTotalsUseDecimalAndNeverMixCurrencies() {
        val a=SaleEntry("a","2026-12-04",SaleEntry.BROADBAND,0.1,"a","€")
        val b=a.copy(id="b",amount=0.2)
        assertEquals("0.3 €",salesTotal(listOf(a,b),"€"))
        assertTrue(runCatching{salesTotal(listOf(a,b.copy(currency="$")),"€")}.isFailure)
    }

    @Test fun kickIgnoresUnrelatedRowsAndRechecksActualSession() {
        val http=MockWebServer()
        http.start(InetAddress.getByName("127.0.0.1"),0)
        try {
            http.enqueue(MockResponse().setBody("""[{".id":"*1","name":"other"},{".id":"*2","name":"client"}]"""))
            http.enqueue(MockResponse().setBody("""{".id":"*2","name":"client"}"""))
            http.enqueue(MockResponse().setBody("{}"))
            val api=RouterApi(RouterConn("test","test","127.0.0.1",http.port,"u","p",false,null),allowPlainHttp=true)
            runBlocking{api.kick("client")}
            assertEquals("GET",http.takeRequest().method)
            assertEquals("/rest/ppp/active/*2",http.takeRequest().path)
            val deleted=http.takeRequest()
            assertEquals("DELETE",deleted.method)
            assertEquals("/rest/ppp/active/*2",deleted.path)
            http.enqueue(MockResponse().setBody("""[{".id":"*2","name":"client"}]"""))
            http.enqueue(MockResponse().setBody("""{".id":"*2","name":"other"}"""))
            assertTrue(runCatching{runBlocking{api.kick("client")}}.isFailure)
            assertEquals(5,http.requestCount)
        } finally {http.shutdown()}
    }
}
