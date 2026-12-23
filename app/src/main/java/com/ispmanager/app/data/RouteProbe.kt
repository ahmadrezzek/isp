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

// Network enumeration order can change without a real handover.
internal fun routeFingerprint(networks:Map<String,List<String>>):String =
    networks.toSortedMap().entries.joinToString("|"){ (id,addresses) ->
        id+"="+addresses.sorted().joinToString(",")
    }

internal fun routePollDelay(watching:Boolean,vpn:Boolean,remaining:Long):Long =
    remaining.coerceIn(350L,when { !watching -> 3000L; vpn -> 10000L; else -> 30000L })

// A delayed Android VPN startup is not a reason to recreate the tunnel.
// Stop promptly on a router selection or physical network change.
internal suspend fun verifyTunnelRoute(
    current:()->Boolean,
    tunnelUp:suspend ()->Boolean,
    pause:suspend ()->Unit={delay(900)},
    probe:suspend ()->Boolean
):Boolean {
    repeat(3) { index ->
        if(!current()) return false
        if(index>0) pause()
        if(!current() || !tunnelUp() || !current()) return false
        if(probe()) return current()
    }
    return false
}
