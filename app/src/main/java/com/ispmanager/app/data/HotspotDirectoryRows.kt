package com.ispmanager.app.data

import org.json.JSONObject

/** Read-only entries. Legacy accounts stay separate from the app's sales and print batches. */
data class HsEntry(
    val name: String, val profile: String, val server: String, val address: String, val mac: String,
    val uptime: String, val remaining: String, val uploaded: Long, val downloaded: Long,
    val batch: String, val validity: String, val status: String, val managed: Boolean, val id:String, val rate:String="", val rawComment:String="",val email:String="",val disabled:Boolean=false
) {
    fun matches(query: String) = query.isBlank() ||
        listOf(name, profile, server, address, mac, batch).any { it.contains(query.trim(), ignoreCase = true) }

    companion object {
        fun parse(o: JSONObject, session: Boolean): HsEntry {
            fun field(key: String) = if (o.isNull(key)) "" else o.optString(key)
            val email = field("email")
            val managed = !session && CardCodec.isCard(email)
            val tokens = if (managed) CardCodec.tokens(field("comment")) else emptyMap()
            val details = if (managed) CardCodec.details(email,field("comment")) else null
            val uptime = field("uptime")
            val status = when {
                session -> "Connected now"
                tokens["expired"] == "1" -> "Expired"
                o.optBoolean("disabled") -> "Disabled"
                "first" in tokens || "at" in tokens || uptime.any { it in '1'..'9' } -> "Used"
                managed -> "New"
                else -> "Enabled"
            }
            return HsEntry(field(if (session) "user" else "name"),field("profile"),field("server"),
                field("address"), field("mac-address"), uptime,
                field(if (session) "session-time-left" else "limit-uptime"),
                o.optLong("bytes-in",0L), o.optLong("bytes-out",0L),
                details?.second.orEmpty(),details?.first.orEmpty(),status,managed,field(".id"),rawComment=field("comment"),email=email,disabled=o.optBoolean("disabled"))
        }
    }
}
