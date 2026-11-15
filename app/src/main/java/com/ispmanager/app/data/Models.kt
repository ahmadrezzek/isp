package com.ispmanager.app.data

import java.time.LocalDate

data class RouterConn(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
    val useHttps: Boolean,
    val certFingerprint: String?
)

data class Profile(
    val id: String,
    val name: String,
    val rateLimit: String,
    val localAddress: String,
    val remoteAddress: String
)

/** Everything the app keeps inside the PPP secret comment. */
data class PayInfo(
    val name: String = "",
    val phone: String = "",
    val day: Int? = null,
    val fee: Double? = null,
    val sector: Int? = null,
    val dishIp: String = "",
    /** year -> (month -> paid) */
    val months: Map<Int, Map<Int, Boolean>> = emptyMap()
) {
    fun isPaid(year: Int, month: Int): Boolean? = months[year]?.get(month)

    fun withMonth(year: Int, month: Int, paid: Boolean): PayInfo {
        val updated = (months[year] ?: emptyMap()) + (month to paid)
        return copy(months = months + (year to updated))
    }
}

data class Subscriber(
    val id: String,
    val username: String,
    val profile: String,
    val disabled: Boolean,
    val rawComment: String,
    val info: PayInfo,
    val online: Boolean,
    val address: String,
    val uptime: String
) {
    val label: String get() = info.name.ifBlank { username }
}

enum class PayKind { PAID, SOON, UNPAID }

data class PayStatus(val kind: PayKind, val label: String)

fun payStatus(info: PayInfo, today: LocalDate = LocalDate.now()): PayStatus {
    if (info.isPaid(today.year, today.monthValue) == true) {
        return PayStatus(PayKind.PAID, "Paid")
    }
    val day = info.day
    if (day != null) {
        val left = day - today.dayOfMonth
        if (left == 0) return PayStatus(PayKind.SOON, "Due today")
        if (left > 0) return PayStatus(PayKind.SOON, "Due in ${left}d")
    }
    return PayStatus(PayKind.UNPAID, "Unpaid")
}

/**
 * A sector is one transmitter dish (AP). It lives in the router as a Netwatch
 * entry that pings the AP; its details are kept in the Netwatch comment.
 */
data class Sector(
    val id: String,
    val host: String,
    val num: Int,
    val name: String,
    val location: String,
    val band: String,
    val brand: String,
    val azimuth: Int?,
    val max: Int,
    val interval: String,
    val status: String,
    val since: String,
    val rawComment: String
) {
    val isDown: Boolean get() = status.equals("down", ignoreCase = true)
    val isUp: Boolean get() = status.equals("up", ignoreCase = true)
}
