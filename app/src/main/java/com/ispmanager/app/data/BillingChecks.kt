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
    validateBillingHistory(raw)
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
        require(existing.size<=1){"Duplicate payment month; review subscriber comment"}
        if(existing.size==1 && existing.single().equals(mark,true))return raw
        val retained=tokens.filterNot{monthPattern.matches(it)}+mark
        parts[idx]=" $yearText: "+retained.joinToString(" ")+(if(idx<parts.lastIndex)" " else "")
    }
    val result=parts.joinToString("|").trim()
    require(commentFits(result,raw)){"Payment history exceeds comment capacity; review subscriber comment"}
    return result
}

internal fun cutoffLateDays(info:PayInfo,today:LocalDate):Int? {
    if(payStatus(info,today).kind!=PayKind.UNPAID)return null
    val due=info.day?.takeIf{it in 1..31}?.coerceAtMost(today.lengthOfMonth()) ?: return null
    return (today.dayOfMonth-due).takeIf{it>0}
}

internal fun commentFits(result:String,original:String=""):Boolean =
    result.toByteArray(Charsets.UTF_8).size<=250 ||
        result.toByteArray(Charsets.UTF_8).size<=original.toByteArray(Charsets.UTF_8).size

internal fun validBillingAmount(value:Double?):Boolean {
    if(value==null)return true
    if(!value.isFinite() || value<0.0)return false
    val decimal=BigDecimal.valueOf(value).stripTrailingZeros()
    return decimal.scale()<=6 && decimal.precision()-minOf(decimal.scale(),0)<=15
}

internal fun billingAmountOrNull(value:String):Double? {
    val decimal=value.trim().toBigDecimalOrNull() ?: return null
    val amount=decimal.toDouble()
    return amount.takeIf{validBillingAmount(it) && BigDecimal.valueOf(it).compareTo(decimal)==0}
}
internal fun validBillingInput(value:String):Boolean = value.isBlank() || billingAmountOrNull(value)!=null

private val yearField=Regex("^([0-9]{4})\\s*:\\s*(.*)$")
private val knownField=Regex("^(day|fee|currency|disc|sec|ap|mac|until|aram-from)\\s*:",RegexOption.IGNORE_CASE)
private val monthField=Regex("^(paid|unpaid)([0-9]{1,2})$",RegexOption.IGNORE_CASE)

/** Reject ambiguous billing records instead of trusting the last duplicate token. */
internal fun validateBillingHistory(raw:String) {
    billingIdentity(raw)
    val years=mutableSetOf<Int>()
    val keys=mutableSetOf<String>()
    for(part in raw.split('|').map{it.trim()}) {
        knownField.find(part)?.let { field ->
            require(keys.add(field.groupValues[1].lowercase())){"Duplicate subscriber field; review comment"}
            val value=part.substringAfter(':').trim()
            when(field.groupValues[1].lowercase()){
                "fee","disc"->require(billingAmountOrNull(value)!=null){"Invalid subscriber amount; review comment"}
                "currency"->require(validUnit(value)){"Invalid subscriber currency; review comment"}
                "day"->require(value.toIntOrNull()?.let{it in 1..31}==true){"Invalid due day; review comment"}
                "aram-from"->require(part.startsWith("aram-from:",true) &&
                    runCatching{YearMonth.parse(value).year in 1..9999}.getOrDefault(false)){"Invalid billing start"}
                "until"->require(runCatching{LocalDate.parse(value)}.isSuccess){"Invalid grace date; review comment"}
                else->Unit
            }
        }
        val y=yearField.matchEntire(part) ?: continue
        require(y.groupValues[1].toInt() in 1..9999 && years.add(y.groupValues[1].toInt())){"Duplicate or invalid payment year; review comment"}
        val months=mutableSetOf<Int>()
        for(token in y.groupValues[2].split(Regex("\\s+")).filter{it.isNotBlank()}) {
            val m=monthField.matchEntire(token) ?: continue
            val month=m.groupValues[2].toInt()
            require(month in 1..12 && months.add(month)){"Duplicate or invalid payment month; review comment"}
        }
    }
}

private fun validateInfo(info:PayInfo) {
    require(validBillingAmount(info.fee) && validBillingAmount(info.discount) && validUnit(info.currency)){"Invalid subscriber amount or currency"}
    require(info.day==null || info.day in 1..31){"Invalid due day"}
    require(listOf(info.name,info.phone,info.dishIp,info.dishMac).none{'|' in it || '\n' in it || '\r' in it}){"Invalid subscriber text"}
    require(info.months.all{(year,months)->year in 1..9999 && months.keys.all{it in 1..12}}){"Invalid payment history"}
}

private fun normalized(info:PayInfo)=info.copy(name=info.name.trim(),phone=info.phone.trim(),
    dishIp=info.dishIp.trim(),dishMac=CommentCodec.normalizeMac(info.dishMac),
    discount=info.discount?.takeIf{it>0},currency=if(info.fee==null)"$" else info.currency,
    months=info.months.filterValues{it.isNotEmpty()})

internal fun checkedSubscriberComment(info:PayInfo):String {
    validateInfo(info)
    // New subscribers use the existing two-year import contract. Changes to existing
    // accounts go through subscriberEditComment / paymentComment and keep every year.
    require(info.months.count { it.value.isNotEmpty() } <= 2) {
        "Subscriber change would lose data or payment history; review comment capacity"
    }
    val encoded=CommentCodec.encode(info)
    require(commentFits(encoded) && CommentCodec.parse(encoded)==normalized(info)) {
        "Subscriber change would lose data or payment history; review comment capacity"
    }
    return encoded
}

/** Update only owned fields; leave raw years, unknown tags and extra text untouched. */
internal fun subscriberEditComment(raw:String,info:PayInfo):String {
    validateBillingHistory(raw)
    validateInfo(info)
    val old=CommentCodec.parse(raw)
    require(info.months==old.months && info.billingFrom==old.billingFrom){"Payment history must be changed through billing"}
    // A year can still carry unrelated tokens after the last paid/unpaid marker
    // has been archived. Preserve that exact year key when checking the readback.
    val expected=normalized(info).copy(months=old.months)
    val header=CommentCodec.encode(expected.copy(months=emptyMap()))
    val remaining=mutableListOf<String>()
    var plain=0
    for(part in raw.split('|').map{it.trim()}.filter{it.isNotEmpty()}) {
        when {
            yearField.matches(part) || part.startsWith("bid:",true) || part.startsWith("aram-part:",true) || part.startsWith("aram-arc:",true)->remaining.add(part)
            knownField.containsMatchIn(part)->Unit
            plain++>=2->remaining.add(part)
        }
    }
    val updated=(listOf(header)+remaining).joinToString(" | ")
    require(commentFits(updated,raw) && CommentCodec.parse(updated)==expected){"Subscriber change would lose data or payment history; review comment capacity"}
    return updated
}

internal fun netBillingAmount(fee:Double?,discount:Double?):Double? =
    fee?.takeIf{validBillingAmount(it) && validBillingAmount(discount)}?.let{
        BigDecimal.valueOf(it).subtract(BigDecimal.valueOf(discount ?: 0.0)).max(BigDecimal.ZERO).toDouble()
    }


// Stable identity for app-created subscribers. Keep this as an opaque extra comment field.
private val billingIdentityField=Regex("^bid:([0-9a-f]{16})$")
internal fun billingIdentity(raw:String):String? {
    val tags=raw.split('|').map{it.trim()}.filter{it.startsWith("bid:",true)}
    require(tags.size<=1){"Duplicate subscriber billing identity"}
    return tags.singleOrNull()?.let{tag->
        billingIdentityField.matchEntire(tag)?.groupValues?.get(1) ?: error("Invalid subscriber billing identity")
    }
}
internal fun withBillingIdentity(raw:String,id:String=java.util.UUID.randomUUID().toString().replace("-","").take(16)):String {
    if(billingIdentity(raw)!=null)return raw
    require(billingIdentityField.matches("bid:"+id))
    val updated=raw.trim().let{if(it.isBlank())"- | -" else it}+" | bid:"+id
    require(commentFits(updated,raw)){"Not enough comment space for subscriber billing identity"}
    return updated
}
internal fun broadbandKey(raw:String,user:String,year:Int,month:Int):String =
    billingIdentity(raw)?.let{"bb2:$it:$year-$month"} ?: "bb:$user:$year-$month"
