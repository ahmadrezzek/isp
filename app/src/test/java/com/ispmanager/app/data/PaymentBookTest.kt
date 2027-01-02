package com.ispmanager.app.data

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.time.LocalDate

class PaymentBookTest {
    private val now=LocalDate.of(2027,1,2)
    private val raw="Test | - | fee:10 | note | 2026: paid11 keep unpaid12 | 2027: paid1 | bid:1234567890abcdef"
    private fun sub(comment:String=raw)=Subscriber("*1","user","plan",false,comment,CommentCodec.parse(comment),false,"","")
    private fun read(book:PaymentBook,s:Subscriber)=requireNotNull(PaymentBook.read(
        JSONObject().put("subject",book.subject).put("revision",book.revision).put("book",book.wire()),s))

    @Test fun fullImportAndCleanKeepsEveryYearAndCashOffRouter() {
        val s=sub()
        val plan=requireNotNull(s.serverPlan(emptyMap()))
        assertEquals("2026-11=P;2026-12=U;2027-01=P",plan.record.history)
        val expected=plan.expectedBook(s)
        val second=sub(plan.cleaned)
        assertTrue(plan.cleaned.contains("2026: keep"))
        assertTrue(plan.cleaned.contains("note"))
        assertTrue(plan.cleaned.contains("bid:1234567890abcdef"))
        assertFalse(plan.cleaned.contains("paid"))
        assertFalse(plan.cleaned.contains("aram-arc"))
        assertEquals(s.info.months,read(expected,second).attach(second).info.months)
        assertEquals(plan.cleaned,plan.checkedComment(raw,expected.archive()))
        assertTrue(runCatching { plan.checkedComment(raw+" | edit",expected.archive()) }.isFailure)
        assertTrue(runCatching { expected.attach(sub(raw.replace("paid1 |","unpaid1 |"))) }.isFailure)
        assertNull(expected.attach(second).serverPlan(emptyMap()))
    }

    @Test fun partialPaymentMovesToSecondPhoneAndUndoPreservesRate() {
        val s=sub()
        val key=broadbandKey(raw,s.username,2026,12)
        val fx=Exchange.parse("SYP","144")
        val first=dollarCollection(null,key,s.username,10.0,CollectionInput(10.0,576.0,"SYP",fx),now.toString())
        val book=s.initialBook(emptyMap()).change(s.info,2026,12,true,PartialMonth(10.0,4.0),first,now).copy(revision=1)
        assertFalse(book.wire().toString().contains("user"))
        val loaded=read(book,s)
        val row=loaded.attach(s)
        assertEquals(raw,row.rawComment)
        assertEquals(6.0,row.dues(now).past.single().amount!!.toDouble(),0.0)
        val final=dollarCollection(loaded.receipts["2026-12"],key,s.username,10.0,CollectionInput(6.0,6.0,"$",null),now.toString())
        val next=loaded.change(row.info,2026,12,true,null,final,now).copy(revision=2)
        assertEquals(listOf("SYP|144",""),read(next,s).receipts.getValue("2026-12").parts.map{it.quote})
        assertTrue(next.attach(s).dues(now).past.isEmpty())
        val reverse=next.change(s.info,2026,12,false,null,null,now)
        assertEquals(setOf("2026-12"),read(reverse,s).removed)
        assertEquals(loaded,read(loaded,s))
        assertTrue(runCatching{read(book,sub(raw.replace("1234567890abcdef","abcdef1234567890")))}.isFailure)
    }

    @Test fun oldMarkNeverNeedsRouterCapacityOrAddsGapOrCash(){
        val s=sub("x".repeat(249))
        val before=s.initialBook(emptyMap())
        val first=before.change(s.info,2025,3,false,null,null,now).copy(revision=1)
        val row=read(first,s).attach(s)
        assertEquals(1,row.dues(now).past.size)
        assertEquals(false,row.info.isPaid(2025,3))
        assertEquals(s.rawComment,row.rawComment)
        val second=first.change(row.info,2025,3,true,null,null,now).copy(revision=2)
        assertTrue(second.attach(s).dues(now).past.isEmpty())
        assertTrue(second.receipts.isEmpty())
        assertTrue(runCatching { s.copy(billingUnavailable=true).initialBook(emptyMap()) }.isFailure)
    }

    @Test fun copiedReferenceCannotImportAnotherCustomersHistory(){
        val original=BillingArchive(paymentSubject(raw,"user"),"2026-01=P")
        assertTrue(original.belongsTo(raw,"renamed"))
        assertFalse(original.belongsTo(raw.replace("1234567890abcdef","abcdef1234567890"),"other"))
        val legacy=BillingArchive(paymentSubject("","user"),"2026-03=U")
        assertTrue(legacy.belongsTo(raw,"user"))
        assertFalse(legacy.belongsTo(raw,"other"))
    }

    @Test fun oldArchiveAndPartialSurviveVerifiedCleanup(){
        val old=BillingArchive(paymentSubject(raw,"user"),"2025-03=P;2025-04=15/5")
        val text=raw+" | aram-arc:"+old.ref+" | aram-part:2026-12=10/3 | aram-from:2026-11"
        val shadow=old.shadow(text)
        val row=sub(text).copy(archivedComment=shadow,info=CommentCodec.parse(text).withArchived(shadow))
        val plan=requireNotNull(row.serverPlan(emptyMap()))
        val fresh=sub(plan.cleaned)
        val result=read(plan.expectedBook(row),fresh).attach(fresh)
        assertEquals(row.dues(now),result.dues(now))
        assertFalse(plan.cleaned.contains("aram-"))
        assertFalse(plan.cleaned.contains("paid"))
        assertEquals(2,result.openMonths().size)
        assertTrue(runCatching {sub(raw+" | aram-part:broken").serverPlan(emptyMap())}.isFailure)
    }
}
