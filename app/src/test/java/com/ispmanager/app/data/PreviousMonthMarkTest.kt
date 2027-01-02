package com.ispmanager.app.data

import java.time.LocalDate
import java.time.YearMonth
import org.junit.Assert.*
import org.junit.Test

class PreviousMonthMarkTest {
    private val now = LocalDate.of(2027, 1, 2)
    private val start = "Name | - | day:1 | note | 2027: paid1 | bid:0123456789abcdef"
    private fun sub(raw: String, archived: String? = null) =
        Subscriber("*1", "test", "home", false, raw, CommentCodec.parse(raw).withArchived(archived.orEmpty()),
            false, "", "", archivedComment = archived)

    @Test fun firstTapAddsOneDebtSecondSettlesWithoutCashAndThirdReopens() {
        val first = sub(start).previousMonthMark(2025, 4, now)
        assertTrue(first.afterComment.startsWith(start))
        assertTrue(first.afterComment.contains("2025: unpaid4"))
        assertEquals(listOf(YearMonth.of(2025, 4)), sub(first.afterComment).dues(now).past.map { it.period })
        val second = sub(first.afterComment).previousMonthMark(2025, 4, now)
        assertTrue(second.afterComment.contains("2025: paid4"))
        assertTrue(sub(second.afterComment).dues(now).past.isEmpty())
        val third = sub(second.afterComment).previousMonthMark(2025, 4, now)
        assertEquals(first.afterComment, third.afterComment)
        assertEquals(true, sub(second.afterComment).info.isPaid(2027, 1))
        val ledger = listOf(SaleEntry("bb:test:2027-1", now.toString(), SaleEntry.BROADBAND, 15.0, "test"))
        for (change in listOf(first, second, third)) {
            assertNull(change.beforeEntry)
            assertNull(change.afterEntry)
            assertEquals(ledger, restoreSale(ledger, change.key, change.afterEntry))
            assertEquals(change, decodePending(encodePending(change)))
            assertEquals(PaymentResolution.APPLIED, paymentResolution(change, change.afterComment))
        }
    }

    @Test fun inferredOverdueIsNotAnExplicitMark() {
        val s = sub("$start | 2026: paid10 paid12")
        assertNull(s.info.isPaid(2026, 11))
        assertEquals(1, s.dues(now).past.size)
        val change = s.previousMonthMark(2026, 11, now)
        assertEquals(false, sub(change.afterComment).info.isPaid(2026, 11))
        assertEquals(s.dues(now), sub(change.afterComment).dues(now))
    }

    @Test fun archivedDebtChangesOnlySelectedMonthAndKeepsReference() {
        val raw = "$start | aram-arc:" + "b".repeat(32)
        val old = "2026: paid11 unpaid12"
        val change = sub(raw, old).previousMonthMark(2026, 12, now)
        val updated = sub(change.afterComment, old)
        assertEquals(true, updated.info.isPaid(2026, 12))
        assertEquals(true, updated.info.isPaid(2026, 11))
        assertEquals("b".repeat(32), archiveRef(updated.rawComment))
        assertTrue(updated.rawComment.contains("note"))
    }

    @Test fun protectCurrentYearInstallmentsMissingArchiveAndAmbiguousMarks() {
        val partial = "2026: unpaid2 | aram-part:2026-2=10/4"
        val ref = "$start | aram-arc:" + "b".repeat(32)
        for (s in listOf(sub("$start | $partial"), sub(ref, partial), sub(ref),
            sub("$start | 2026: paid2 unpaid2"), sub("z".repeat(249)))) {
            assertTrue(runCatching { s.previousMonthMark(2026, 2, now) }.isFailure)
        }
        assertTrue(runCatching { sub(start).previousMonthMark(now.year, 2, now) }.isFailure)
        assertTrue(runCatching { sub(start).previousMonthMark(now.year + 1, 2, now) }.isFailure)
    }
}
