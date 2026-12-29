package com.ispmanager.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import android.os.SystemClock
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom
import java.nio.ByteBuffer

internal data class SnmpTarget(val name: String, val host: String)
internal data class SnmpIdentity(val name: String, val description: String, val uptimeTicks: Long?)
internal data class SnmpPort(val index:Int,val name:String,val operational:Int?,val admin:Int?,val capacityBps:Long?)
internal data class SnmpReport(val identity:SnmpIdentity,val ports:List<SnmpPort>,val portsIncomplete:Boolean)
internal data class SnmpValue(val oid:ByteArray,val tag:Int,val body:ByteArray) {
    fun text():String=if(tag==4) body.toString(Charsets.UTF_8).filter{!it.isISOControl()}.take(512) else ""
    fun unsigned(expectedTag:Int):Long? =
        if(tag==expectedTag && body.size in 1..5 && body[0]>=0)
            body.fold(0L){a,b->(a shl 8) or (b.toLong() and 255)}.takeIf{it<=0xffffffffL}
        else null
}
internal fun snmpOid(vararg arcs:Int):ByteArray {
    require(arcs.size>=2 && arcs[0] in 0..2 && arcs[1]>=0 && (arcs[0]==2 || arcs[1]<40))
    val out=java.io.ByteArrayOutputStream()
    fun put(n:Long) {
        require(n>=0)
        var shift=0
        while(n shr shift >=128) shift+=7
        while(shift>0) { out.write(((n shr shift).toInt() and 127) or 128);shift-=7 }
        out.write(n.toInt() and 127)
    }
    put(arcs[0].toLong()*40+arcs[1])
    for(i in 2 until arcs.size) put(arcs[i].toLong())
    return out.toByteArray()
}
internal fun snmpPortIndex(base:ByteArray, oid:ByteArray):Int? {
    if(oid.size<=base.size || !oid.copyOfRange(0,base.size).contentEquals(base))return null
    var n=0L
    for(i in base.size until oid.size){
        val b=oid[i].toInt() and 255
        if(i==base.size && b==128)return null
        n=(n shl 7) or (b and 127).toLong()
        if(n>Int.MAX_VALUE)return null
        if((b and 128)==0)return n.toInt().takeIf{i==oid.lastIndex && it>0}
    }
    return null
}
internal fun snmpCapacity(low:Long?,high:Long?):Long? =
    high?.takeIf{it>0}?.times(1_000_000L) ?: low?.takeIf{it in 1..0xfffffffeL}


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

/** Bounded SNMPv2c GET and GETNEXT only; no SET or broadcast. */
internal object SnmpGet {
    internal val oids = listOf(1,5,3).map { snmpOid(1,3,6,1,2,1,1,it,0) }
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
    fun request(id:Int,community:ByteArray,requested:List<ByteArray> = oids,next:Boolean=false):ByteArray {
        require(id>0 && community.size in 1..128 && requested.size in 1..16)
        val vars=requested.map { tlv(0x30,tlv(6,it)+tlv(5,byteArrayOf())) }.fold(byteArrayOf()){a,b->a+b}
        return tlv(0x30,integer(1)+tlv(4,community)+tlv(if(next)0xa1 else 0xa0,integer(id)+integer(0)+integer(0)+tlv(0x30,vars)))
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
    fun values(bytes:ByteArray,id:Int,community:ByteArray,requested:List<ByteArray>,next:Boolean=false):List<SnmpValue> {
        require(bytes.size in 1..8192 && requested.size in 1..16)
        val top=Reader(bytes)
        val message=Reader(top.take(0x30));require(top.done())
        require(message.number()==1L && message.take(4).contentEquals(community))
        val pdu=Reader(message.take(0xa2));require(message.done())
        require(pdu.number()==id.toLong() && pdu.number()==0L && pdu.number()==0L)
        val vars=Reader(pdu.take(0x30));require(pdu.done())
        val values=requested.map { expected ->
            val v=Reader(vars.take(0x30))
            val oid=v.take(6)
            if(!next)require(oid.contentEquals(expected))
            val (tag,body)=v.field();require(v.done())
            SnmpValue(oid,tag,body)
        }
        require(vars.done())
        return values
    }
    fun identity(values:List<SnmpValue>)=SnmpIdentity(values[1].text(),values[0].text(),values[2].unsigned(0x43))
    fun parse(bytes:ByteArray,id:Int,community:ByteArray)=identity(values(bytes,id,community,oids))
}

/** Enumerate actual sparse interface indexes, never assume indexes are consecutive. */
private val ifIndexOid=snmpOid(1,3,6,1,2,1,2,2,1,1)
private fun portOids(index:Int)=listOf(
    snmpOid(1,3,6,1,2,1,31,1,1,1,1,index), // ifName
    snmpOid(1,3,6,1,2,1,2,2,1,2,index), // ifDescr
    snmpOid(1,3,6,1,2,1,2,2,1,8,index), // ifOperStatus
    snmpOid(1,3,6,1,2,1,2,2,1,7,index), // ifAdminStatus
    snmpOid(1,3,6,1,2,1,2,2,1,5,index), // ifSpeed
    snmpOid(1,3,6,1,2,1,31,1,1,1,15,index) // ifHighSpeed
)

internal suspend fun readLocalSnmp(context:Context, host:String, community:String, allowed:()->Boolean):SnmpIdentity =
    readLocalSnmpReport(context,host,community,false,allowed).identity

internal suspend fun readLocalSnmpReport(context:Context,host:String,community:String,includePorts:Boolean,allowed:()->Boolean):SnmpReport =
    withContext(Dispatchers.IO) {
        require(snmpPrivateIp(host) && community.isNotBlank() && community.toByteArray().size<=128)
        check(allowed())
        val network=checkNotNull(localSnmpNetwork(context))
        val random=SecureRandom()
        val secret=community.toByteArray(Charsets.UTF_8)
        val deadline=SystemClock.elapsedRealtime()+15_000L
        suspend fun guard() {
            coroutineContext.ensureActive()
            if(!allowed() || localSnmpNetwork(context)!=network)throw CancellationException("Local route changed")
        }
        try {
            DatagramSocket(null).use { socket ->
                network.bindSocket(socket)
                val address=InetAddress.getByAddress(host.split('.').map{it.toInt().toByte()}.toByteArray())
                socket.connect(address,161)
                suspend fun query(oids:List<ByteArray>,next:Boolean=false):List<SnmpValue> {
                    guard()
                    val remaining=deadline-SystemClock.elapsedRealtime()
                    check(remaining>0)
                    socket.soTimeout=minOf(1800L,remaining).toInt().coerceAtLeast(1)
                    val id=random.nextInt(Int.MAX_VALUE-1)+1
                    val request=SnmpGet.request(id,secret,oids,next)
                    val response=ByteArray(8192)
                    try {
                        guard()
                        socket.send(DatagramPacket(request,request.size))
                        val packet=DatagramPacket(response,response.size)
                        socket.receive(packet)
                        guard()
                        return SnmpGet.values(response.copyOfRange(packet.offset,packet.offset+packet.length),id,secret,oids,next)
                    } finally {request.fill(0);response.fill(0)}
                }
                val identity=SnmpGet.identity(query(SnmpGet.oids))
                val ports=mutableListOf<SnmpPort>()
                var incomplete=false
                if(includePorts) {
                    var cursor=ifIndexOid
                    var previous=0
                    try {
                        while(ports.size<32) {
                            val v=query(listOf(cursor),true).single()
                            if(v.tag==0x82)break
                            val index=snmpPortIndex(ifIndexOid,v.oid) ?: break
                            check(index>previous && v.unsigned(2)==index.toLong())
                            val row=query(portOids(index))
                            ports+=SnmpPort(index,row[0].text().ifBlank{row[1].text().ifBlank{"#"+index}},
                                row[2].unsigned(2)?.toInt(),row[3].unsigned(2)?.toInt(),
                                snmpCapacity(row[4].unsigned(0x42),row[5].unsigned(0x42)))
                            cursor=v.oid;previous=index
                        }
                        if(ports.size==32)incomplete=true
                    } catch(e:CancellationException){throw e}
                    catch(_:Exception){incomplete=true}
                }
                guard()
                SnmpReport(identity,ports,incomplete)
            }
        } finally { secret.fill(0) }
    }
