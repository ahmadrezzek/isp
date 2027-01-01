package com.ispmanager.app.data

import java.util.TreeMap

/**
 * Format stored in the PPP secret comment:
 *
 *   Ahmed Ali | 0933123456 | day:15 | fee:15 | sec:2 | ap:10.10.1.5 | 2025: paid1 paid2 | 2026: paid1 unpaid2
 *
 * The first two parts are name and phone ("-" when empty). The caller checks the UTF-8 byte limit before writing.
 */
object CommentCodec {
    private val yearRe = Regex("^(\\d{4})\\s*:\\s*(.*)$")
    private val kvRe = Regex("^(day|fee|currency|disc|sec|ap|mac|until)\\s*:\\s*(.*)$", RegexOption.IGNORE_CASE)
    private val monthRe = Regex("^(paid|unpaid)(\\d{1,2})$", RegexOption.IGNORE_CASE)

    fun fmtFee(d: Double): String =
        if(d.isFinite())java.math.BigDecimal.valueOf(d).stripTrailingZeros().toPlainString() else d.toString()

    fun parse(comment: String): PayInfo {
        var name = ""
        var phone = ""
        var day: Int? = null
        var currency="$"
        var fee: Double? = null
        var discount: Double? = null
        var sector: Int? = null
        var ap = ""
        var mac = ""
        var from: java.time.YearMonth? = null
        var until: java.time.LocalDate? = null
        val months = TreeMap<Int, Map<Int, Boolean>>()
        var plainIndex = 0

        for (raw in comment.split("|")) {
            val part = raw.trim()
            if (part.isEmpty() || part.startsWith("bid:",true) || part.startsWith("aram-part:",true) || part.startsWith("aram-arc:",true)) continue

            if (part.startsWith("aram-from:",true)) {
                from = runCatching { java.time.YearMonth.parse(part.substringAfter(':').trim()) }.getOrNull()
                continue
            }
            val y = yearRe.matchEntire(part)
            if (y != null) {
                val year=y.groupValues[1].toInt()
                if(year in 1..9999)months[year] = parseMonths(y.groupValues[2])
                continue
            }
            val kv = kvRe.matchEntire(part)
            if (kv != null) {
                val value = kv.groupValues[2].trim()
                when (kv.groupValues[1].lowercase()) {
                    "day" -> day = value.toIntOrNull()
                    "currency" -> if(validUnit(value))currency=value
                    "fee" -> fee = billingAmountOrNull(value)
                    "disc" -> discount = billingAmountOrNull(value)
                    "sec" -> sector = value.toIntOrNull()
                    "ap" -> ap = value
                    "mac" -> mac = normalizeMac(value)
                    "until" -> until = try { java.time.LocalDate.parse(value) } catch (e: Exception) { null }
                }
                continue
            }
            when (plainIndex) {
                0 -> name = if (part == "-") "" else part
                1 -> phone = if (part == "-") "" else part
            }
            plainIndex++
        }
        return PayInfo(name, phone, day, fee, sector, ap, months.toMap(), until, mac, discount,currency,from)
    }

    private fun parseMonths(s: String): Map<Int, Boolean> {
        val out = TreeMap<Int, Boolean>()
        for (token in s.trim().split(Regex("\\s+"))) {
            val m = monthRe.matchEntire(token) ?: continue
            val month = m.groupValues[2].toInt()
            if (month in 1..12) out[month] = m.groupValues[1].lowercase() == "paid"
        }
        return out
    }

    /** "aa-bb-cc-dd-ee-ff" or "AABB.CCDD.EEFF" to "AA:BB:CC:DD:EE:FF". Anything that is not 12 hex digits is returned trimmed. */
    fun normalizeMac(raw: String): String {
        val hex = raw.filter { it.isLetterOrDigit() }.uppercase()
        return if (hex.length == 12 && hex.all { it in "0123456789ABCDEF" }) hex.chunked(2).joinToString(":") else raw.trim().uppercase()
    }

    private fun clean(s: String): String {
        val c = s.replace("|", "/").trim()
        return if (c.isEmpty()) "-" else c
    }

    fun encode(i: PayInfo): String {
        val years = i.months.filterValues { it.isNotEmpty() }.keys.sorted()

        fun build(ys: List<Int>): String {
            val parts = mutableListOf<String>()
            parts += clean(i.name)
            parts += clean(i.phone)
            i.day?.let { parts += "day:$it" }
            if(i.fee!=null && i.currency!="$")parts += "currency:"+i.currency
            i.fee?.let { parts += "fee:${fmtFee(it)}" }
            i.discount?.takeIf { it > 0 }?.let { parts += "disc:${fmtFee(it)}" }
            i.sector?.let { parts += "sec:$it" }
            if (i.dishIp.isNotBlank()) parts += "ap:${i.dishIp.replace("|", "").trim()}"
            if (i.dishMac.isNotBlank()) parts += "mac:${normalizeMac(i.dishMac)}"
            i.until?.let { parts += "until:$it" }
            i.billingFrom?.let { parts += "aram-from:$it" }
            for (y in ys) {
                val monthsText = i.months[y].orEmpty().toSortedMap().entries
                    .joinToString(" ") { (month, paid) -> (if (paid) "paid" else "unpaid") + month }
                parts += "$y: $monthsText"
            }
            return parts.joinToString(" | ")
        }

        return build(years)
    }
}

/**
 * Sector comment stored on the Netwatch entry:
 *
 *   Sector 6 | AP Hills | North tower | 5GHz | br:Ubiquiti | az:90 | max:40
 */
object SectorCodec {
    private val numRe = Regex("^Sector\\s+(\\d+)$", RegexOption.IGNORE_CASE)
    private val kvRe = Regex("^(az|max|br)\\s*:\\s*(.*)$", RegexOption.IGNORE_CASE)
    private val bandRe = Regex("^\\d+(\\.\\d+)?\\s*GHz$", RegexOption.IGNORE_CASE)

    fun isSector(comment: String) = comment.trim().startsWith("Sector ", ignoreCase = true)

    fun parse(
        id: String, host: String, comment: String,
        interval: String, status: String, since: String
    ): Sector? {
        val parts = comment.split("|").map { it.trim() }.filter { it.isNotEmpty() }
        val first = parts.firstOrNull() ?: return null
        val num = numRe.matchEntire(first)?.groupValues?.get(1)?.toIntOrNull() ?: return null

        var band = ""
        var brand = ""
        var az: Int? = null
        var max = 40
        val plain = mutableListOf<String>()
        for (part in parts.drop(1)) {
            val kv = kvRe.matchEntire(part)
            when {
                kv != null -> {
                    val v = kv.groupValues[2].trim()
                    when (kv.groupValues[1].lowercase()) {
                        "az" -> az = v.toIntOrNull()
                        "max" -> max = v.toIntOrNull() ?: 40
                        "br" -> brand = v
                    }
                }
                bandRe.matches(part) -> band = part.replace(" ", "")
                else -> plain += part
            }
        }
        return Sector(
            id = id, host = host, num = num,
            name = plain.getOrElse(0) { "" },
            location = plain.getOrElse(1) { "" },
            band = band, brand = brand, azimuth = az, max = max,
            interval = interval, status = status, since = since,
            rawComment = comment
        )
    }

    private fun clean(s: String) = s.replace("|", "/").trim()

    fun encode(num: Int, name: String, location: String, band: String, brand: String, az: Int?, max: Int): String {
        val parts = mutableListOf("Sector $num")
        parts += clean(name).ifEmpty { "-" }
        parts += clean(location).ifEmpty { "-" }
        if (band.isNotBlank()) parts += clean(band).replace(" ", "")
        if (brand.isNotBlank()) parts += "br:${clean(brand)}"
        az?.let { parts += "az:$it" }
        parts += "max:$max"
        return parts.joinToString(" | ")
    }
}
