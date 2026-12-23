package com.ispmanager.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One sale: a hotspot card used for the first time, or a broadband month paid. [date] is yyyy-MM-dd. */
data class SaleEntry(val id: String, val date: String, val kind: String, val amount: Double, val ref: String, val unit:String = "") {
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
        internal fun ledgerName(id:String?,original:String?) =
            if(id==null || id==original) "sales_v1" else "sales_v1_$id"
        fun forRouter(context:Context,id:String?):SalesStore = synchronized(lock) {
            val prefs=context.getSharedPreferences(context.accountFile("sales_v1"),0)
            if(id!=null && !prefs.contains("originalRouter"))
                prefs.edit().putString("originalRouter",id).apply()
            SalesStore(context,id)
        }
    }
    private val original=context.getSharedPreferences(context.accountFile("sales_v1"),0).getString("originalRouter",null)

    private val prefs = context.getSharedPreferences(context.accountFile(ledgerName(router,original)), Context.MODE_PRIVATE)

    fun all(): List<SaleEntry> = try { checkedEntries() } catch (_: org.json.JSONException) { emptyList() }

    // Fail closed on writes so malformed storage cannot be replaced by a partial ledger.
    internal fun checkedEntries(): List<SaleEntry> {
        val text = prefs.getString("entries", null) ?: return emptyList()
        val arr = JSONArray(text)
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            SaleEntry(o.getString("i"), o.getString("d"), o.getString("k"), o.getDouble("a"), o.optString("r"), o.optString("u"))
        }
    }

    private fun save(list: List<SaleEntry>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("i", it.id).put("d", it.date).put("k", it.kind).put("a", it.amount).put("r", it.ref).put("u",it.unit)) }
        prefs.edit().putString("entries", arr.toString()).apply()
    }

    /** Adds entries that are not there yet. An existing id keeps its first date and amount. */
    fun addNew(entries: List<SaleEntry>): List<SaleEntry> = synchronized(lock) {
        val current = checkedEntries()
        val known = current.map { it.id }.toSet()
        val fresh = entries.filter { it.id !in known }.distinctBy { it.id }
        if (fresh.isNotEmpty()) save(current + fresh)
        current + fresh
    }

    /** Records the cards used for the first time, at the price written on the card. */
    fun recordCards(list: List<HotspotCard>): List<SaleEntry> {
        val entries = list.mapNotNull { c ->
            val first = c.firstTime ?: return@mapNotNull null
            val (price,unit) = CardCodec.parsePrice(c.price) ?: return@mapNotNull null
            SaleEntry("hs:" + c.name + ":" + c.batch, first.toLocalDate().toString(), SaleEntry.HOTSPOT, price, c.name,unit)
        }
        return addNew(entries)
    }

    fun restorePayment(id:String, previous:SaleEntry?):List<SaleEntry> = synchronized(lock) {
        val restored=restoreSale(checkedEntries(),id,previous)
        save(restored)
        restored
    }

    fun remove(id: String): List<SaleEntry> = synchronized(lock) {
        val left = checkedEntries().filter { it.id != id }
        save(left)
        left
    }
}

internal fun restoreSale(current:List<SaleEntry>,id:String,previous:SaleEntry?):List<SaleEntry> {
    require(previous==null || previous.id==id)
    val others=current.filterNot{it.id==id}
    return if(previous==null)others else others+previous
}

/** Old entries have no recorded currency. Never apply the latest card template to them. */
internal fun hotspotTotals(rows:List<SaleEntry>):String =
    rows.filter { it.kind==SaleEntry.HOTSPOT }.groupBy { it.unit.trim().ifEmpty { "?" } }
        .toSortedMap().entries.joinToString(" · ") { (unit,items) ->
            if(unit=="?") items.groupingBy { java.math.BigDecimal.valueOf(it.amount).stripTrailingZeros().toPlainString() }
                .eachCount().entries.joinToString(" · ") { (amount,count) ->
                    if(count==1) "$amount ?" else "$count × $amount ?"
                }
            else items.sumOf { java.math.BigDecimal.valueOf(it.amount) }.stripTrailingZeros().toPlainString()+" "+unit
        }.ifEmpty { "0" }
