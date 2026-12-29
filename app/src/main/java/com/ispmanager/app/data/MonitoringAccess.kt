package com.ispmanager.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException

/** Choice of background routes is explicit. Auto never establishes a tunnel without the UI. */
internal fun monitoringTargets(router:RouterConn,mode:Int,lan:Boolean,vpn:Boolean,outside:Boolean):List<RouterConn> {
    if(mode !in 0..2)return emptyList()
    val local=router.takeIf{mode!=2 && (lan || mode==1) && it.host.isNotBlank() && it.host!=it.tunnelHost}
    val remote=router.tunnelHost?.takeIf{mode!=1 && vpn && it.isNotBlank() && it!="null"}?.let{router.copy(host=it)}
    return (if(outside || mode==2)listOfNotNull(remote,local) else listOfNotNull(local,remote)).distinct()
}

internal data class MonitoringNetwork(val fingerprint:String,val lan:Boolean,val vpn:Boolean)
internal data class MonitoringKey(
    val router:RouterConn,val mode:Int,val outside:Boolean,val network:MonitoringNetwork,val account:Long
)

/** Capture the exact account, router configuration and network before any background REST call. */
internal class MonitoringPlan private constructor(
    private val context:Context,private val session:Session,private val store:ConnectionStore,
    private val token:String,private val accountScope:String,private val activeOnly:Boolean,
    val key:MonitoringKey,private val serial:String,val targets:List<RouterConn>
) {
    fun current():Boolean = runCatching {
        accountScope==context.accountFile("widget_v2") && session.token==token && session.accountId==key.account &&
            (!activeOnly || store.loadActiveId()==key.router.id) &&
            store.loadAll().singleOrNull{it.id==key.router.id}==key.router &&
            context.getSharedPreferences("connection-mode",0).getInt("mode",0)==key.mode &&
            (key.mode!=0 || AppPrefs(context).outsideNetwork==key.outside) &&
            monitoringNetwork(context,session)==key.network &&
            session.knownBoard(key.router.certFingerprint.orEmpty())?.equals(serial,true)==true &&
            session.permitsRouter(key.router,serial)
    }.getOrDefault(false)

    suspend fun open(readSeconds:Long=8,connectSeconds:Long=4):RouterApi {
        var failure:RouterUnreachable?=null
        for(target in targets) {
            if(!current())throw CancellationException("Monitoring route changed")
            val api=RouterApi(target,readSeconds,connectSeconds,routeCurrent=::current)
            try {
                val actual=api.identity().serial
                if(!serial.equals(actual,true) || !session.permitsRouter(key.router,actual))
                    throw MonitoringUnavailable("Verify HTTPS in router settings")
                if(!current())throw CancellationException("Monitoring route changed")
                return api
            }catch(e:RouterUnreachable){failure=e}
        }
        throw failure ?: MonitoringUnavailable("Waiting for the secure tunnel")
    }

    companion object {
        fun capture(context:Context,session:Session,store:ConnectionStore,router:RouterConn,activeOnly:Boolean):MonitoringPlan {
            val token=session.token ?: throw MonitoringUnavailable("Licence unavailable")
            val owner=session.accountId.takeIf{it>0} ?: throw MonitoringUnavailable("Licence unavailable")
            val pin=router.certFingerprint?.takeIf{it.isNotBlank() && router.useHttps}
                ?: throw MonitoringUnavailable("Verify HTTPS in router settings")
            val serial=session.knownBoard(pin)?.takeIf{it.isNotBlank()}
                ?: throw MonitoringUnavailable("Verify HTTPS in router settings")
            if(!session.permitsRouter(router,serial))throw MonitoringUnavailable("Licence unavailable")
            val mode=context.getSharedPreferences("connection-mode",0).getInt("mode",0)
            val outside=AppPrefs(context).outsideNetwork
            val network=monitoringNetwork(context,session)
            val targets=monitoringTargets(router,mode,network.lan,network.vpn,outside)
            if(targets.isEmpty())throw MonitoringUnavailable(if(mode==1 || network.lan)"Disconnected" else "Waiting for the secure tunnel")
            return MonitoringPlan(context,session,store,token,context.accountFile("widget_v2"),activeOnly,
                MonitoringKey(router,mode,outside,network,owner),serial,targets)
        }
    }
}
internal class MonitoringUnavailable(val status:String):IllegalStateException(status)

private fun monitoringNetwork(context:Context,session:Session):MonitoringNetwork {
    val cm=context.getSystemService(ConnectivityManager::class.java)
    val networks=cm.allNetworks.filter{network->
        cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)==true
    }
    val lan=networks.any{network->cm.getNetworkCapabilities(network)?.let{caps->
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }==true}
    val fingerprint=routeFingerprint(networks.associate{n->
        n.toString() to cm.getLinkProperties(n)?.linkAddresses.orEmpty().map{it.toString()}
    })
    return MonitoringNetwork(fingerprint,lan,PhoneVpn.isUpForSession(context,session))
}
