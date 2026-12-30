package com.ispmanager.app.data

internal data class CurrencyAmount(val amount:Double,val unit:String)
private val unitPattern=Regex("""[\p{L}\p{Sc}][\p{L}\p{Sc}. ]{0,15}""")
internal fun validUnit(text:String)=unitPattern.matches(text)
private val pricePattern=Regex("""([^0-9]*)([0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\.([0-9]{1,6}))?([^0-9]*)""")
internal fun parsePrice(text:String,defaultUnit:String="$"):CurrencyAmount? {
    val normalized=text.trim().map { c -> when(c) {
        '٬' -> ','
        '٫' -> '.'
        else -> c.digitToIntOrNull()?.digitToChar() ?: c
    }}.joinToString("")
    val (prefix,whole,fraction,suffix)=pricePattern.matchEntire(normalized)?.destructured ?: return null
    if(prefix.isNotBlank() && suffix.isNotBlank())return null
    val unit=(prefix+suffix).trim().ifEmpty { defaultUnit }
    if(!validUnit(unit) || unit in setOf("NaN","Infinity"))return null
    val raw=whole.replace(",","")+(if(fraction.isEmpty())"" else "."+fraction)
    val amount=raw.toBigDecimalOrNull() ?: return null
    if(!validBillingAmount(amount.toDouble()) || java.math.BigDecimal.valueOf(amount.toDouble()).compareTo(amount)!=0)return null
    return CurrencyAmount(amount.toDouble(),unit)
}
// Keep price numeric so previous releases can still read it.
internal fun profilePriceText(amount:Double,unit:String):String {
    require(validUnit(unit) && validBillingAmount(amount))
    return "price:"+java.math.BigDecimal.valueOf(amount).stripTrailingZeros().toPlainString()+
        (if(unit=="$")"" else " | aram-unit:"+unit)
}
internal fun profilePrice(comment:String):CurrencyAmount? {
    val fields=comment.split('|').map{it.trim()}
    val unit=fields.firstOrNull{it.startsWith("aram-unit:",true)}?.substringAfter(':')?.trim() ?: "$"
    val text=fields.firstOrNull{it.startsWith("price:",true)}?.substringAfter(':') ?: return null
    if(!validUnit(unit))return null
    return parsePrice(text,unit) ?: billingAmountOrNull(text)?.let{ CurrencyAmount(it,unit) }
}
internal fun priced(value:Double,unit:String):String {
    val number=java.math.BigDecimal.valueOf(value).setScale(6,java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
    return if(unit=="$")"$"+number else number+" "+unit
}
