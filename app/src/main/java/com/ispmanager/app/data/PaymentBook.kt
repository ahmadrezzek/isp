package com.ispmanager.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

private val legacyField=Regex("""(?i)^(?:[0-9]{4}\s*:|aram-(?:from|part|arc):)""")
internal fun legacyStamp(raw:String):String {
    val marks=raw.split('|').map{it.trim()}.filter{legacyField.containsMatchIn(it)}
        .filter{ !it.first().isDigit() || it.substringAfter(':').split(Regex("""\s+""")).any { v->v.matches(Regex("(?i)(unpaid|paid)[0-9]{1,2}")) } }
    return archiveDigest(marks.sorted().joinToString("|"))
}

internal fun paymentSubject(raw:String,user:String) =
    archiveDigest(billingIdentity(raw)?.let { "bid:$it" } ?: "user:$user")

/** The subscriber name and local receipt keys are reconstructed only on the phone. */
data class PaymentBook(
    val subject:String, val revision:Long, val from:String, val legacy:String,
    val months:Map<String,String>, val receipts:Map<String,SaleEntry>, val removed:Set<String> = emptySet()
) {
    internal fun partial(year:Int,month:Int):PartialMonth? {
        val v=months[YearMonth.of(year,month).toString()] ?: return null
        return if('/' in v) PartialMonth(v.substringBefore('/').toDouble(),v.substringAfter('/').toDouble()) else null
    }
    internal fun archive()=BillingArchive(subject,months.toSortedMap().entries.joinToString(";"){it.key+"="+it.value})
    internal fun attach(s:Subscriber):Subscriber {
        require(paymentSubject(s.rawComment,s.username)==subject)
        val stamp=legacyStamp(s.rawComment)
        require(stamp==legacy || stamp==legacyStamp(""))
        val history=months.entries.groupBy { YearMonth.parse(it.key).year }.mapValues { (_,group)->
            group.associate { YearMonth.parse(it.key).monthValue to (it.value=="P") }
        }
        return s.copy(paymentBook=this,billingUnavailable=false,
            info=s.info.copy(months=history,billingFrom=from.takeIf{it.isNotEmpty()}?.let{YearMonth.parse(it)}))
    }
    internal fun change(info:PayInfo,year:Int,month:Int,paid:Boolean,open:PartialMonth?,
                        sale:SaleEntry?,today:LocalDate):PaymentBook {
        val period=YearMonth.of(year,month)
        val k=period.toString()
        val start=info.firstBillingMonth(YearMonth.from(today))
        val mark=when {
            open!=null -> CommentCodec.fmtFee(open.due)+"/"+CommentCodec.fmtFee(open.credited)
            paid -> "P"
            else -> "U"
        }
        return copy(from=if(from.isEmpty() && period<start)start.toString() else from,
            months=months+(k to mark),
            receipts=if(sale==null)receipts-k else receipts+(k to sale),
            removed=if(sale!=null)removed-k else if(k in receipts)removed+k else removed)
    }
    internal fun wire():JSONObject {
        val cash=JSONObject()
        for ((key,entry) in receipts.toSortedMap()) {
            val sale=encodeSale(entry)
            for(field in listOf("r","i","k"))sale.remove(field)
            if(!sale.has("parts"))sale.put("parts",JSONArray())
            cash.put(key,sale)
        }
        return JSONObject().put("from",from).put("legacy",legacy).put("months",JSONObject(months.toSortedMap()))
            .put("receipts",cash).put("removed",JSONArray(removed.sorted()))
    }
    companion object {
        internal fun read(row:JSONObject,s:Subscriber):PaymentBook? {
            val id=row.getString("subject")
            require(id==paymentSubject(s.rawComment,s.username))
            val rev=row.getLong("revision")
            if(rev==0L){require(!row.has("book"));return null}
            require(rev>0)
            val data=row.getJSONObject("book")
            val map=data.getJSONObject("months")
            val marks=map.keys().asSequence().associateWith{map.getString(it)}
            val cash=data.getJSONObject("receipts")
            val entries=cash.keys().asSequence().associateWith { k->
                val ym=YearMonth.parse(k)
                val receipt=JSONObject(cash.getJSONObject(k).toString())
                if(receipt.getJSONArray("parts").length()==0)receipt.remove("parts")
                decodeSale(receipt.put("r",s.username).put("k",SaleEntry.BROADBAND)
                    .put("i",broadbandKey(s.rawComment,s.username,ym.year,ym.monthValue)))
            }
            val removed=data.getJSONArray("removed")
            val book=PaymentBook(id,rev,data.getString("from"),data.getString("legacy"),marks,entries,
                (0 until removed.length()).map{removed.getString(it)}.toSet())
            if(marks.isNotEmpty())book.archive()
            require(entries.keys.all { it in marks && it !in book.removed })
            return book
        }
    }
}

internal fun Subscriber.initialBook(ledger:Map<String,SaleEntry>):PaymentBook {
    require(!historyMissing)
    validateBillingHistory(rawComment)
    val id=paymentSubject(rawComment,username)
    val marks=sortedMapOf<String,String>()
    val receipts=mutableMapOf<String,SaleEntry>()
    val seen=mutableSetOf<String>()
    for (source in listOf(rawComment,archivedComment.orEmpty())) {
        for(field in source.split('|').map{it.trim()}.filter{it.startsWith("aram-part:",true)}) {
            val match=requireNotNull(Regex("""aram-part:([0-9]{4})-([1-9]|1[0-2])=.+""").matchEntire(field))
            val y=match.groupValues[1].toInt()
            val m=match.groupValues[2].toInt()
            require(seen.add("$y-$m") && info.isPaid(y,m)==false && partialMonth(source,y,m)!=null)
        }
    }
    for((y,rows) in info.months)for((m,paid) in rows){
        val k=YearMonth.of(y,m).toString()
        val part=partial(y,m)
        marks[k]=when{
            paid -> "P"
            part==null -> "U"
            else -> CommentCodec.fmtFee(part.due)+"/"+CommentCodec.fmtFee(part.credited)
        }
        monthSale(ledger,y,m)?.let { sale->
            require(paid || part!=null && sale.amount==part.credited && sale.currency=="$")
            receipts[k]=sale.copy(ref=username)
        }
    }
    return PaymentBook(id,0,info.billingFrom?.toString().orEmpty(),legacyStamp(rawComment),marks,receipts)
}

internal fun Subscriber.bookForWrite(ledger:Map<String,SaleEntry>):PaymentBook {
    val book=paymentBook ?: return initialBook(ledger)
    check(!historyMissing)
    val receipts=book.receipts.toMutableMap()
    for((k,v) in book.months) {
        if(k in book.removed) continue
        val ym=YearMonth.parse(k)
        val local=monthSale(ledger,ym.year,ym.monthValue)?.copy(ref=username) ?: continue
        if(k !in receipts){
            require(v=="P" || '/' in v && local.amount==v.substringAfter('/').toDouble())
            receipts[k]=local
        }
    }
    return book.copy(receipts=receipts)
}

/** One transport instance is bound to the authenticated account and verified RouterOS serial. */
internal class PaymentClient(private val token:String, private val target:BillingArchiveStore.Target,
                             private val current:()->Unit) {
    private suspend fun request(body:JSONObject):JSONObject {
        current()
        val result=withContext(Dispatchers.IO){ServerApi.payments(token,target.id,body.put("serial",target.serial))}
        current()
        return result
    }
    suspend fun read(rows:List<Subscriber>):Map<String,PaymentBook?> {
        val byId=rows.associateBy{paymentSubject(it.rawComment,it.username)}
        require(byId.size==rows.size)
        val result=mutableMapOf<String,PaymentBook?>()
        for(keys in byId.keys.chunked(50)){
            val records=request(JSONObject().put("subjects",JSONArray(keys))).getJSONArray("records")
            require(records.length()==keys.size)
            for(i in keys.indices) {
                val id=keys[i]
                result[id]=PaymentBook.read(records.getJSONObject(i),byId.getValue(id))
            }
        }
        return result
    }
    suspend fun save(s:Subscriber,book:PaymentBook):PaymentBook {
        require(book.subject==paymentSubject(s.rawComment,s.username))
        val body=JSONObject().put("subject",book.subject).put("revision",book.revision)
            .put("operation",UUID.randomUUID().toString().replace("-","")).put("book",book.wire())
        val expected=book.copy(revision=book.revision+1)
        val saved=try {
            PaymentBook.read(request(body),s)
        } catch(e:ServerException) {
            if(e.code==409)error("تغيّر سجل الدفعات على جهاز آخر. حدّث البيانات قبل إعادة المحاولة.")
            if(e.code in 400..499)error("رفض الخادم حفظ الدفعات. تحقق من الحساب وتحديث الخادم.")
            // A missing response is never proof of failure. Only read back the exact revision.
            try {read(listOf(s))[book.subject]}catch(c:CancellationException){throw c}catch(_:Exception){null}
        }
        check(saved==expected){"تعذّر تأكيد الحفظ على الخادم. حدّث الدفعات وتحقق منها قبل تكرار العملية."}
        return expected
    }
}

// A full import includes the current year, archived months and verified local receipts.
// The confirmation pass re-reads the exact server revision before removing any tags.
internal fun Subscriber.serverPlan(ledger:Map<String,SaleEntry>):ArchivePlan? {
    require(!historyMissing)
    validateBillingHistory(rawComment)
    archiveRef(rawComment)
    val book=bookForWrite(ledger)
    if(book.months.isEmpty())return null
    if(legacyStamp(rawComment)==legacyStamp("") && paymentBook==book)return null
    val keep=mutableListOf<String>()
    for(field in rawComment.split('|')){
        val value=field.trim()
        if(value.startsWith("aram-arc:",true)||value.startsWith("aram-from:",true)||
            value.startsWith("aram-part:",true)) continue
        val match=Regex("""^(\s*[0-9]{4}\s*:\s*)(.*)$""").matchEntire(field)
        if(match==null){keep+=field;continue}
        val words=match.groupValues[2].split(Regex("""\s+""")).filter{it.isNotBlank()}
        val notes=words.filterNot{it.matches(Regex("(?i)(paid|unpaid)[0-9]{1,2}"))}
        if(notes.size==words.size)keep+=field
        else if(notes.isNotEmpty())keep+=match.groupValues[1]+notes.joinToString(" ")+" "
    }
    val cleaned=keep.joinToString("|").trim()
    validateBillingHistory(cleaned)
    require(legacyStamp(cleaned)==legacyStamp("") && billingIdentity(rawComment)==billingIdentity(cleaned))
    fun metadata(text:String)=CommentCodec.parse(text).copy(months=emptyMap(),billingFrom=null)
    require(metadata(cleaned)==metadata(rawComment))
    return ArchivePlan(rawComment,book.archive(),cleaned,book)
}

internal fun ArchivePlan.expectedBook(s:Subscriber):PaymentBook {
    val candidate=requireNotNull(book)
    return if(candidate==s.paymentBook)candidate else candidate.copy(revision=candidate.revision+1)
}
