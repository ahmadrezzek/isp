package com.ispmanager.app.data

import android.content.Context
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.InetNetwork
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import com.wireguard.crypto.Key
import com.wireguard.crypto.KeyPair
import org.json.JSONObject

/**
 * This phone's WireGuard tunnel to the hub. Split tunnel: only the router network goes through it,
 * the rest of the internet is unaffected. The key pair is made on the phone; only the public key goes to the server.
 *
 * The permission to run a VPN is asked by the caller (MainActivity.requestVpnPermission), because it needs the activity.
 * [up] and [down] block, so call them off the main thread.
 */
object PhoneVpn {
    private object PhoneTunnel : Tunnel {
        override fun getName(): String = "aramtek"
        override fun onStateChange(newState: Tunnel.State) { /* state is read on demand */ }
    }

    @Volatile private var backend: GoBackend? = null

    private fun backend(context: Context): GoBackend =
        backend ?: synchronized(this) {
            backend ?: GoBackend(context.applicationContext).also { backend = it }
        }

    fun isUp(context: Context): Boolean =
        try { backend(context).getState(PhoneTunnel) == Tunnel.State.UP } catch (e: Exception) { false }

    /** Registers this phone with the server on first use, then brings the tunnel up. */
    @Synchronized
    fun up(context: Context, session: Session) {
        val token = session.token ?: throw ServerException("Sign in again")
        var priv = session.vpnPrivateKey
        var info = session.vpnInfo?.let { JSONObject(it) }
        if (priv == null || info == null) {
            // Persist the key before contacting the hub. A lost reply must retry the same public key,
            // not allocate a new peer and leak a tunnel address.
            val kp = if (priv == null) KeyPair() else KeyPair(Key.fromBase64(priv))
            if (priv == null) {
                if(session.token!=token)throw ServerException("Sign in again")
                priv = kp.privateKey.toBase64()
                session.vpnInfo = null
                session.vpnPrivateKey = priv
            }
            info = ServerApi.registerVpn(token, kp.publicKey.toBase64())
            if(session.token!=token)throw ServerException("Sign in again")
            session.vpnInfo = info.toString()
        }
        if(session.token!=token)throw ServerException("Sign in again")
        backend(context).setState(PhoneTunnel, Tunnel.State.UP, buildConfig(priv!!, info!!))
    }

    @Synchronized
    fun down(context: Context) {
        backend(context).setState(PhoneTunnel, Tunnel.State.DOWN, null)
    }

    /** The address of the account's router inside the tunnel, as the server knows it. Null when the router is not linked yet. */
    fun routerTunnelIp(session: Session, serial:String?): String? {
        if(!serial.isNullOrBlank()){
            session.windows().uniqueTunnel(serial,System.currentTimeMillis())?.let{return it}
        }
        val token = session.token ?: return null
        val list = ServerApi.routers(token)
        if(session.token!=token)return null
        if(serial.isNullOrBlank() && list.length()!=1)return null
        return (0 until list.length()).map{list.getJSONObject(it)}
            .filter{serial.isNullOrBlank() || it.optString("serial").equals(serial,true)}
            .singleOrNull()?.optString("tunnel_ip")?.takeIf{it.isNotBlank() && it!="null"}
    }

    private fun buildConfig(privateKey: String, info: JSONObject): Config {
        val iface = Interface.Builder()
            .parsePrivateKey(privateKey)
            .addAddress(InetNetwork.parse("${info.getString("tunnel_ip")}/32"))
            .build()
        val peer = Peer.Builder()
            .parsePublicKey(info.getString("server_public_key"))
            .parseEndpoint("${info.getString("endpoint")}:${info.getInt("endpoint_port")}")
            .addAllowedIp(InetNetwork.parse(info.getString("allowed_ips")))
            .setPersistentKeepalive(25)
            .build()
        return Config.Builder().setInterface(iface).addPeer(peer).build()
    }
}
