package com.ispmanager.app.data

import org.json.JSONObject

internal const val REST_SESSION_LIMIT = 20

// Recent RouterOS releases also list live connections under the service name.
// Older releases can omit "dynamic" entirely. Never pick the first same-name row.
internal fun List<JSONObject>.staticWwwSsl(): JSONObject? = singleOrNull { row ->
    row.optString("name") == "www-ssl" &&
        (!row.has("dynamic") || routerBoolean(row.optString("dynamic")) == false) &&
        row.optString("remote") in setOf("", "0") &&
        row.optString(".id").matches(Regex("[*][0-9a-fA-F]+"))
}

internal suspend fun RouterApi.webService(): JSONObject =
    objects(call("GET", "/ip/service?name=www-ssl&.proplist=.id,name,dynamic,remote,port,max-sessions"))
        .staticWwwSsl() ?: error(tr("The router has no secure web service (www-ssl)."))

private fun JSONObject.sessionLimit() = optString("max-sessions").toIntOrNull()?.takeIf { it > 0 }

// Never reduce a higher configured limit or add unsupported fields on older routers.
internal fun JSONObject.includeSessionIncrease(service: JSONObject) {
    val limit = service.sessionLimit() ?: return
    if (limit < REST_SESSION_LIMIT) put("max-sessions", REST_SESSION_LIMIT.toString())
}

/** Explicit action for an existing connection. Do not reconfigure its port, certificate or ACL. */
internal suspend fun RouterApi.raiseRestSessionLimit(): Int {
    val service = webService()
    val id = service.getString(".id")
    fun verifiedLimit(row: JSONObject): Int {
        check(row.getString(".id") == id && row.optInt("port") == connection().port) {
            tr("Settings changed. Scan again.")
        }
        return checkNotNull(row.sessionLimit()) { tr("Review manually") }
    }
    val current = verifiedLimit(service)
    if (current >= REST_SESSION_LIMIT) return current
    val change = JSONObject().apply { includeSessionIncrease(service) }
    try {
        call("PATCH", "/ip/service/$id", change)
    } catch (_: RouterUnreachable) {
        // The service may have closed our connection. Only retry the read, never the write.
    }
    val confirmed = verifiedLimit(webService())
    check(confirmed >= REST_SESSION_LIMIT) { tr("Settings changed. Scan again.") }
    return confirmed
}
