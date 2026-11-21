package com.ispmanager.app.data

data class HotspotServer(val id: String, val name: String, val iface: String, val profile: String, val pool: String, val disabled: Boolean)

data class HotspotUserProfile(val id: String, val name: String, val rateLimit: String, val sharedUsers: String, val hasLoginScript: Boolean)

/** What the router already has for the hotspot. Nothing here is changed by reading it. */
data class HotspotInfo(
    val servers: List<HotspotServer>,
    val profiles: List<HotspotUserProfile>,
    val userCount: Int,
    val activeCount: Int
)

/** A hotspot IP binding. "bypassed" means the device does not need to log in. */
data class Binding(
    val id: String,
    val address: String,
    val mac: String,
    val server: String,
    val type: String,
    val comment: String,
    val disabled: Boolean
)

/** A DHCP alert on one interface: it warns when a DHCP server other than the valid ones answers. */
data class DhcpGuard(
    val id: String,
    val iface: String,
    val valid: String,
    val unknown: List<String>,
    val disabled: Boolean
)

/** A DHCP server nobody approved, with the port it sits behind when the bridge table says so. */
data class RogueDhcp(val iface: String, val mac: String, val port: String)
