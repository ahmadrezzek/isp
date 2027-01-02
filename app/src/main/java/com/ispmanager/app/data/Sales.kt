package com.ispmanager.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/** One sale: a hotspot card used for the first time, or a broadband month paid. [date] is yyyy-MM-dd. */
data class SaleEntry(val id: String, val date: String, val kind: String, val amount: Double, val ref: String,val currency:String=if(kind=="hotspot")"" else "$",
    val parts:List<CollectionPart> = emptyList()) {
    companion object {
        const val HOTSPOT = "hotspot"
        const val BROADBAND = "broadband"
    }
}

/**
 * The sales ledger. It is kept on the phone so deleting expired cards or changing a subscriber's months does not erase
 * what was sold. An entry has a fixed id, so recording the same sale twice changes nothing.
 */
class SalesStore private constructor(context: Context, router:String?) {
    companion object {
        private val lock=Any()
        private val failedWrites=mutableSetOf<String>()
        internal fun ledgerName(id:String?,original:String?) =
            if(id==null) "sales_v1_no_router" else if(id==original) "sales_v1" else "sales_v1_$id"
        fun forRouter(context:Context,id:String?):SalesStore = synchronized(lock) {
            val prefs=context.getSharedPreferences(context.accountFile("sales_v1"),0)
            if(id!=null && !prefs.contains("originalRouter") && !prefs.getBoolean("legacyUnassigned",false)){
                val hasOldEntries=prefs.contains("entries")
                val legacyOwner=ConnectionStore(context).loadAll().map{it.id}.distinct().singleOrNull()
                val edit=prefs.edit()
                if(hasOldEntries && legacyOwner!=id)edit.putBoolean("legacyUnassigned",true)
                else edit.putString("originalRouter",id)
                check(edit.commit()){"Sales ledger owner was not saved"}
            }
            SalesStore(context,id)
        }
    }
    private val ownerPrefs=context.getSharedPreferences(context.accountFile("sales_v1"),0)
    private val original=ownerPrefs.getString("originalRouter",null)
    internal val unassignedLegacy=ownerPrefs.getBoolean("legacyUnassigned",false)

    private val fileName=context.accountFile(ledgerName(router,original))
    private val prefs = context.getSharedPreferences(fileName, Context.MODE_PRIVATE)
    // SharedPreferences updates memory even if commit fails. Disable writes for this process in that case.
    private fun checkWritable(){check(fileName !in failedWrites){"Sales storage failed; restart after checking storage"}}
    private fun commit(edit:android.content.SharedPreferences.Editor) {
        checkWritable()
        if(!edit.commit()){
            failedWrites.add(fileName)
            error("Sales storage failed; restart after checking storage")
        }
    }

    fun all(): List<SaleEntry> = synchronized(lock){try { readStrict() } catch(_:Exception) { emptyList() }}

    internal fun hasLedgerIssue():Boolean = synchronized(lock) {
        runCatching{checkWritable(); readStrict(); readPending()}.isFailure
    }

    private fun readStrict():List<SaleEntry> {
        checkWritable()
        val text = prefs.getString("entries", null) ?: return emptyList()
        val arr = JSONArray(text)
        return (0 until arr.length()).map { decodeSale(arr.getJSONObject(it)) }.also { list ->
            require(list.map{it.id}.distinct().size==list.size){"Duplicate sales ledger entries"}
        }
    }

    // A projection for the existing sales screens, never the authority for a cloud payment.
    // Preserve the original ledger before the first projection and never change hotspot sales.
    internal fun serverSubjects():Set<String> = prefs.getStringSet("server_subjects",null).orEmpty().toSet()

    internal fun projectBooks(rows:List<Subscriber>):List<SaleEntry> = synchronized(lock) {
        val all=readStrict()
        if (readPending()!=null) return@synchronized all
        val mapped=all.associateByTo(linkedMapOf()){it.id}
        for(s in rows) {
            val book=s.paymentBook ?: continue
            if(s.historyMissing)continue
            for(period in book.months.keys + book.removed) {
                val ym=java.time.YearMonth.parse(period)
                val key=broadbandKey(s.rawComment,s.username,ym.year,ym.monthValue)
                val entry=book.receipts[period]
                if(entry!=null) mapped[key]=entry
                else if(period in book.removed) mapped.remove(key)
            }
        }
        val next=mapped.values.toList()
        val known=serverSubjects()
        val subjects=known+rows.mapNotNull{it.paymentBook?.subject}
        if(next!=all || subjects!=known) {
            val edit=prefs.edit().putStringSet("server_subjects",subjects)
            if(next!=all){
                if(!prefs.contains("before_server_payments")) edit.putString("before_server_payments",encodeEntries(all))
                edit.putString("entries",encodeEntries(next))
            }
            commit(edit)
        }
        next
    }

    internal fun confirmedLedger():List<SaleEntry> = synchronized(lock) { readStrict() }

    internal fun hasLegacyPayments(username:String):Boolean = synchronized(lock) {
        readStrict().any{it.kind==SaleEntry.BROADBAND && it.id.substringBeforeLast(':')=="bb:$username"}
    }

    internal fun paymentEntry(id:String):SaleEntry? = synchronized(lock) {
        readStrict().firstOrNull{it.id==id}
    }

    private fun encodeEntries(list:List<SaleEntry>):String =
        JSONArray().also{arr->list.forEach{arr.put(encodeSale(it))}}.toString()

    private fun save(list: List<SaleEntry>) {
        commit(prefs.edit().putString("entries", encodeEntries(list)))
    }

    private fun readPending():PendingPayment? =
        prefs.getString("pending_payment",null)?.let{decodePending(JSONObject(it))}

    internal fun pendingPayment():PendingPayment? = synchronized(lock){readPending()}

    /** Write-ahead record is durable before the router request. Only one payment per router at a time. */
    internal fun beginPayment(payment:PendingPayment) = synchronized(lock) {
        check(readPending()==null){"Review the pending payment before another payment"}
        check(readStrict().firstOrNull{it.id==payment.key}==payment.beforeEntry){"Sales ledger changed"}
        commit(prefs.edit().putString("pending_payment",encodePending(payment).toString()))
    }

    /** Commit ledger and clear journal together; the router must have been read back first. */
    internal fun finishPayment(payment:PendingPayment,confirmedComment:String):List<SaleEntry> = synchronized(lock) {
        check(readPending()==payment){"Pending payment changed"}
        check(paymentResolution(payment,confirmedComment)==PaymentResolution.APPLIED){"Payment not confirmed"}
        val current=readStrict()
        check(current.firstOrNull{it.id==payment.key}==payment.beforeEntry){"Sales ledger changed"}
        val next=restoreSale(current,payment.key,payment.afterEntry)
        commit(prefs.edit().putString("entries",encodeEntries(next)).remove("pending_payment"))
        next
    }

    /** An explicit review may discard a pending request only when the router still has its exact original comment. */
    internal fun cancelPayment(payment:PendingPayment,confirmedComment:String) = synchronized(lock){
        check(readPending()==payment && paymentResolution(payment,confirmedComment)==PaymentResolution.NOT_APPLIED)
        check(readStrict().firstOrNull{it.id==payment.key}==payment.beforeEntry){"Sales ledger changed"}
        commit(prefs.edit().remove("pending_payment"))
    }

    /** Adds entries that are not there yet. An existing id keeps its first date and amount. */
    fun addNew(entries: List<SaleEntry>): List<SaleEntry> = synchronized(lock) {
        val current = readStrict()
        val known = current.map { it.id }.toSet()
        entries.forEach{validateSale(it)}
        val fresh = entries.filter { it.id !in known }.distinctBy { it.id }
        if (fresh.isNotEmpty()) save(current + fresh)
        current + fresh
    }

    /** Record only confirmed first-use dates/prices. Keep the old entry across a stable-card rename. */
    fun recordCards(list: List<HotspotCard>): List<SaleEntry> = synchronized(lock) {
        val current=readStrict()
        val existing=current.associateBy{it.id}
        val fresh=mutableListOf<SaleEntry>()
        var issue=false
        for((_,rows) in list.groupBy{cardIdentity(it.comment)?.first ?: cardSaleKey(it)}){
            if(rows.size!=1){issue=true;continue}
            val entry=try{cardSaleEntry(rows.single())}catch(_:IllegalArgumentException){issue=true;continue} ?: continue
            val prior=existing[entry.id]
            if(prior==null)fresh+=entry
            else if(prior.copy(ref=entry.ref)!=entry)issue=true
        }
        if(fresh.isNotEmpty())save(current+fresh)
        require(!issue){"Some card sales need review; no uncertain sales were recorded"}
        current+fresh
    }

}

internal fun restoreSale(current:List<SaleEntry>,id:String,previous:SaleEntry?):List<SaleEntry> {
    require(previous==null || previous.id==id)
    val others=current.filterNot{it.id==id}
    return if(previous==null)others else others+previous
}


// Both directions (payment and undo) use the same journal and exact router readback.
internal data class PendingPayment(
    val subscriberId:String,val username:String,val key:String,
    val beforeComment:String,val afterComment:String,
    val beforeEntry:SaleEntry?,val afterEntry:SaleEntry?
) {
    init {
        require(subscriberId.matches(Regex("^\\*[A-Fa-f0-9]+$")) && username.isNotBlank() && (key.startsWith("bb:") || key.startsWith("bb2:")))
        require(beforeComment!=afterComment)
        require(listOfNotNull(beforeEntry,afterEntry).all{it.id==key && it.kind==SaleEntry.BROADBAND})
    }
}
internal enum class PaymentResolution { APPLIED, NOT_APPLIED, CONFLICT }
internal fun paymentResolution(payment:PendingPayment,liveComment:String):PaymentResolution = when(liveComment){
    payment.afterComment->PaymentResolution.APPLIED
    payment.beforeComment->PaymentResolution.NOT_APPLIED
    else->PaymentResolution.CONFLICT
}

private fun validateSale(entry:SaleEntry){
    require(entry.id.isNotBlank() && entry.kind in setOf(SaleEntry.BROADBAND,SaleEntry.HOTSPOT))
    require(validBillingAmount(entry.amount) && (validUnit(entry.currency) || entry.kind==SaleEntry.HOTSPOT && entry.currency.isEmpty()))
    LocalDate.parse(entry.date)
    if (entry.parts.isNotEmpty()) {
        require(entry.currency == "$" && entry.kind == SaleEntry.BROADBAND)
        for (part in entry.parts) {
            LocalDate.parse(part.date)
            val fx = Exchange.decode(part.quote)
            require(part.quote.isEmpty() || fx != null)
            require(validBillingAmount(part.received) && validBillingAmount(part.credit))
            if (part.unit == "$") require(part.credit == part.received)
            else require(fx != null && fx.unit == part.unit && part.received > 0 && part.credit > 0)
        }
        require(entry.parts.sumOf { java.math.BigDecimal.valueOf(it.credit) }.compareTo(java.math.BigDecimal.valueOf(entry.amount)) == 0)
    }
}
internal fun encodeSale(entry:SaleEntry):JSONObject {
    validateSale(entry)
    return JSONObject().put("i",entry.id).put("d",entry.date).put("k",entry.kind).put("a",entry.amount)
        .put("r",entry.ref).put("currency",entry.currency).also { obj ->
            if (entry.parts.isNotEmpty()) obj.put("parts",JSONArray().also { arr ->
                entry.parts.forEach { part -> arr.put(JSONObject().put("date",part.date)
                    .put("received",part.received).put("unit",part.unit).put("credit",part.credit).put("quote",part.quote)) }
            })
        }
}
internal fun decodeSale(o:JSONObject):SaleEntry =
    SaleEntry(o.getString("i"),o.getString("d"),o.getString("k"),o.getDouble("a"),o.optString("r"),
        o.optString("currency",if(o.getString("k")==SaleEntry.HOTSPOT)"" else "$"),
        if(!o.has("parts")) emptyList() else o.getJSONArray("parts").let { arr ->
            require(arr.length()>0)
            List(arr.length()) { i -> arr.getJSONObject(i).let { part ->
                CollectionPart(part.getString("date"),part.getDouble("received"),part.getString("unit"),
                    part.getDouble("credit"),part.getString("quote"))
            } }
        }).also{validateSale(it)}

internal fun encodePending(p:PendingPayment):JSONObject=JSONObject()
    .put("id",p.subscriberId).put("user",p.username).put("key",p.key).put("before",p.beforeComment).put("after",p.afterComment)
    .put("beforeEntry",p.beforeEntry?.let(::encodeSale) ?: JSONObject.NULL)
    .put("afterEntry",p.afterEntry?.let(::encodeSale) ?: JSONObject.NULL)
internal fun decodePending(o:JSONObject):PendingPayment=PendingPayment(
    o.getString("id"),o.getString("user"),o.getString("key"),o.getString("before"),o.getString("after"),
    if(o.isNull("beforeEntry"))null else decodeSale(o.getJSONObject("beforeEntry")),
    if(o.isNull("afterEntry"))null else decodeSale(o.getJSONObject("afterEntry")))


internal fun salesTotal(entries:List<SaleEntry>,unit:String):String {
    require(entries.all{it.currency==unit})
    val number=entries.fold(java.math.BigDecimal.ZERO){sum,e->sum.add(java.math.BigDecimal.valueOf(e.amount))}
        .stripTrailingZeros().toPlainString()
    return when(unit){"$"->"$"+number;""->number;else->number+" "+unit}
}


/** A stable cycle survives renames; pre-upgrade card receipts keep their original keys. */
internal fun cardSaleKey(card:HotspotCard):String =
    cardIdentity(card.comment)?.let{(id,cycle)->"hs2:$id:$cycle"} ?: ("hs:"+card.name+":"+card.batch)

internal fun cardSaleEntry(card:HotspotCard):SaleEntry? {
    require(!hasAmbiguousMetadata(card.comment)){"Ambiguous card metadata"}
    if(card.state==CardState.NEW || card.price.isBlank())return null
    val first=requireNotNull(card.firstTime){"First use date is missing"}
    val parsed=requireNotNull(parsePrice(card.price,"¤")){"Price is invalid"}
    return SaleEntry(cardSaleKey(card),first.toLocalDate().toString(),SaleEntry.HOTSPOT,
        parsed.amount,card.name,parsed.unit.takeUnless{it=="¤"}.orEmpty()).also(::validateSale)
}
