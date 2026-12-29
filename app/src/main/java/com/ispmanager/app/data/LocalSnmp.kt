package com.ispmanager.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom
import java.nio.ByteBuffer

internal data class SnmpTarget(val name: String, val host: String)
internal data class SnmpIdentity(val name: String, val description: String, val uptimeTicks: Long?)

internal fun snmpPrivateIp(host: String): Boolean {
    if (!mapIpv4(host)) return false
    val p=host.split('.').map(String::toInt)
    return p[0]==10 || p[0]==172 && p[1] in 16..31 || p[0]==192 && p[1]==168
}

/** Fail closed: never select mobile data, VPN, or a different network as fallback. */
internal fun localSnmpNetwork(context: Context): Network? {
    val cm=context.getSystemService(ConnectivityManager::class.java)
    val net=cm.activeNetwork ?: return null
    val caps=cm.getNetworkCapabilities(net) ?: return null
    return net.takeIf {
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }
}

/** A small, bounded, read-only SNMPv2c GET codec for the three standard system OIDs.
 * No SET, WALK, broadcast or discovery requests. Community is never logged or stored.
 */
internal object SnmpGet {
    private val oids = listOf(1,5,3).map { byteArrayOf(43,6,1,2,1,1,it.toByte(),0) }
    private fun tlv(tag:Int, body:ByteArray):ByteArray {
        require(body.size<=65535)
        val len=when {
            body.size<128 -> byteArrayOf(body.size.toByte())
            body.size<256 -> byteArrayOf(0x81.toByte(),body.size.toByte())
            else -> byteArrayOf(0x82.toByte(),(body.size shr 8).toByte(),body.size.toByte())
        }
        return byteArrayOf(tag.toByte())+len+body
    }
    private fun integer(n:Int)=tlv(2,ByteBuffer.allocate(4).putInt(n).array().let { bytes ->
        var i=0
        while(i<3 && bytes[i]==0.toByte() && bytes[i+1]>=0) i++
        bytes.copyOfRange(i,4)
    })
    fun request(id:Int,community:ByteArray):ByteArray {
        require(id>0 && community.size in 1..128)
        val vars=oids.map { tlv(0x30,tlv(6,it)+tlv(5,byteArrayOf())) }.fold(byteArrayOf()){a,b->a+b}
        return tlv(0x30,integer(1)+tlv(4,community)+tlv(0xa0,integer(id)+integer(0)+integer(0)+tlv(0x30,vars)))
    }
    private class Reader(private val bytes:ByteArray) {
        private var pos=0
        fun done()=pos==bytes.size
        private fun next():Int { require(pos<bytes.size);return bytes[pos++].toInt() and 255 }
        fun field():Pair<Int,ByteArray> {
            val tag=next()
            var len=next()
            if(len>=128) {
                val count=len and 127
                require(count in 1..2)
                len=0
                repeat(count){len=(len shl 8) or next()}
            }
            require(len<=bytes.size-pos)
            return tag to bytes.copyOfRange(pos,pos+len).also{pos+=len}
        }
        fun take(tag:Int):ByteArray=field().let{require(it.first==tag);it.second}
        fun number():Long {
            val value=take(2)
            require(value.size in 1..5 && value[0]>=0)
            return value.fold(0L){a,b->(a shl 8) or (b.toLong() and 255)}
        }
    }
    fun parse(bytes:ByteArray,id:Int,community:ByteArray):SnmpIdentity {
        require(bytes.size in 1..8192)
        val top=Reader(bytes)
        val message=Reader(top.take(0x30));require(top.done())
        require(message.number()==1L && message.take(4).contentEquals(community))
        val pdu=Reader(message.take(0xa2));require(message.done())
        require(pdu.number()==id.toLong() && pdu.number()==0L && pdu.number()==0L)
        val vars=Reader(pdu.take(0x30));require(pdu.done())
        val values=oids.map { oid ->
            val v=Reader(vars.take(0x30))
            require(v.take(6).contentEquals(oid))
            v.field().also{require(v.done())}
        }
        require(vars.done())
        fun text(i:Int):String=values[i].let{(tag,value)->
            if(tag==4) value.toString(Charsets.UTF_8).filter{!it.isISOControl() || it=='\n'}.take(512) else ""
        }
        val ticks=values[2].let{(tag,value)->
            if(tag==0x43 && value.size in 1..5 && value[0]>=0)
                value.fold(0L){a,b->(a shl 8) or (b.toLong() and 255)}.takeIf{it<=0xffffffffL}
            else null
        }
        return SnmpIdentity(text(1),text(0),ticks)
    }
}

internal suspend fun readLocalSnmp(context:Context, host:String, community:String, allowed:()->Boolean):SnmpIdentity =
    withContext(Dispatchers.IO) {
        require(snmpPrivateIp(host) && community.isNotBlank() && community.toByteArray().size<=128)
        check(allowed())
        val network=checkNotNull(localSnmpNetwork(context))
        val id=SecureRandom().nextInt(Int.MAX_VALUE-1)+1
        val secret=community.toByteArray(Charsets.UTF_8)
        val request=SnmpGet.request(id,secret)
        try {
            DatagramSocket(null).use { socket ->
                network.bindSocket(socket)
                val address=InetAddress.getByAddress(host.split('.').map{it.toInt().toByte()}.toByteArray())
                socket.connect(address,161)
                socket.soTimeout=1800
                check(allowed() && localSnmpNetwork(context)==network)
                socket.send(DatagramPacket(request,request.size))
                val packet=DatagramPacket(ByteArray(8192),8192)
                socket.receive(packet)
                check(allowed() && localSnmpNetwork(context)==network)
                SnmpGet.parse(packet.data.copyOfRange(packet.offset,packet.offset+packet.length),id,secret)
            }
        } finally { secret.fill(0);request.fill(0) }
    }
