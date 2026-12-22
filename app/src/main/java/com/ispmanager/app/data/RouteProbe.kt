package com.ispmanager.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

// Retry only the read-only identity check. Never repeat a router write.
internal suspend fun localRouteReady(
    mode: Int, distinctAddress: Boolean, lanAvailable: Boolean,
    pause: suspend () -> Unit = { delay(750) },
    probe: suspend () -> Boolean
): Boolean {
    if (mode == 2 || !distinctAddress) return false
    try {
        return probe()
    } catch (e: CancellationException) {
        throw e
    } catch (_: RouterUnreachable) {
        if (mode != 0 || !lanAvailable) return false
    }
    pause()
    return try { probe() } catch (_: RouterUnreachable) { false }
}

// Account access and per-router access are separate. A blank IP never selects another router.
internal fun List<LicenceCheck.Window>.routerGrants(ip:String?, serial:String?, now:Long):List<LicenceCheck.Window> {
    val address=ip?.trim()?.takeUnless{it.isEmpty() || it=="null"}
    val board=serial?.trim()?.takeIf{it.isNotEmpty()}
    if(address==null && board==null)return emptyList()
    return filter { w ->
        val assigned=w.ip.takeUnless{it.isBlank() || it=="null"}
        val matchesBoard=board!=null && w.serial.equals(board,true)
        val matchesIp=address!=null && assigned==address
        now<w.end && now<w.offline && (matchesIp || matchesBoard) &&
            (board==null || w.serial.isBlank() || matchesBoard) &&
            (address==null || assigned==null || matchesIp)
    }
}

internal fun List<LicenceCheck.Window>.uniqueTunnel(serial:String,now:Long):String? =
    routerGrants(null,serial,now).map{it.ip}.filter{it.isNotBlank() && it!="null"}.distinct().singleOrNull()
