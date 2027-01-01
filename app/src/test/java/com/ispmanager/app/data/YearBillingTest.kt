package com.ispmanager.app.data

import java.time.LocalDate
import java.time.YearMonth
import org.junit.Assert.*
import org.junit.Test

class YearBillingTest {
    private val jan = LocalDate.of(2027,1,16)
    private val december = YearMonth.of(2026,12)
    private val raw = "Sam | - | day:15 | fee:12 | disc:2 | 2026: paid11 unpaid12"
    private fun subscriber(text:String=raw) =
        Subscriber("*7","sam","profile",false,text,CommentCodec.parse(text),false,"","")

    @Test fun newYearKeepsDecembersDebtAndSeparatesJanuary() {
        val customer = subscriber()
        val early = customer.dues(jan.withDayOfMonth(1))
        assertEquals("$10",early.past.balanceText())
        assertEquals("$10",early.due.balanceText())
        assertEquals("$20",early.outstanding.balanceText())
        assertEquals(listOf(december),early.reminder.map { it.period })
        assertEquals("$20",customer.dues(jan).reminder.balanceText())
        assertEquals("$20",customer.dues(jan).outstanding.balanceText())
        assertEquals(raw,customer.rawComment)
    }

    @Test fun oldDebtRemainsVisibleAfterPayingCurrentMonthAndNoExtraCutoff() {
        val next = collectionComment(raw,2027,1,null)
        val customer = subscriber(next)
        assertNull(cutoffLateDays(customer.info,jan))
        assertNull(customer.dues(jan).current)
        assertEquals(listOf(december),customer.dues(jan).reminder.map { it.period })
        val cleared = collectionComment(next,2026,12,null)
        assertTrue(subscriber(cleared).dues(jan).outstanding.isEmpty())
        assertEquals(cleared,collectionComment(cleared,2026,12,null))
        assertNotEquals(broadbandKey(raw,"sam",2026,1),broadbandKey(raw,"sam",2027,1))
        val reopened = paymentComment(cleared,2026,12,false)
        assertEquals(listOf(december),subscriber(reopened).dues(jan).past.map { it.period })
        assertEquals(true,CommentCodec.parse(reopened).isPaid(2027,1))
    }

    @Test fun historicalGapsAfterStartCountOnceAndEarlierMonthsNeverAccrue() {
        val s = subscriber("Sam | - | fee:5 | 2026: paid10 paid12")
        assertEquals(listOf(YearMonth.of(2026,11)),s.dues(jan).past.map { it.period })
        assertEquals("$10",s.dues(jan).outstanding.balanceText())
        assertTrue(s.copy(disabled=true).dues(jan).outstanding.isEmpty())
        assertTrue(subscriber("Sam | - | fee:9").dues(jan).past.isEmpty())
        assertTrue(subscriber("Sam | - | 2027: paid2").dues(jan).past.isEmpty())
        val grace = subscriber(raw + " | until:2027-01-20").dues(jan)
        assertTrue(grace.reminder.isEmpty())
        assertEquals("$10",grace.past.balanceText())
    }

    @Test fun oldInstallmentPreservesOriginalChargeEvenAfterCurrencyChange() {
        val original = collectionComment(raw,2026,12,PartialMonth(10.0,4.0))
        val changed = subscriber(original.replace("fee:12","fee:252 | currency:TRY"))
        val state = changed.dues(jan)
        assertEquals("$6",state.past.balanceText())
        assertEquals("$6 + 250 TRY",state.outstanding.balanceText())
        assertEquals("250 TRY",subscriber(collectionComment(changed.rawComment,2026,12,null))
            .dues(jan).outstanding.balanceText())
        assertEquals("—",subscriber("Sam | - | 2026: unpaid12").dues(jan).past.balanceText())
    }

    @Test fun annualCashUsesCollectionDateAndEachOriginalRate() {
        val key = broadbandKey(raw,"sam",2026,12)
        val fx = Exchange.parse("ل.س","10000")
        val one = dollarCollection(null,key,"sam",10.0,CollectionInput(10.0,40000.0,"ل.س",fx),"2026-12-31")
        val two = dollarCollection(one,key,"sam",10.0,CollectionInput(6.0,72000.0,"ل.س",
            Exchange.parse("ل.س","12000")),"2027-01-01")
        val legacy = SaleEntry("old","2027-01-02",SaleEntry.HOTSPOT,100.0,"card","TRY")
        val cash = listOf(two,legacy).cashRows()
        val last = cash.annualCash(2026)
        val next = cash.annualCash(2027)
        assertEquals("40000 ل.س",last.byMonth.getValue(12).cashTotals())
        assertEquals("72000 ل.س + 100 TRY",next.byMonth.getValue(1).cashTotals())
        assertEquals("$4",decimalMoney(last.usd,"$"))
        assertEquals("$6",decimalMoney(next.usd,"$"))
        assertEquals(1,next.withoutRate)
        assertTrue(cash.annualCash(2025).rows.isEmpty())
        assertEquals(cash.size,last.rows.size+next.rows.size)
    }

    @Test fun isolatedBackpaymentCannotManufactureDebtsInTheGap() {
        val anchored = anchorBackPayment(raw,2024,3,jan)
        val open = collectionComment(anchored,2024,3,PartialMonth(10.0,3.0))
        val s = subscriber(open)
        assertEquals(YearMonth.of(2026,11),s.info.billingFrom)
        assertEquals(listOf(YearMonth.of(2024,3),december),s.dues(jan).past.map { it.period })
        assertEquals("$17",s.dues(jan).past.balanceText())
        val edited = subscriberEditComment(open,s.info.copy(name="New name"))
        assertEquals(edited,anchorBackPayment(edited,2024,3,jan))
        val closed = collectionComment(edited,2024,3,null)
        assertEquals(listOf(december),subscriber(closed).dues(jan).past.map { it.period })
        assertEquals(raw,anchorBackPayment(raw,2026,12,jan))
        assertTrue(runCatching { paymentComment(anchored+" | aram-from:2026-04",2027,1,true) }.isFailure)
    }

    @Test fun preserveMultipleYearsAndFailSafelyAtCapacity() {
        val old = "Sam | - | 2024: paid1 | 2025: unpaid3 | 2026: paid11"
        val info = CommentCodec.parse(old)
        // The creation guard must still fail rather than silently trim imports.
        assertTrue(runCatching { checkedSubscriberComment(info) }.isFailure)
        assertEquals(info.months,CommentCodec.parse(CommentCodec.encode(info)).months)
        val edited = subscriberEditComment(old,info.copy(phone="123"))
        assertEquals(info.months,CommentCodec.parse(edited).months)
        val updated = paymentComment(old,2027,1,true)
        assertEquals(info.withMonth(2027,1,true).months,CommentCodec.parse(updated).months)
        val full = old+" | "+"س".repeat(96)
        assertFalse(commentFits(full+" | 2027: paid1",full))
        assertTrue(runCatching { paymentComment(full,2027,1,true) }.isFailure)
    }
}
