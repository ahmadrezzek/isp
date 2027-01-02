package com.ispmanager.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

internal data class RouterExtras(
    val watches: Pair<List<Sector>, List<DishWatch>>?,
    val queues: List<FreeQueue>?
)

private suspend fun <T> optionalSnapshotRead(read: suspend () -> T): T? =
    try { read() }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }

/** Publish the validated subscriber list on the caller's dispatcher before waiting for optional data.
 * All reads belong to the same refresh and are cancelled together on a mandatory failure. */
internal suspend fun RouterApi.readRouterSnapshot(
    loadArchives: suspend (Set<String>) -> Map<String, BillingArchive>,
    publish: suspend (List<Profile>, List<Subscriber>) -> Unit
): RouterExtras = coroutineScope {
    val secrets = async(Dispatchers.IO) {
        // Avoid transferring passwords and unused PPP configuration to the dashboard.
        val rows = objects(call("GET", "/ppp/secret?.proplist=.id,name,profile,disabled,comment,last-logged-out,last-disconnect-reason"))
        val names = HashSet<String>()
        require(rows.all {
            val name = it.optString("name")
            it.optString(".id").isNotBlank() && name.isNotBlank() && names.add(name) &&
                routerBoolean(it.optString("disabled")) != null
        }) { "Subscriber list unreadable" }
        rows.map { row -> row to runCatching { archiveRef(row.optString("comment")) }.getOrNull() }
    }
    val sessions = async(Dispatchers.IO) {
        val rows = objects(call("GET", "/ppp/active?.proplist=name,address,uptime"))
        require(rows.all { it.optString("name").isNotBlank() }) { "PPP session list unreadable" }
        rows.associateBy { it.optString("name") }
    }
    val profiles = async(Dispatchers.IO) { listProfiles() }
    val watches = async(Dispatchers.IO) { optionalSnapshotRead { watchLists() } }
    val queues = async(Dispatchers.IO) { optionalSnapshotRead { listFreeQueues() } }

    val rows = secrets.await()
    val refs = rows.mapNotNull { it.second }.toSet()
    ensureCurrentRoute()
    val archives = if (refs.isEmpty()) emptyMap() else loadArchives(refs)
    val active = sessions.await()
    val packages = profiles.await()
    val subscribers = withContext(Dispatchers.Default) {
        val prices = packages.filter { it.price != null }.associateBy { it.name }
        rows.map { (row, ref) ->
            val name = row.optString("name")
            val session = active[name]
            val raw = row.optString("comment")
            val shadow = runCatching { ref?.let {
                archives[it]?.takeIf { record -> record.belongsTo(raw,name) }?.shadow(raw)
            } }.getOrNull()
            val profile = row.optString("profile")
            val info = CommentCodec.parse(raw).withArchived(shadow.orEmpty())
            Subscriber(
                id = row.optString(".id"), username = name, profile = profile,
                disabled = routerBoolean(row.optString("disabled")) == true,
                rawComment = raw, archivedComment = shadow,
                info = prices[profile]?.let { info.copy(fee = it.price, currency = it.currency) } ?: info,
                online = session != null, address = session?.optString("address").orEmpty(),
                uptime = session?.optString("uptime").orEmpty(),
                lastLoggedOut = row.optString("last-logged-out"),
                lastReason = row.optString("last-disconnect-reason")
            )
        }.sortedBy { it.label.lowercase() }
    }
    ensureCurrentRoute()
    publish(packages, subscribers)
    val extras = RouterExtras(watches.await(), queues.await())
    ensureCurrentRoute()
    extras
}
