package com.ispmanager.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ArchiveBatchTest {
    private val source = "Name | 099 | 2026: paid1 unpaid2 | aram-part:2026-2=10/4 | 2027: paid1 | note"
    private fun subscriber(n: Int, raw: String = source, old: BillingArchive? = null): Subscriber {
        val shadow = old?.shadow(raw)
        return Subscriber("*$n", "user$n", "home", false, raw, CommentCodec.parse(raw).withArchived(shadow.orEmpty()),
            false, "", "", archivedComment = shadow)
    }
    private fun preview(n: Int) = previewArchive((1..n).map { subscriber(it) }, null, 2027, null)

    private class FakeIO : ArchiveBatchIO {
        val server = mutableMapOf<String, BillingArchive>()
        val backups = mutableListOf<String>()
        val writes = mutableMapOf<String, String>()
        val reads = mutableListOf<Int>()
        var missing: String? = null
        var stale: String? = null
        var rejected: String? = null
        var lost: String? = null
        var failBackup = false
        var failRead = false
        var cancel = false
        override suspend fun checkLive(s: Subscriber) {
            if (cancel) throw CancellationException()
            check(stale != s.id)
        }
        override suspend fun save(record: BillingArchive) {
            if (record.ref == rejected) throw ServerException("Rejected", 400)
            server[record.ref] = record
        }
        override suspend fun readBack(records: List<BillingArchive>): Map<String, BillingArchive> {
            check(!failRead)
            reads += records.size
            return server.filterKeys { it != missing && it in records.map { r -> r.ref } }
        }
        override suspend fun backup(plan: ArchivePlan) {
            check(!failBackup)
            backups += plan.source
        }
        override suspend fun writeAndConfirm(s: Subscriber, comment: String) {
            assertTrue(s.rawComment in backups)
            assertNotNull(server[requireNotNull(archiveRef(comment))])
            assertNull(writes.put(s.id, comment))
            if (lost == s.id) throw RouterUnreachable("Lost response")
        }
    }

    private suspend fun pass(batch: ArchiveBatch, io: FakeIO, clean: Boolean = false,
                             stop: () -> Boolean = { false }): ArchiveBatch {
        val rows = batch.rows.toMutableList()
        val completed = runArchivePass(batch, clean, io, stop) { index, status ->
            rows[index] = rows[index].copy(status = status)
        }
        return batch.copy(rows = rows, stopped = !completed)
    }

    @Test fun selectionDoesNotHideDuplicateBillingIdsOrArchivedAndPendingRows() {
        val old = checkNotNull(subscriber(1).archivePlan(2027))
        val duplicated = "$source | bid:0123456789abcdef"
        val list = listOf(subscriber(1,old.cleaned,old.record), subscriber(2,"n | - | 2027: paid2"),
            subscriber(3), subscriber(4, "$source | 2026: paid3"), subscriber(5, old.cleaned),
            subscriber(6,duplicated), subscriber(7,duplicated), subscriber(8))
        val batch = previewArchive(list, list.map { it.id }.toSet() - "*7", 2027, "*3")
        assertEquals(listOf(ArchiveStatus.Linked, ArchiveStatus.NoHistory, ArchiveStatus.Pending, ArchiveStatus.Review,
            ArchiveStatus.Review, ArchiveStatus.Review, ArchiveStatus.Ready), batch.rows.map { it.status })
        assertEquals("*8", batch.rows.single { it.plan != null }.subscriber.id)
    }

    @Test fun importIsReadOnlyOnRouterAndRepeatDoesNotDuplicate() = runBlocking {
        val io = FakeIO()
        val batch = preview(53)
        val imported = pass(batch,io)
        assertEquals(listOf(25,25,3),io.reads)
        assertEquals(53,imported.count(ArchiveStatus.Verified))
        pass(batch,io)
        assertEquals(53,io.server.size)
        assertTrue(io.writes.isEmpty() && io.backups.isEmpty())
        assertTrue(io.server.values.all { it.history == "2026-01=P;2026-02=10/4" })
    }

    @Test fun cleanRequiresPreviousVerificationAndChecksAgainBeforeEachWrite() = runBlocking {
        val io = FakeIO()
        val batch = preview(4)
        pass(batch,io,true)
        assertTrue(io.reads.isEmpty() && io.writes.isEmpty())
        val imported = pass(batch,io)
        io.missing = imported.rows[0].plan!!.record.ref
        io.stale = "*2"
        val result = pass(imported,io,true)
        assertEquals(listOf(ArchiveStatus.Failed, ArchiveStatus.Changed, ArchiveStatus.Cleaned, ArchiveStatus.Cleaned),
            result.rows.map { it.status })
        assertEquals(setOf("*3","*4"),io.writes.keys)
        assertEquals(listOf(4,4),io.reads)
        val comment = io.writes.getValue("*3")
        assertTrue(comment.contains("2027: paid1 | note"))
        assertFalse(comment.contains("2026:"))
        val restored = subscriber(3,comment,io.server.getValue(requireNotNull(archiveRef(comment))))
        assertEquals(subscriber(3).info.months,restored.info.months)
        assertEquals(6.0,restored.partial(2026,2)!!.remaining,0.0)
    }

    @Test fun badRecordsAndOverflowNeverReachTheRouter() = runBlocking {
        val io = FakeIO()
        val batch = previewArchive(listOf(subscriber(1), subscriber(2), subscriber(3),
            subscriber(4,"n".repeat(226)+" | 2026: paid2"), subscriber(5)), null, 2027, null)
        io.stale = "*1"
        io.rejected = batch.rows[1].plan!!.record.ref
        io.missing = batch.rows[2].plan!!.record.ref
        val imported = pass(batch,io)
        assertEquals(listOf(ArchiveStatus.Changed, ArchiveStatus.Failed, ArchiveStatus.Failed, ArchiveStatus.NoRoom,
            ArchiveStatus.Verified), imported.rows.map { it.status })
        pass(imported,io,true)
        assertEquals(setOf("*5"),io.writes.keys)
    }

    @Test fun lostWriteStopsWithoutRetryOrTouchingLaterRows() = runBlocking {
        val io = FakeIO()
        val imported = pass(preview(3),io)
        io.lost = "*2"
        val result = pass(imported,io,true)
        assertTrue(result.stopped)
        assertEquals(listOf(ArchiveStatus.Cleaned,ArchiveStatus.Unconfirmed,ArchiveStatus.Verified),
            result.rows.map { it.status })
        assertEquals(setOf("*1","*2"),io.writes.keys)
    }

    @Test fun backupOrVerificationFailureAndManualStopPreventWrites() = runBlocking {
        val io = FakeIO()
        val imported = pass(preview(2),io)
        io.failRead = true
        assertTrue(pass(imported,io,true).stopped)
        io.failRead = false
        io.failBackup = true
        assertTrue(pass(imported,io,true).stopped)
        io.failBackup = false
        assertTrue(pass(imported,io,true) { io.backups.isNotEmpty() }.stopped)
        assertTrue(io.writes.isEmpty())
    }

    @Test fun cancellationIsNotReportedAsSuccess() = runBlocking {
        val io = FakeIO()
        io.cancel = true
        assertTrue(runCatching { pass(preview(1),io) }.exceptionOrNull() is CancellationException)
        assertTrue(io.writes.isEmpty() && io.server.isEmpty())
    }
}
