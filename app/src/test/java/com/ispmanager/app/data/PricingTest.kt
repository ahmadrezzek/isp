package com.ispmanager.app.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PricingTest {
    private val fx = checkNotNull(Exchange.parse("ل.س","١٠٬٠٠٠"))
    private val key = "bb2:1234567890abcdef:2026-12"
    private val raw = "A | - | fee:8 | bid:1234567890abcdef | 2026: paid11 unpaid12"
    private val date = "2026-12-04"

    @Test fun settingIsAtomicAndNormalized() {
        assertEquals("ل.س|10000",fx.encoded)
        assertEquals(fx,Exchange.decode(fx.encoded))
        assertEquals("TRY|38.5",Exchange.parse("TRY","٣٨٫٥٠")?.encoded)
        for (unit in listOf("$","usd","US$","¤","","a|b","A2")) assertNull(Exchange.parse(unit,"1"))
        for (rate in listOf("0","-1","1e3","1.0000001","2€","$3","NaN","1000000000","1,20")) assertNull(Exchange.parse("TRY",rate))
        assertNull(Exchange.decode("TRY|1|2"))
        assertNull(Exchange.decode(""))
    }

    @Test fun newPricesAreUsdAndExistingPricesKeepTheirUnits() {
        assertEquals(CurrencyAmount(2.5,"$"),usdPrice("٢٫٥"))
        assertNull(usdPrice("13000 ل.س"))
        assertEquals("$8  ≈  80000 ل.س",fx.display(8.0))
        assertEquals("13000 ل.س",fx.display(13000.0,"ل.س"))
        assertEquals("5000",fx.cardDisplay("5000"))
        assertEquals("$2  ≈  20000 ل.س",fx.cardDisplay("$2"))
        val old = SaleEntry("legacy",date,SaleEntry.BROADBAND,13000.0,"a","ل.س")
        assertEquals(old,decodeSale(encodeSale(old)))
        assertNull(listOf(old).cashRows().single().usd)
    }

    @Test fun partialMonthSurvivesEditsUntilPaid() {
        val open = PartialMonth(8.0,3.0)
        val first = collectionComment(raw,2026,12,open)
        assertEquals(false,CommentCodec.parse(first).isPaid(2026,12))
        val edited = subscriberEditComment(first,CommentCodec.parse(first).copy(phone="123"))
        assertEquals(open,partialMonth(edited,2026,12))
        assertEquals(5.0,open.remaining,0.0)
        val next = collectionComment(edited,2026,12,null)
        assertEquals(true,CommentCodec.parse(next).isPaid(2026,12))
        assertEquals(true,CommentCodec.parse(next).isPaid(2026,11))
        assertNull(partialMonth(next,2026,12))
        assertEquals("1234567890abcdef",billingIdentity(next))
        assertTrue(runCatching { collectionComment("a".repeat(245),2026,1,open) }.isFailure)
    }

    @Test fun eachPartRetainsItsOwnRateDateAndCurrencyAcrossJournalAndUndo() {
        val part = dollarCollection(null,key,"a",8.0,CollectionInput(8.0,30000.0,"ل.س",fx),date)
        val later = Exchange.parse("ل.س","12000")
        val mixed = dollarCollection(part,key,"a",8.0,CollectionInput(5.0,1.0,"$",later),"2026-12-05")
        val full = dollarCollection(mixed,key,"a",8.0,CollectionInput(4.0,48000.0,"ل.س",later),"2026-12-06")
        val pending = PendingPayment("*A","a",key,collectionComment(raw,2026,12,PartialMonth(8.0,4.0)),
            collectionComment(raw,2026,12,null),mixed,full)
        assertEquals(pending,decodePending(JSONObject(encodePending(pending).toString())))
        assertEquals(mixed,restoreSale(listOf(full),key,pending.beforeEntry).single())
        val rows = listOf(full).cashRows()
        assertEquals(listOf("2026-12-04","2026-12-05","2026-12-06"),rows.map { it.date })
        assertEquals("78000 ل.س + $1",rows.cashTotals())
        assertEquals(8.0,rows.sumOf { checkNotNull(it.usd) },0.0)
        assertEquals("ل.س|10000",full.parts.first().quote)
        assertEquals("ل.س|12000",full.parts.last().quote)
        assertTrue(runCatching { encodeSale(full.copy(amount=7.0)) }.isFailure)
    }

    @Test fun overpaymentWrongUnitZeroAndStaleBalanceRejected() {
        assertNull(CollectionInput(8.0,80001.0,"ل.س",fx).part(date))
        assertNull(CollectionInput(8.0,4.0,"TRY",fx).part(date))
        assertNull(CollectionInput(8.0,0.0,"$",fx).part(date))
        assertNull(CollectionInput(8.0,-1.0,"$",fx).part(date))
        assertNull(CollectionInput(8.0,10.0,"ل.س",null).part(date))
        assertTrue(runCatching { dollarCollection(null,key,"a",8.0,CollectionInput(6.0,2.0,"$",fx),date) }.isFailure)
        assertEquals(0.2,balance(0.3,0.1),0.0)
        assertEquals(0.333333,CollectionInput(1.0,1.0,"EUR",Exchange.parse("EUR","3")).part(date)!!.credit,0.0)
    }

    @Test fun priorYearBalanceAndReceiptUseHistoricCashNotTodaysPlanPrice() {
        val open = collectionComment(raw,2026,12,PartialMonth(8.0,3.0))
        val subscriber = Subscriber("*A","a","p",false,open,CommentCodec.parse(open).copy(fee=16.0),false,"","")
        assertEquals(listOf(2026 to 12),subscriber.openMonths())
        assertEquals(MonthBalance(3.0,5.0),subscriber.monthBalance(emptyMap(),2026,12))
        val settled = collectionComment(open,2026,12,null)
        val paid = subscriber.copy(rawComment=settled,info=CommentCodec.parse(settled).copy(fee=16.0))
        val sale = dollarCollection(null,key,"a",8.0,CollectionInput(8.0,80000.0,"ل.س",fx),date)
        assertTrue(paid.openMonths().isEmpty())
        assertEquals(MonthBalance(8.0,0.0),paid.monthBalance(mapOf(key to sale),2026,12))
        val receipt = com.ispmanager.app.ui.buildReceipt(paid,listOf(2026 to 12),"network","",listOf(sale))
        assertEquals("80000 ل.س\n= $8",receipt.amount)
    }
}
