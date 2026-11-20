package com.ispmanager.app.data

import android.content.Context
import android.net.ConnectivityManager
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** A device the router knows about (its ARP table, with the name from the DHCP server when there is one). */
data class RouterDevice(
    val ip: String,
    val mac: String,
    val iface: String,
    val host: String,
    val status: String
) {
    /** Only a hint: the first bytes of the MAC belong to Ubiquiti, the maker of most dishes. */
    val looksLikeDish: Boolean get() = Oui.isUbiquiti(mac)
}

object Oui {
    private val UBIQUITI = setOf(
        "00:15:6D", "00:27:22", "04:18:D6", "18:E8:29", "24:5A:4C", "24:A4:3C", "44:D9:E7", "60:22:32",
        "68:72:51", "68:D7:9A", "70:A7:41", "74:83:C2", "74:AC:B9", "78:8A:20", "80:2A:A8", "9C:05:D6",
        "AC:8B:A9", "B4:FB:E4", "DC:9F:DB", "E0:63:DA", "F0:9F:C2", "F4:92:BF", "FC:EC:DA"
    )

    fun isUbiquiti(mac: String): Boolean = CommentCodec.normalizeMac(mac).take(8) in UBIQUITI
}

/** A host on the phone's own network that answered on the usual radio ports. */
data class LanHost(val ip: String, val ports: List<Int>, val banner: String) {
    /** airOS radios answer SSH with a Dropbear banner and also serve a web page. */
    val looksLikeRadio: Boolean get() = 22 in ports && banner.contains("dropbear", true) && (80 in ports || 443 in ports)
}

/** What a radio says about itself after logging in. */
data class DishIdentity(
    val name: String,
    val macs: List<String>,
    val ssid: String,
    val apMac: String,
    val mode: String,
    val signal: String,
    val platform: String,
    val firmware: String
) {
    val isStation: Boolean get() = mode.isBlank() || mode.equals("sta", true) || mode.equals("managed", true) || mode.equals("station", true)
}

object LanScan {
    /** The phone's IPv4 address and prefix on the active network (Wi-Fi), or null when there is none. */
    fun localNetwork(context: Context): Pair<String, Int>? = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val net = cm.activeNetwork
        val lp = net?.let { cm.getLinkProperties(it) }
        lp?.linkAddresses?.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
            ?.let { it.address.hostAddress!! to it.prefixLength }
    } catch (e: Exception) {
        null
    }

    /** Every host address of the network, at most a /22 around the phone so a scan stays short. */
    fun hosts(ip: String, prefix: Int): List<String> {
        val parts = ip.split(".").map { it.toInt() }
        val value = (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
        val p = prefix.coerceIn(22, 30)
        val mask = if (p == 0) 0 else (-1 shl (32 - p))
        val net = value and mask
        val count = 1 shl (32 - p)
        return (1 until count - 1).map { net + it }.filter { it != value }.map {
            "${(it ushr 24) and 255}.${(it ushr 16) and 255}.${(it ushr 8) and 255}.${it and 255}"
        }
    }

    private fun open(ip: String, port: Int, timeoutMs: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(ip, port), timeoutMs); true }
    } catch (e: Exception) {
        false
    }

    private fun banner(ip: String): String = try {
        Socket().use {
            it.connect(InetSocketAddress(ip, 22), 800)
            it.soTimeout = 900
            it.getInputStream().bufferedReader().readLine().orEmpty().take(80)
        }
    } catch (e: Exception) {
        ""
    }

    /** Tries SSH, HTTP and HTTPS on every address, 96 at a time. [onProgress] gets a value from 0 to 1. */
    suspend fun scan(ips: List<String>, onProgress: (Float) -> Unit): List<LanHost> = withContext(Dispatchers.IO) {
        val gate = Semaphore(96)
        var done = 0
        coroutineScope {
            ips.map { ip ->
                async {
                    gate.withPermit {
                        val ports = listOf(22, 80, 443).filter { open(ip, it, 600) }
                        val b = if (22 in ports) banner(ip) else ""
                        synchronized(this@LanScan) { done++; if (done % 8 == 0 || done == ips.size) onProgress(done.toFloat() / ips.size) }
                        if (ports.isEmpty()) null else LanHost(ip, ports, b)
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }
}
