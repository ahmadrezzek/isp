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
    // Process-local proof that the current server session registered this key. Never trust a
    // config cached by an old APK or an earlier session to establish a fresh remote tunnel.
    @Volatile private var registeredToken: String? = null

    private fun backend(context: Context): GoBackend =
        backend ?: synchronized(this) {
            backend ?: GoBackend(context.applicationContext).also { backend = it }
        }

    fun isUp(context: Context): Boolean =
        try { backend(context).getState(PhoneTunnel) == Tunnel.State.UP } catch (e: Exception) { false }

    internal fun isUpForSession(context:Context,session:Session):Boolean =
        session.token?.let{it==registeredToken && isUp(context)}==true

    /** Establish or retain a tunnel only after registering against this device's current session. */
    @Synchronized
    fun up(context: Context, session: Session) {
        val token = session.token ?: throw ServerException("Sign in again")
        val account=session.accountId.takeIf{it>0}?:throw ServerException("Sign in again")
        fun current()=session.token==token && session.accountId==account && session.hasActiveLicence()
        if(!current())throw ServerException("Sign in again")
        if (registeredToken == token && isUp(context)) return
        if (isUp(context)) down(context)
        var priv = session.vpnPrivateKey
        val kp = if (priv == null) KeyPair() else KeyPair(Key.fromBase64(priv))
        if (priv == null) {
            if(!current())throw ServerException("Sign in again")
            // Persist the key before requesting an address. A lost reply must retry the same key.
            priv = kp.privateKey.toBase64()
            session.vpnInfo = null
            session.vpnPrivateKey = priv
        }
        val info = ServerApi.registerVpn(token, kp.publicKey.toBase64())
        if(!current())throw ServerException("Sign in again")
        session.vpnInfo = info.toString()
        backend(context).setState(PhoneTunnel, Tunnel.State.UP, buildConfig(priv!!, info))
        if(!current()){down(context);throw ServerException("Sign in again")}
        registeredToken = token
    }

    @Synchronized
    fun down(context: Context) {
        registeredToken = null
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
