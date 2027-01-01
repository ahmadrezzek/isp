package com.ispmanager.app.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Immutable records are reusable offline only on the same account and connection. */
internal class BillingArchiveStore(context:Context, private val token:String, account:Long, connection:String) {
    private val prefs=context.getSharedPreferences(context.accountFile("billing_history_"+account+"_"+connection),0)
    internal data class Target(val id:Int,val serial:String)

    suspend fun target(api: RouterApi): Target {
        val serial = api.identity().serial
        val rows = withContext(Dispatchers.IO) { ServerApi.routers(token) }
        val list = (0 until rows.length()).map { rows.getJSONObject(it) }
        val row = if (!serial.isNullOrBlank()) list.singleOrNull { it.optString("serial").equals(serial,true) }
            else list.singleOrNull { api.matchesHubIdentity(it.optString("public_key")) }
        check(row!=null && !row.isNull("serial") && row.getString("serial").isNotBlank()) {
            tr("Check the router key and certificate.")
        }
        return Target(row.getInt("id"),row.getString("serial"))
    }

    private fun cached(ref:String):BillingArchive? {
        val stored = prefs.getString(ref,null) ?: return null
        return runCatching { BillingArchive(stored.substringBefore(':'),stored.substringAfter(':')) }
            .getOrNull()?.takeIf { it.ref==ref }
    }

    private suspend fun fetch(target:Target,refs:List<String>):Map<String,BillingArchive> = withContext(Dispatchers.IO) {
        val result = mutableMapOf<String,BillingArchive>()
        for (batch in refs.chunked(100)) {
            val data=ServerApi.billingArchive(token,target.id,JSONObject().put("serial",target.serial)
                .put("refs",JSONArray(batch))).getJSONArray("records")
            val edit=prefs.edit()
            for (i in 0 until data.length()) {
                val row=data.getJSONObject(i)
                val record=BillingArchive(row.getString("subject"),row.getString("history"))
                require(record.ref in batch && record.ref==row.getString("ref"))
                check(result.put(record.ref,record)==null)
                edit.putString(record.ref,record.subject+":"+record.history)
            }
            check(edit.commit())
        }
        result
    }

    suspend fun load(api:RouterApi,refs:Set<String>):Map<String,BillingArchive> {
        val records=refs.mapNotNull { ref -> cached(ref)?.let { ref to it } }.toMap()
        val missing=refs-records.keys
        if (missing.isEmpty()) return records
        return try { records+fetch(target(api),missing.toList()) }
        catch (e:kotlinx.coroutines.CancellationException) { throw e }
        catch (_:Exception) { records } // Affected accounts show an explicit block until a successful refresh.
    }

    suspend fun save(target:Target,record:BillingArchive) = withContext(Dispatchers.IO) {
        val body = JSONObject().put("serial",target.serial).put("subject",record.subject).put("history",record.history)
        check(ServerApi.billingArchive(token,target.id,body).getString("ref")==record.ref)
    }

    suspend fun verifyBatch(target:Target,records:List<BillingArchive>):Map<String,BillingArchive> {
        val fresh=fetch(target,records.map { it.ref }.distinct())
        return fresh.filter { (ref, value) -> cached(ref)==value }
    }

    suspend fun verify(target:Target,record:BillingArchive):BillingArchive {
        check(verifyBatch(target,listOf(record))[record.ref]==record)
        return record
    }

    suspend fun backup(plan:ArchivePlan) = withContext(Dispatchers.IO) {
        // Local rollback copy only. Never send an unfiltered comment to the server.
        val key="backup:"+plan.record.ref
        check(prefs.edit().putString(key,plan.source).commit() && prefs.getString(key,null)==plan.source)
    }
}
