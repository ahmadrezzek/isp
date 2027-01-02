package com.ispmanager.app.data

import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth

/** The first recorded month starts recurring billing. An isolated older receipt must not
 * move this start backwards and invent subscriptions for every month in between. */
internal fun PayInfo.firstBillingMonth(current: YearMonth): YearMonth =
    billingFrom ?: months.flatMap { (year, entries) ->
        entries.keys.filter { year in 1..9999 && it in 1..12 }.map { YearMonth.of(year,it) }
    }.minOrNull()?.coerceAtMost(current) ?: current

internal fun anchorBackPayment(raw: String, year: Int, month: Int, today: LocalDate, info: PayInfo = CommentCodec.parse(raw)): String {
    if (info.billingFrom != null) return raw
    val start = info.firstBillingMonth(YearMonth.from(today))
    if (YearMonth.of(year,month) >= start) return raw
    return listOf(raw.trim(), "aram-from:$start").filter { it.isNotEmpty() }.joinToString(" | ")
}

/** Correct a historical marker without recording a receipt or deleting a cash entry.
 * An inferred overdue month is still unmarked until the first explicit tap. */
internal fun Subscriber.previousMonthMark(year: Int, month: Int, today: LocalDate): PendingPayment {
    require(year in 1 until today.year && month in 1..12 && !historyMissing)
    validateBillingHistory(rawComment)
    val original = CommentCodec.parse(rawComment).withArchived(archivedComment.orEmpty())
    require(original.months == info.months && original.billingFrom == info.billingFrom)
    require(partialMonth(rawComment, year, month) == null &&
        archivedComment?.let { partialMonth(it, year, month) } == null)
    val markPaid = original.isPaid(year, month) == false
    val anchored = anchorBackPayment(rawComment, year, month, today, original)
    val updated = paymentComment(anchored, year, month, markPaid)
    require(commentFits(updated, rawComment)) {
        tr("Payment history exceeds comment capacity; review subscriber comment")
    }
    val after = CommentCodec.parse(updated).withArchived(archivedComment.orEmpty())
    require(after.months == original.withMonth(year, month, markPaid).months)
    return PendingPayment(id, username, broadbandKey(rawComment, username, year, month),
        rawComment, updated, beforeEntry = null, afterEntry = null)
}

internal data class Charge(val period: YearMonth, val amount: BigDecimal?, val currency: String)
internal data class Dues(
    val past: List<Charge>,
    val current: Charge?,
    val dueNow: Boolean,
    val late: Boolean,
    val grace: Boolean
) {
    val outstanding get() = if (current == null) past else past + current
    val due get() = if (dueNow) outstanding else past
    val reminder get() = if (grace) emptyList() else if (late) due else past
}

/** The router marks are the source of truth. No rollover writes, duplicate ledger
 * entries or compounded balances. Keep USD partials independent of later plan changes. */
internal fun Subscriber.dues(today: LocalDate): Dues {
    if(historyMissing) return Dues(emptyList(),null,false,false,false)
    val now = YearMonth.from(today)
    fun charge(period: YearMonth): Charge {
        val part = if (paymentBook != null || rawComment.contains("aram-part:") || archivedComment?.contains("aram-part:")==true) partial(period.year,period.monthValue) else null
        return Charge(period, (part?.remaining ?: info.net)?.let { BigDecimal.valueOf(it) },
            if (part != null) "$" else info.currency)
    }
    val past = unpaidMonths(info,today).mapNotNull { (y,m) ->
        if (y == now.year && m == now.monthValue) null
        else if (disabled && info.isPaid(y,m) == null) null
        else charge(YearMonth.of(y,m))
    }
    val current = if (info.isPaid(now.year,now.monthValue) == true ||
        (disabled && info.isPaid(now.year,now.monthValue) == null)) null else charge(now)
    val grace = info.until?.let { it >= today } == true
    val dueDay = (info.day ?: 1).coerceIn(1,today.lengthOfMonth())
    return Dues(past,current,!grace && today.dayOfMonth >= dueDay,payStatus(info,today).kind == PayKind.UNPAID,grace)
}

internal fun List<Charge>.balances(): Map<String,BigDecimal> =
    groupBy { it.currency }.toSortedMap().mapValues { (_,charges) ->
        charges.sumOf { it.amount ?: BigDecimal.ZERO }
    }

internal fun List<Charge>.balanceText(fx: Exchange? = null, unknown: String = "—"): String {
    val values = balances().mapNotNull { (currency,total) ->
        if (total.signum()==0 && none { it.currency==currency && it.amount!=null }) null
        else if (fx != null && currency=="$" && total.signum()>0)
            decimalMoney(total,currency) + " ≈ " + decimalMoney(fx.local(total.toDouble()),fx.unit)
        else decimalMoney(total,currency)
    }
    return (values + listOfNotNull(unknown.takeIf { any { row -> row.amount == null } }))
        .joinToString(" + ").ifEmpty { "0" }
}

/** Group by actual tender date. A January collection on a December invoice
 * closes that invoice, but cash belongs to January. Do not revalue older payments. */
internal data class AnnualCash(val year: Int, val rows: List<CashRow>) {
    val byMonth = rows.groupBy { it.date.substring(5,7).toInt() }.toSortedMap()
    val usd = rows.mapNotNull { it.usd }.sumOf { BigDecimal.valueOf(it) }
    val withoutRate = rows.count { it.usd == null }
}
internal fun List<CashRow>.annualCash(year: Int) =
    AnnualCash(year,filter { it.date.substringBefore('-').toInt() == year })
