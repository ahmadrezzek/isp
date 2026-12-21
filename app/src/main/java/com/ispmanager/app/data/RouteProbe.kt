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
