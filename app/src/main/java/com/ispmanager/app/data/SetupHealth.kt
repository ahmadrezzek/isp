package com.ispmanager.app.data

import org.json.JSONObject

/**
 * One ARAM-TEK scheduler as the server wants it on the router (GET /routers/:id/schedulers).
 * [onEvent] still holds [SetupHealth.PLACEHOLDER] where the router's own token goes.
 */
class SchedulerSpec(val name: String, val interval: String, val policy: String, val onEvent: String)

enum class SchedulerIssue { Missing, Disabled, Interval, Code }

/** One scheduler that is not as the server wants it. [id] is null when the router has no scheduler of that name. */
class SchedulerProblem(val spec: SchedulerSpec, val id: String?, val issue: SchedulerIssue)

/**
 * What the router has of the ARAM-TEK setup: the tunnel interface, and the three schedulers (heartbeat and two backups).
 * [token] is the router's own token, read from the code of a scheduler it already has; null when none carries one.
 */
class SetupReport(val tunnelThere: Boolean, val token: String?, val problems: List<SchedulerProblem>) {
    val healthy: Boolean get() = tunnelThere && problems.isEmpty()
    /** The schedulers can be put right from here: nothing is wrong, or the router's token is known. */
    val repairable: Boolean get() = problems.isEmpty() || token != null
}

/** Looks at the router's ARAM-TEK schedulers. Pure functions: nothing here talks to the router. */
object SetupHealth {
    const val PLACEHOLDER = "\$RTOKEN"

    /** The token sits in its own quotes in the stored code: ... "Authorization: Bearer " . "<token>" . ",Content-Type: ... */
    private val tokenInCode = Regex("Bearer \"\\s*\\.\\s*\"([A-Za-z0-9_-]{16,})\"")

    fun tokenFrom(onEvents: List<String>): String? =
        onEvents.firstNotNullOfOrNull { tokenInCode.find(it)?.groupValues?.get(1) }

    private fun squash(s: String) = s.filterNot { it.isWhitespace() }

    /** The code on the router is the server's text with the token in it (line endings and spaces do not count). */
    fun codeMatches(spec: SchedulerSpec, token: String, actual: String): Boolean =
        squash(actual) == squash(spec.onEvent.replace(PLACEHOLDER, token))

    /** "30m", "1d", "1w2d", "00:30:00" or "1d 00:00:00" in seconds; null when it cannot be read. */
    fun intervalSeconds(text: String): Long? {
        val t = text.trim()
        if (t.isEmpty()) return null
        val clock = Regex("^(?:(\\d+)d\\s*)?(\\d{1,2}):(\\d{2}):(\\d{2})$").find(t)
        if (clock != null) {
            val (d, h, m, s) = clock.destructured
            return (d.toLongOrNull() ?: 0L) * 86400 + h.toLong() * 3600 + m.toLong() * 60 + s.toLong()
        }
        val parts = Regex("(\\d+)([wdhms])").findAll(t).toList()
        if (parts.isEmpty() || parts.joinToString("") { it.value } != t.filterNot { it.isWhitespace() }) return null
        return parts.sumOf { p ->
            val n = p.groupValues[1].toLong()
            when (p.groupValues[2]) { "w" -> n * 604800; "d" -> n * 86400; "h" -> n * 3600; "m" -> n * 60; else -> n }
        }
    }

    /** What is wrong with each scheduler in [specs], given the schedulers the router has ([rows]) and the router's [token]. */
    fun problems(specs: List<SchedulerSpec>, rows: List<JSONObject>, token: String?): List<SchedulerProblem> =
        specs.mapNotNull { spec ->
            val row = rows.firstOrNull { it.optString("name") == spec.name }
            val id = row?.optString(".id")
            when {
                row == null -> SchedulerProblem(spec, null, SchedulerIssue.Missing)
                spec.name=="aramtek-traffic" && row.optBoolean("disabled") -> null
                row.optString("disabled") == "true" -> SchedulerProblem(spec, id, SchedulerIssue.Disabled)
                differentInterval(spec.interval, row.optString("interval")) -> SchedulerProblem(spec, id, SchedulerIssue.Interval)
                // Without the token the code cannot be compared; the report says it cannot be repaired from here.
                token == null || !codeMatches(spec, token, row.optString("on-event")) -> SchedulerProblem(spec, id, SchedulerIssue.Code)
                else -> null
            }
        }

    private fun differentInterval(wanted: String, actual: String): Boolean {
        val a = intervalSeconds(wanted) ?: return false
        val b = intervalSeconds(actual) ?: return false
        return a != b
    }

    /** A short name for messages. */
    fun label(schedulerName: String): String = when (schedulerName) {
        "aramtek-heartbeat" -> tr("heartbeat")
        "aramtek-backup" -> tr("configuration backup")
        "aramtek-backup-bin" -> tr("daily full backup")
        else -> schedulerName
    }
}
