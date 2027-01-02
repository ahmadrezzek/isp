package com.ispmanager.app.data

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/** A single account setting. The unit and its rate always change together. */
internal data class Exchange(val unit: String, val rate: BigDecimal) {
    val encoded get() = unit + "|" + rate.toPlainString()
    fun local(usd: Double): BigDecimal = BigDecimal.valueOf(usd).multiply(rate)
        .setScale(6, RoundingMode.HALF_UP).stripTrailingZeros()

    companion object {
        fun parse(unit: String, input: String): Exchange? {
            val code = unit.trim()
            if (!validUnit(code) || code.uppercase() in setOf("$","USD","US$","¤","NAN","INFINITY")) return null
            val number = plainAmount(input) ?: return null
            if (number <= 0 || number >= 1_000_000_000) return null
            return Exchange(code, BigDecimal(CommentCodec.fmtFee(number)))
        }
        fun decode(text: String?): Exchange? {
            if (text.isNullOrBlank() || '|' !in text) return null
            return parse(text.substringBefore('|'), text.substringAfter('|'))?.takeIf { it.encoded == text }
        }
    }
}

internal fun plainAmount(text: String): Double? =
    if (text.any { !it.isDigit() && it !in ".,٬٫ " }) null else parsePrice(text)?.amount

internal fun usdPrice(text: String) = parsePrice(text)?.takeIf { it.unit == "$" }

internal fun decimalMoney(amount: BigDecimal, currency: String): String {
    val n = amount.stripTrailingZeros().toPlainString()
    return when (currency) { "$" -> "$" + n; "" -> n; else -> "$n $currency" }
}

internal fun Exchange?.display(amount: Double, currency: String = "$"): String {
    val original = priced(amount,currency)
    if (this == null || currency != "$") return original
    val converted = local(amount)
    if (amount > 0 && converted.signum() == 0) return original
    return original + "  ≈  " + decimalMoney(converted,unit)
}

internal fun Exchange?.cardDisplay(text: String): String {
    val price = parsePrice(text,"¤") ?: return text
    return if (price.unit == "$") display(price.amount) else text
}

/** Actual tender, its USD credit and the exchange setting at collection time. */
data class CollectionPart(val date: String, val received: Double, val unit: String, val credit: Double, val quote: String)
internal data class CollectionInput(val remaining: Double, val received: Double, val unit: String, val exchange: Exchange?)

internal fun CollectionInput.part(date: String): CollectionPart? {
    if (!validBillingAmount(received) || !validBillingAmount(remaining)) return null
    if (received == 0.0 && remaining != 0.0) return null
    val cash = BigDecimal.valueOf(received)
    val credit = if (unit == "$") received else {
        val fx = exchange?.takeIf { it.unit == unit } ?: return null
        val total = fx.local(remaining)
        if (cash > total || total.signum() <= 0) return null
        if (cash.compareTo(total) == 0) remaining else {
            val partial = cash.divide(fx.rate, 6, RoundingMode.DOWN).toDouble()
            if (partial <= 0.0 || partial >= remaining) return null
            partial
        }
    }
    if (credit > remaining || !validBillingAmount(credit)) return null
    return CollectionPart(date,received,unit,credit,exchange?.encoded.orEmpty())
}

internal fun balance(due: Double, credited: Double): Double =
    BigDecimal.valueOf(due).subtract(BigDecimal.valueOf(credited)).toPlainString().let { requireNotNull(billingAmountOrNull(it)) }

/** Only a partial month's USD balance goes in the router comment. Never put a cash history there. */
internal data class PartialMonth(val due: Double, val credited: Double) {
    val remaining get() = balance(due, credited)
}
private fun partialKey(year: Int, month: Int) = "aram-part:$year-$month="
internal fun partialMonth(raw: String, year: Int, month: Int): PartialMonth? {
    val key = partialKey(year, month)
    val fields = raw.split('|').map { it.trim() }.filter { it.startsWith(key) }
    if (fields.isEmpty()) return null
    require(fields.size == 1)
    val values = fields.single().removePrefix(key).split('/')
    require(values.size == 2)
    val due = requireNotNull(billingAmountOrNull(values[0]))
    val paid = requireNotNull(billingAmountOrNull(values[1]))
    require(paid > 0 && paid < due)
    return PartialMonth(due, paid)
}

internal fun Subscriber.partial(year: Int, month: Int) = runCatching {
    if (paymentBook != null) paymentBook.partial(year,month)
    else partialMonth(rawComment,year,month) ?: archivedComment?.let { partialMonth(it,year,month) }
}.getOrNull()

internal fun collectionComment(raw: String, year: Int, month: Int, partial: PartialMonth?): String {
    val key = partialKey(year,month)
    val clean = raw.split('|').filterNot { it.trim().startsWith(key) }.joinToString("|").trim()
    val marked = paymentComment(clean,year,month,partial == null)
    val result = if (partial == null) marked else marked + " | " + key +
        CommentCodec.fmtFee(partial.due) + "/" + CommentCodec.fmtFee(partial.credited)
    require(commentFits(result,raw)) { tr("Payment history exceeds comment capacity; review subscriber comment") }
    return result
}

internal fun dollarCollection(previous: SaleEntry?, key: String, username: String, due: Double,
    input: CollectionInput, date: String = LocalDate.now().toString()): SaleEntry {
    require(previous == null || (previous.id == key && previous.currency == "$" && previous.parts.isNotEmpty()))
    val remaining = balance(due,previous?.amount ?: 0.0)
    require(remaining == input.remaining) { "Payment balance changed" }
    val part = requireNotNull(input.part(date)) { "Invalid payment amount" }
    val amount = balance(due, balance(remaining,part.credit))
    return SaleEntry(key,date,SaleEntry.BROADBAND,amount,username,"$",previous?.parts.orEmpty() + part)
}

internal data class CashRow(val date: String, val kind: String, val amount: Double, val currency: String, val usd: Double?)
internal fun List<SaleEntry>.cashRows(): List<CashRow> = flatMap { sale ->
    if (sale.parts.isEmpty()) listOf(CashRow(sale.date,sale.kind,sale.amount,sale.currency,sale.amount.takeIf { sale.currency == "$" }))
    else sale.parts.map { CashRow(it.date,sale.kind,it.received,it.unit,it.credit) }
}

internal fun List<CashRow>.cashTotals() = groupBy { it.currency }.map { (unit,rows) ->
    decimalMoney(rows.sumOf { BigDecimal.valueOf(it.amount) },unit)
}.joinToString(" + ").ifBlank { "0" }

internal fun Subscriber.monthSale(entries: Map<String,SaleEntry>, year: Int, month: Int): SaleEntry? =
    runCatching { entries[broadbandKey(rawComment,username,year,month)] }.getOrNull()

/** Subscription balances use the original charge for open partials and settled months. */
internal data class MonthBalance(val collected: Double, val outstanding: Double)
internal fun Subscriber.monthBalance(ledger: Map<String,SaleEntry>, year: Int, month: Int): MonthBalance {
    val fee = info.net ?: 0.0
    if (info.isPaid(year,month) == true) {
        val record = monthSale(ledger,year,month)
        val paid = if (record == null) fee else record.amount.takeIf { record.currency == info.currency } ?: 0.0
        return MonthBalance(paid,0.0)
    }
    val open = partial(year,month)
    return when {
        open == null -> MonthBalance(0.0,fee)
        info.currency == "$" -> MonthBalance(open.credited,open.remaining)
        else -> MonthBalance(0.0,0.0) // Never relabel a USD installment after a plan change.
    }
}

internal fun Subscriber.openMonths(): List<Pair<Int,Int>> = info.months.flatMap { (year,months) ->
    months.filter { (month,paid) -> !paid && partial(year,month) != null }.keys.map { year to it }
}.sortedWith(compareBy({it.first},{it.second}))
