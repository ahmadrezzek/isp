package com.ispmanager.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class ArchiveStatus {
    Ready, NoHistory, Linked, Pending, Review, Changed, Failed,
    Verified, NoRoom, Cleaned, Unconfirmed
}

internal data class ArchiveRow(val subscriber: Subscriber, val status: ArchiveStatus, val plan: ArchivePlan? = null)

internal data class ArchiveBatch(
    val year: Int,
    val rows: List<ArchiveRow>,
    val running: Boolean = false,
    val cleaning: Boolean = false,
    val processed: Int = 0,
    val total: Int = 0,
    val stopped: Boolean = false
) {
    val counts = rows.groupingBy { it.status }.eachCount()
    fun count(status: ArchiveStatus) = counts[status] ?: 0
}

/** A selection narrows the work, but duplicate billing identities anywhere on the router still matter. */
internal fun previewArchive(
    all: List<Subscriber>, selected: Set<String>?, year: Int, pendingId: String?, ledger: Map<String,SaleEntry>? = null
): ArchiveBatch {
    val identities = all.associate { it.id to runCatching { billingIdentity(it.rawComment) }.getOrNull() }
    val duplicates = identities.values.filterNotNull().groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    val rows = all.filter { selected == null || it.id in selected }.map { s ->
        when {
            s.id == pendingId -> ArchiveRow(s, ArchiveStatus.Pending)
            s.historyMissing || identities[s.id]?.let { it in duplicates } == true -> ArchiveRow(s, ArchiveStatus.Review)
            else -> try {
                val plan = if(ledger==null)s.archivePlan(year) else s.serverPlan(ledger)
                when {
                    plan != null -> ArchiveRow(s, ArchiveStatus.Ready, plan)
                    s.archivedComment != null || s.paymentBook != null -> ArchiveRow(s, ArchiveStatus.Linked)
                    else -> ArchiveRow(s, ArchiveStatus.NoHistory)
                }
            } catch (_: IllegalArgumentException) { ArchiveRow(s, ArchiveStatus.Review) }
              catch (_: IllegalStateException) { ArchiveRow(s, ArchiveStatus.Review) }
              catch (_: java.time.DateTimeException) { ArchiveRow(s, ArchiveStatus.Review) }
        }
    }
    require(rows.isNotEmpty() && rows.map { it.subscriber.id }.distinct().size == rows.size)
    return ArchiveBatch(year, rows)
}

/** The IO implementation binds both passes to the previewed account, router and year. */
internal interface ArchiveBatchIO {
    suspend fun checkLive(s: Subscriber)
    suspend fun save(record: BillingArchive)
    suspend fun readBack(records: List<BillingArchive>): Map<String, BillingArchive>
    suspend fun backup(plan: ArchivePlan)
    suspend fun writeAndConfirm(s: Subscriber, comment: String)
}

private fun Exception.interruptsArchive() = this is RouterUnreachable ||
    this is ServerException && (code == 0 || code in setOf(401, 403, 409, 429) || code >= 500) ||
    this is RouterException && code in setOf(401, 403, 429)

/** The import phase has no router writes. Only entries verified in this preview can enter cleanup.
 * A stopped pass can be resumed from a new preview because the server stores immutable records. */
internal suspend fun runArchivePass(
    batch: ArchiveBatch, clean: Boolean, io: ArchiveBatchIO,
    stop: () -> Boolean, report: (Int, ArchiveStatus) -> Unit
): Boolean {
    val eligible = if (clean) ArchiveStatus.Verified else ArchiveStatus.Ready
    val indices = batch.rows.indices.filter { batch.rows[it].status == eligible }
    suspend fun stopping(): Boolean {
        currentCoroutineContext().ensureActive()
        return stop()
    }
    for (group in indices.chunked(25)) {
        val saved = mutableListOf<Int>()
        for (index in group) {
            if (stopping()) return false
            val row = batch.rows[index]
            if (!clean) {
                try {
                    io.checkLive(row.subscriber)
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) {
                    report(index, ArchiveStatus.Changed)
                    if (e.interruptsArchive()) return false
                    continue
                }
                if (stopping()) return false
                try {
                    io.save(requireNotNull(row.plan).record)
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) {
                    report(index, ArchiveStatus.Failed)
                    if (e.interruptsArchive()) return false
                    continue
                }
            }
            saved += index
        }
        if (saved.isEmpty()) continue
        if (stopping()) return false
        // Fetch fresh server records even when the phone already has a cached copy.
        val remote = try {
            io.readBack(saved.map { requireNotNull(batch.rows[it].plan).record })
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) {
            saved.forEach { report(it, ArchiveStatus.Failed) }
            return false
        }
        for (index in saved) {
            if (stopping()) return false
            val row = batch.rows[index]
            val plan = requireNotNull(row.plan)
            val record = remote[plan.record.ref]
            if (record == null || record != plan.record) {
                report(index, ArchiveStatus.Failed)
                continue
            }
            if (!commentFits(plan.cleaned, plan.source)) {
                report(index, ArchiveStatus.NoRoom)
                continue
            }
            if (!clean) {
                report(index, ArchiveStatus.Verified)
                continue
            }
            val comment = plan.checkedComment(row.subscriber.rawComment, record)
            try {
                io.backup(plan)
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) {
                report(index, ArchiveStatus.Failed)
                return false
            }
            try {
                io.checkLive(row.subscriber)
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) {
                report(index, ArchiveStatus.Changed)
                if (e.interruptsArchive()) return false
                continue
            }
            if (stopping()) return false
            // No retry after a lost PATCH response. Stop and reconcile with a fresh router read.
            try {
                io.writeAndConfirm(row.subscriber, comment)
            } catch (e: CancellationException) {
                report(index, ArchiveStatus.Unconfirmed)
                throw e
            } catch (_: Exception) {
                report(index, ArchiveStatus.Unconfirmed)
                return false
            }
            report(index, ArchiveStatus.Cleaned)
        }
    }
    return true
}
