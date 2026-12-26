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


// Change only the requested month. Keep all unrelated comment fields and historical years.
// Refuse an overflow rather than silently dropping another year's payment history.
internal fun paymentComment(raw:String,year:Int,month:Int,paid:Boolean):String {
    require(year in 1..9999 && month in 1..12)
    val yearText=year.toString().padStart(4,'0')
    val yearPattern=Regex("^\\s*"+yearText+"\\s*:\\s*(.*)$")
    val monthPattern=Regex("^(paid|unpaid)"+(if(month<10)"0?" else "")+month+"$",RegexOption.IGNORE_CASE)
    val parts=raw.split("|").toMutableList()
    val matching=parts.indices.filter{yearPattern.matches(parts[it].trim())}
    require(matching.size<=1){"Duplicate payment year; review subscriber comment"}
    val mark=(if(paid)"paid" else "unpaid")+month
    if(matching.isEmpty()){
        if(raw.isBlank())parts.clear()
        parts.add(" $yearText: $mark")
    } else {
        val idx=matching.single()
        val tokens=yearPattern.matchEntire(parts[idx].trim())!!.groupValues[1]
            .split(Regex("\\s+")).filter{it.isNotBlank()}
        val existing=tokens.filter{monthPattern.matches(it)}
        if(existing.size==1 && existing.single().equals(mark,true))return raw
        val retained=tokens.filterNot{monthPattern.matches(it)}+mark
        parts[idx]=" $yearText: "+retained.joinToString(" ")+(if(idx<parts.lastIndex)" " else "")
    }
    val result=parts.joinToString("|").trim()
    require(result.length<=250 || result.length<=raw.length){"Payment history exceeds comment capacity; review subscriber comment"}
    return result
}

internal fun cutoffLateDays(info:PayInfo,today:LocalDate):Int? {
    if(payStatus(info,today).kind!=PayKind.UNPAID)return null
    val due=info.day?.takeIf{it in 1..31}?.coerceAtMost(today.lengthOfMonth()) ?: return null
    return (today.dayOfMonth-due).takeIf{it>0}
}

internal fun validBillingAmount(value:Double?):Boolean = value==null || (value.isFinite() && value>=0.0)

internal fun checkedSubscriberComment(info:PayInfo):String {
    val encoded=CommentCodec.encode(info)
    val recovered=CommentCodec.parse(encoded)
    require(info.fee==null || recovered.currency==info.currency){"Currency would be lost"}
    require(info.months.all{(year,months)->months.all{(month,paid)->recovered.isPaid(year,month)==paid}}) {
        "Subscriber change would lose payment history; review comment capacity"
    }
    return encoded
}

internal fun billingAmountOrNull(value:String):Double? = value.trim().toDoubleOrNull()?.takeIf{validBillingAmount(it)}
internal fun validBillingInput(value:String):Boolean = value.isBlank() || billingAmountOrNull(value)!=null
