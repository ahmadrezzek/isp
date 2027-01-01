package com.ispmanager.app.data

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class BillingArchiveTest {
    private val raw = "Ali | 093 | fee:8 | custom:keep | 2025: paid12 | 2026: paid1 skip unpaid2 unpaid12 | aram-part:2026-12=8/3 | 2027: paid1 | bid:0123456789abcdef"
    private val now = LocalDate.of(2027,1,10)
    private fun customer(comment:String=raw, archive:BillingArchive?=null):Subscriber {
        val shadow = archive?.shadow(comment)
        return Subscriber("*1","u","p",false,comment,CommentCodec.parse(comment).withArchived(shadow.orEmpty()),
            false,"","",archivedComment=shadow)
    }

    @Test fun matchingServerFixtureAndNoPersonalInformation() {
        val fixture=BillingArchive("0123456789abcdef".repeat(2),"2025-12=P;2026-01=U;2026-02=10/4")
        assertEquals("1ac7814a0e00a4176f82ecc48bd8e2a1",fixture.ref)
        val plan=checkNotNull(customer().archivePlan(now.year))
        assertEquals("2025-12=P;2026-01=P;2026-02=U;2026-12=8/3",plan.record.history)
        assertFalse(plan.record.toString().contains("Ali"))
    }

    @Test fun removesOnlyEarlierPaymentTokensAndReadsAllHistoricalBalancesBack() {
        val s=customer()
        val plan=checkNotNull(s.archivePlan(now.year))
        val updated=plan.checkedComment(raw,plan.record)
        for(token in listOf("Ali | 093 | fee:8 | custom:keep","2026: skip","2027: paid1","bid:0123456789abcdef"))
            assertTrue(updated.contains(token))
        for(token in listOf("paid12","unpaid2","aram-part","2025:")) assertFalse(updated.contains(token))
        val hydrated=customer(updated,plan.record)
        assertEquals(s.info,hydrated.info)
        assertEquals(s.dues(now),hydrated.dues(now))
        assertEquals(5.0,hydrated.partial(2026,12)!!.remaining,0.0)
        assertNull(hydrated.archivePlan(now.year))
        assertFalse(hydrated.historyMissing)
        val edited=subscriberEditComment(updated,CommentCodec.parse(updated).copy(phone="099"))
        assertEquals(plan.record.ref,archiveRef(edited))
        assertTrue(edited.contains("2026: skip"))
        assertEquals("099",CommentCodec.parse(edited).phone)
        assertEquals(s.info.months,customer(edited,plan.record).info.months)
        val missing=customer(updated)
        assertTrue(missing.historyMissing)
        assertTrue(missing.dues(now).reminder.isEmpty())
    }

    @Test fun laterPaymentOverridesArchiveAndNextImportKeepsEveryYear() {
        val plan=checkNotNull(customer().archivePlan(now.year))
        val next=collectionComment(plan.cleaned,2026,12,null)
        val s=customer(next,plan.record)
        assertEquals(true,s.info.isPaid(2026,12))
        assertNull(s.partial(2026,12))
        assertEquals(true,s.info.isPaid(2025,12))
        val again=checkNotNull(s.archivePlan(2028))
        assertEquals("2025-12=P;2026-01=P;2026-02=U;2026-12=P;2027-01=P",again.record.history)
        assertEquals(s.info,customer(again.cleaned,again.record).info)
        val reversed=paymentComment(next,2026,12,false)
        assertNull(customer(reversed,plan.record).partial(2026,12))
    }

    @Test fun ambiguousOrStaleCommentsCannotBeCleaned() {
        val plan=checkNotNull(customer().archivePlan(now.year))
        assertTrue(runCatching { plan.checkedComment(raw+" | new",plan.record) }.isFailure)
        val other=BillingArchive(plan.record.subject,"2025-12=P")
        assertTrue(runCatching { plan.checkedComment(raw,other) }.isFailure)
        for(extra in listOf("2026: paid8","aram-part:2026-12=8/1","aram-part:2026-1=10/3","aram-part:bad","aram-arc:wrong"))
            assertTrue(runCatching { customer(raw+" | "+extra).archivePlan(now.year) }.isFailure)
        assertNull(customer("Ali | - | 2027: paid2").archivePlan(now.year))
        val full=checkNotNull(customer("n".repeat(226)+" | 2026: paid2").archivePlan(now.year))
        assertTrue(runCatching { full.checkedComment(full.source,full.record) }.isFailure)
    }

    @Test fun currentPartialAndNonBillingFieldsSurvive() {
        val current=collectionComment(raw,2027,2,PartialMonth(10.0,1.5))
        val plan=checkNotNull(customer(current).archivePlan(now.year))
        assertTrue(plan.cleaned.contains("aram-part:2027-2=10/1.5"))
        assertFalse(plan.record.history.contains("2027"))
        assertEquals(PartialMonth(10.0,1.5),customer(plan.cleaned,plan.record).partial(2027,2))
    }
}
