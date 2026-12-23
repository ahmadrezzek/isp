package com.ispmanager.app.data

import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale
import java.math.BigDecimal
import java.math.RoundingMode

internal fun billingMoney(value:Double):String {
    val amount=BigDecimal.valueOf(value).setScale(2,RoundingMode.HALF_UP)
    return "$"+String.format(Locale.US,if(amount.stripTrailingZeros().scale()<=0)"%,.0f" else "%,.2f",amount)
}

internal fun closedReportDates(today:LocalDate)=today.minusDays(1) to YearMonth.from(today).minusMonths(1)

internal data class BillingTarget(val id:String,val user:String,val comment:String,val info:PayInfo)
internal fun Subscriber.billingTarget()=BillingTarget(id,username,rawComment,info)

internal fun sameCutoff(router:String?,active:String?,shown:List<BillingTarget>,current:List<BillingTarget>) =
    router!=null && router==active && shown.isNotEmpty() && shown==current

internal data class PaymentRow(val user:String, val profile:String, val comment:String)

internal fun paymentMatches(s:Subscriber, row:PaymentRow?, price:Double?):Boolean {
    if (s.id.isBlank() || s.username.isBlank() ||
        row != PaymentRow(s.username,s.profile,s.rawComment)) return false
    val raw = CommentCodec.parse(s.rawComment)
    val effective = raw.copy(fee=price ?: raw.fee)
    return effective == s.info && listOfNotNull(effective.fee,effective.discount).all { it.isFinite() && it >= 0 }
}

internal fun paymentChanges(info:PayInfo, year:Int, month:Int, paid:Boolean) =
    info.isPaid(year,month) != paid

internal fun Iterable<Subscriber>.netTotal():Double =
    sumOf { BigDecimal.valueOf(it.info.net ?: 0.0) }.toDouble()

internal fun Iterable<SaleEntry>.paymentTotal():Double =
    filter { it.kind==SaleEntry.BROADBAND }.sumOf { BigDecimal.valueOf(it.amount) }.toDouble()
