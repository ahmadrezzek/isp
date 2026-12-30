package com.ispmanager.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * Keeps the activity log and the server in step: what the person did is sent to the server (the owner sees it on the
 * client page, and the router backups get a note from it), and what the server holds comes back after a reinstall.
 * Blocking: run on Dispatchers.IO. A failure is thrown and the next run starts again where this one stopped.
 */
object ActionSync {
    private const val BATCH = 100
    private const val PAGE = 200
    private const val PAGES = 2

    fun run(log:ActivityLog,token:String,context:Context,session:Session) {
        fun valid()=log.belongsTo(context,session,token)
        fun requireCurrent(){check(valid()){"Activity account changed"}}
        // 1. Send. Only exact accepted/duplicate receipts mark events sent; rejected events stay local.
        for(batchNumber in 0 until 10) {
            requireCurrent()
            val batch = log.unsent(BATCH)
            if (batch.isEmpty()) break
            val events = JSONArray()
            batch.forEach { e ->
                events.put(
                    JSONObject().put("id", e.id).put("at", Instant.ofEpochMilli(e.time).toString())
                        .put("action", e.action.ifBlank { "app.change" }).put("label", e.text).put("router", e.router)
                        .put("router_serial",e.routerSerial ?: JSONObject.NULL)
                )
            }
            val reply=ServerApi.postActions(token,events)
            requireCurrent()
            val outcomes=ActionReceipts.parse(batch.map{it.id},reply)
            log.markResults(outcomes)
            if (batch.size < BATCH) break
        }
        // 2. Pull the newest pages. Entries the phone already has are skipped by id.
        var before: Long? = null
        for (n in 0 until PAGES) {
            requireCurrent()
            val page = ServerApi.getActions(token, PAGE, before)
            requireCurrent()
            val list = page.optJSONArray("actions") ?: JSONArray()
            val remote = (0 until list.length()).mapNotNull { i ->
                val o = list.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("event_id")
                val at = runCatching { Instant.parse(o.optString("at")).toEpochMilli() }.getOrNull()
                if (id.isBlank() || at == null) null
                else ActivityEntry(at, o.optString("label"), id, o.optString("action"), o.optBoolean("router"),true,o.optString("router_serial").takeIf{it.isNotBlank()&&!o.isNull("router_serial")})
            }
            requireCurrent()
            log.merge(remote)
            val next = if (page.isNull("next_before")) null else page.optLong("next_before", 0L).takeIf { it > 0 }
            if (next == null) break
            before = next
        }
    }
}
