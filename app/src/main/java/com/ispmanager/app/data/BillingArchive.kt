package com.ispmanager.app.data

import java.security.MessageDigest
import java.time.YearMonth
import java.util.Locale

private const val ARCHIVE = "aram-arc:"
private val refPattern = Regex("[0-9a-f]{32}")
private val yearLine = Regex("""^(\s*)([0-9]{4})\s*:\s*(.*)$""")
private val paymentWord = Regex("""(?i)(?:unpaid|paid)[0-9]{1,2}""")
private val partialLine = Regex("""aram-part:([0-9]{4})-([1-9]|1[0-2])=.+""")

internal fun archiveDigest(text:String):String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .take(16).joinToString("") { "%02x".format(Locale.ROOT,it) }

internal fun archiveRef(raw:String):String? {
    val tags = raw.split('|').map { it.trim() }.filter { it.startsWith(ARCHIVE,true) }
    require(tags.size <= 1)
    return tags.firstOrNull()?.removePrefix(ARCHIVE)?.also { require(refPattern.matches(it)) }
}

/** Immutable, minimal monthly status snapshot. No usernames, free text or invented cash dates. */
internal data class BillingArchive(val subject:String, val history:String) {
    val ref = archiveDigest(subject + "\n" + history)
    val entries: Map<YearMonth,String>
    init {
        require(refPattern.matches(subject) && history.length in 1..65536)
        val parsed = sortedMapOf<YearMonth,String>()
        for (field in history.split(';')) {
            val month = YearMonth.parse(field.substringBefore('='))
            val value = field.substringAfter('=')
            require(month.year in 1..9999 && parsed.put(month,value)==null)
            if (value!="P" && value!="U") {
                require(value.matches(Regex("""[0-9]{1,15}(?:\.[0-9]{1,6})?/[0-9]{1,15}(?:\.[0-9]{1,6})?""")))
                val due = requireNotNull(billingAmountOrNull(value.substringBefore('/')))
                val paid = requireNotNull(billingAmountOrNull(value.substringAfter('/')))
                require(paid>0 && paid<due)
            }
        }
        require(history==parsed.entries.joinToString(";") { (m,v)->"$m=$v" })
        entries = parsed
    }
    // Some old imports predate the subscriber id. A later receipt may have added one.
    internal fun belongsTo(raw:String,user:String):Boolean =
        subject==paymentSubject(raw,user) || subject==archiveDigest("user:$user")

    /** Local router marks always override an earlier archived version of that month. */
    fun shadow(raw:String):String {
        val live = CommentCodec.parse(raw)
        val rows=entries.filterKeys { live.isPaid(it.year,it.monthValue)==null }
        val fields=rows.entries.groupBy { it.key.year }.map { (year,months)->
            "%04d: ".format(Locale.ROOT,year)+months.joinToString(" ") { (m,v)->
                (if(v=="P") "paid" else "unpaid")+m.monthValue
            }
        }
        val parts=rows.filterValues { '/' in it }.map { (m,v)->"aram-part:"+m.year+"-"+m.monthValue+"="+v }
        return (fields+parts).joinToString(" | ")
    }
}

internal fun PayInfo.withArchived(shadow:String):PayInfo {
    if(shadow.isEmpty()) return this
    val old = CommentCodec.parse(shadow).months
    val merged = old.toMutableMap()
    for ((year,rows) in months) merged[year] = old[year].orEmpty()+rows
    return copy(months=merged)
}

internal data class ArchivePlan(val source:String, val record:BillingArchive, val cleaned:String,val book:PaymentBook?=null) {
    fun checkedComment(live:String, fetched:BillingArchive):String {
        require(live == source && fetched == record && (if(book==null) archiveRef(cleaned)==record.ref else book.archive()==record && legacyStamp(cleaned)==legacyStamp("")))
        require(commentFits(cleaned,source)) { tr("Payment history exceeds comment capacity; review subscriber comment") }
        return cleaned
    }
}

internal fun Subscriber.archivePlan(currentYear:Int):ArchivePlan? {
    val original = rawComment
    validateBillingHistory(original)
    val previous = archiveRef(original)
    require(!historyMissing)
    val marks = CommentCodec.parse(original)
    val remove = marks.months.filterKeys { it < currentYear }.values.sumOf { it.size }
    if (remove==0) return null
    val kept = mutableListOf<String>()
    val seenParts = mutableSetOf<YearMonth>()
    for (field in original.split('|')) {
        val value=field.trim()
        if (value.startsWith(ARCHIVE,true)) continue
        if (value.startsWith("aram-part:",true)) {
            val tag = requireNotNull(partialLine.matchEntire(value))
            val m=YearMonth.of(tag.groupValues[1].toInt(),tag.groupValues[2].toInt())
            require(seenParts.add(m) && marks.isPaid(m.year,m.monthValue)==false)
            requireNotNull(partialMonth(original,m.year,m.monthValue))
            if (m.year < currentYear) continue
        }
        val line=yearLine.matchEntire(field)
        if (line==null || line.groupValues[2].toInt()>=currentYear) {
            kept += field
            continue
        }
        val tokens=line.groupValues[3].split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val other=tokens.filterNot { paymentWord.matches(it) }
        when {
            other.size==tokens.size -> kept += field
            other.isNotEmpty() -> kept += line.groupValues[1]+line.groupValues[2]+": "+other.joinToString(" ")+" "
        }
    }
    val entries=sortedMapOf<YearMonth,String>()
    for ((year,months) in info.months) if(year<currentYear) for((month,paid) in months) {
        val part=partial(year,month)
        entries[YearMonth.of(year,month)] = when {
            paid -> "P"
            part==null -> "U"
            else -> CommentCodec.fmtFee(part.due)+"/"+CommentCodec.fmtFee(part.credited)
        }
    }
    val identity=billingIdentity(original)?.let { "bid:$it" } ?: "user:$username"
    val record=BillingArchive(archiveDigest(identity),entries.entries.joinToString(";") { (m,v)->"$m=$v" })
    val clean=kept.joinToString("|").trimEnd().let { if(it.isBlank()) "" else "$it | " }+ARCHIVE+record.ref
    validateBillingHistory(clean)
    val shadow=record.shadow(clean)
    // Protect metadata and the entire effective history, including any earlier archive.
    require(CommentCodec.parse(clean).withArchived(shadow) == marks.withArchived(archivedComment.orEmpty()))
    require(info.months == marks.withArchived(archivedComment.orEmpty()).months)
    if(previous!=null) require(original.contains(ARCHIVE+previous))
    return ArchivePlan(original,record,clean)
}
