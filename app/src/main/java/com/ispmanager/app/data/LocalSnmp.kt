package com.ispmanager.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import java.math.BigInteger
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
internal data class SnmpPort(val index:Int,val name:String,val operational:Int?,val admin:Int?,val capacityBps:Long?,val rxBps:Double?=null,val txBps:Double?=null)
internal data class SnmpNeighbor(val localPort:Int,val localLabel:String,val remoteName:String,val remotePort:String,val chassisId:String,val chassisKey:String?=null)
internal data class SnmpReport(val identity:SnmpIdentity,val ports:List<SnmpPort>,val portsIncomplete:Boolean,
    val neighbors:List<SnmpNeighbor> = emptyList(),val neighborsIncomplete:Boolean = false,val neighborsRequested:Boolean = false,val localChassisKey:String?=null,
    val diagnostics:SnmpDiagnostics?=null,val portsRequested:Boolean=false)
internal val lldpChassisOid=snmpOid(1,0,8802,1,1,2,1,4,1,1,5)
internal fun lldpRowIndex(oid:ByteArray):List<Long>? {
    val base=lldpChassisOid
    if(oid.size<=base.size || !oid.copyOfRange(0,base.size).contentEquals(base))return null
    val arcs=mutableListOf<Long>()
    var value=0L
    var start=true
    for(i in base.size until oid.size) {
        val b=oid[i].toInt() and 255
        if(start && b==128)return null
        value=(value shl 7) or (b and 127).toLong()
        if(value>0xffffffffL)return null
        start=false
        if(b and 128==0){arcs+=value;value=0;start=true}
        if(arcs.size>3)return null
    }
    return arcs.takeIf{start && it.size==3 && it[1] in 1L..4096L && it[2] in 1L..Int.MAX_VALUE.toLong()}
}
internal fun lldpRemoteOid(column:Int,index:ByteArray):ByteArray =
    snmpOid(1,0,8802,1,1,2,1,4,1,1,column)+index
internal fun lldpChassisKey(subtype:Long?, value:SnmpValue):String? {
    if(subtype==null || subtype !in 1L..7L || value.tag!=4 || value.body.size !in 1..255)return null
    return subtype.toString()+":"+value.body.joinToString(""){"%02x".format(it.toInt() and 255)}
}
internal fun lldpIdentifier(v:SnmpValue,mac:Boolean):String {
    if(v.tag!=4 || v.body.isEmpty())return ""
    if(mac || v.body.any{(it.toInt() and 255)<32 || (it.toInt() and 255)==127})
        return v.body.take(64).joinToString(":"){ "%02X".format(it.toInt() and 255) }
    return v.text()
}
internal data class SnmpRadioReading(val vendor:String,val index:Int,val ssid:String,val signalDbm:Int?,val noiseDbm:Int?)
internal data class SnmpDiagnostics(val temperatureC:Double?,val voltageV:Double?,val radios:List<SnmpRadioReading>,val partial:Boolean,val trafficRequested:Boolean)
internal data class SnmpCounterSample(val rx:BigInteger?,val tx:BigInteger?,val discontinuity:Long?,val uptime:Long?,val atMs:Long)
internal fun snmpRate(before:SnmpCounterSample,after:SnmpCounterSample,rx:Boolean):Double? {
    val elapsed=after.atMs-before.atMs
    if(elapsed !in 1000L..15000L || before.uptime==null || after.uptime==null || after.uptime<=before.uptime ||
        before.discontinuity==null || before.discontinuity!=after.discontinuity)return null
    val first=if(rx)before.rx else before.tx
    val second=if(rx)after.rx else after.tx
    if(first==null || second==null || second<first)return null
    return (second-first).toDouble()*8000.0/elapsed
}
internal data class SnmpValue(val oid:ByteArray,val tag:Int,val body:ByteArray) {
    fun signed():Int?=if(tag==2 && body.size in 1..4)BigInteger(body).toInt() else null
    fun counter64():BigInteger?=if(tag==0x46 && body.size in 1..9 && body[0]>=0)
        BigInteger(body).takeIf{it.signum()>=0 && it.bitLength()<=64} else null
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
    readLocalSnmpReport(context,host,community,false,false,allowed=allowed).identity

internal suspend fun readLocalSnmpReport(context:Context,host:String,community:String,includePorts:Boolean,includeNeighbors:Boolean,includeDiagnostics:Boolean=false,allowed:()->Boolean):SnmpReport =
    withContext(Dispatchers.IO) {
        require(snmpPrivateIp(host) && community.isNotBlank() && community.toByteArray().size<=128)
        check(allowed())
        val network=checkNotNull(localSnmpNetwork(context))
        val random=SecureRandom()
        val secret=community.toByteArray(Charsets.UTF_8)
        val deadline=SystemClock.elapsedRealtime()+if(includeDiagnostics) 40_000L else if(includeNeighbors && includePorts) 25_000L else 15_000L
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
                collectSnmpReport(includePorts,includeNeighbors,includeDiagnostics,::guard,::query)
            }
        } finally { secret.fill(0) }
    }

internal suspend fun collectSnmpReport(includePorts:Boolean,includeNeighbors:Boolean,includeDiagnostics:Boolean,
    guard:suspend ()->Unit,request:suspend (List<ByteArray>,Boolean)->List<SnmpValue>):SnmpReport {
    suspend fun query(oids:List<ByteArray>,next:Boolean=false):List<SnmpValue> {
        guard()
        val values=request(oids,next)
        check(values.size==oids.size)
        if(!next)check(oids.indices.all{values[it].oid.contentEquals(oids[it])})
        return values
    }
    val identity=SnmpGet.identity(query(SnmpGet.oids))
    check(identity.name.isNotBlank() || identity.description.isNotBlank() || identity.uptimeTicks!=null) {
        "SNMP returned no readable system data"
    }
    val neighbors=mutableListOf<SnmpNeighbor>()
    var neighborsIncomplete=false
    var localChassisKey:String?=null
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
                val oper=row[2].unsigned(2)?.toInt()?.takeIf{it in 1..7}
                val admin=row[3].unsigned(2)?.toInt()?.takeIf{it in 1..3}
                if(oper==null || admin==null)incomplete=true
                ports+=SnmpPort(index,row[0].text().ifBlank{row[1].text().ifBlank{"#"+index}},oper,admin,
                    snmpCapacity(row[4].unsigned(0x42),row[5].unsigned(0x42)))
                cursor=v.oid;previous=index
            }
            if(ports.isEmpty() || ports.size==32)incomplete=true
        } catch(e:CancellationException){throw e}
        catch(_:Exception){incomplete=true}
    }
    var diagnostics:SnmpDiagnostics?=null
    if(includeDiagnostics) {
        var partial=false
        suspend fun optional(oids:List<ByteArray>,next:Boolean=false):List<SnmpValue>? =
            try { query(oids,next) }
            catch(e:CancellationException){throw e}
            catch(_:Exception){partial=true;null}
        val health=optional(listOf(
            snmpOid(1,3,6,1,4,1,14988,1,1,3,10,0),
            snmpOid(1,3,6,1,4,1,14988,1,1,3,8,0),
            snmpOid(1,3,6,1,4,1,41112,1,4,8,4,0)))
        val temperature=health?.get(0)?.signed()?.let{it/10.0}?.takeIf{it in -80.0..180.0}
            ?: health?.get(2)?.signed()?.takeIf{it in 0..180}?.toDouble()
        val voltage=health?.get(1)?.signed()?.let{it/10.0}?.takeIf{it>0 && it<=1000}
        val radios=mutableListOf<SnmpRadioReading>()
        suspend fun radioRows(vendor:String,base:ByteArray,ssidBase:ByteArray,noiseBase:ByteArray?) {
            var cursor=base
            var previous=0
            repeat(8) {
                val signal=optional(listOf(cursor),true)?.singleOrNull() ?: return
                if(signal.tag==0x82)return
                val idx=snmpPortIndex(base,signal.oid) ?: return
                if(idx<=previous){partial=true;return}
                val suffix=signal.oid.copyOfRange(base.size,signal.oid.size)
                val row=optional(listOf(ssidBase+suffix)+listOfNotNull(noiseBase?.let{it+suffix}))
                val strength=signal.signed()?.takeIf{it in -150..-1}
                val noise=row?.getOrNull(1)?.signed()?.takeIf{it in -150..-1}
                radios+=SnmpRadioReading(vendor,idx,row?.getOrNull(0)?.text().orEmpty(),strength,noise)
                previous=idx;cursor=signal.oid
            }
            partial=true
        }
        radioRows("Ubiquiti",snmpOid(1,3,6,1,4,1,41112,1,4,5,1,5),
            snmpOid(1,3,6,1,4,1,41112,1,4,5,1,2),snmpOid(1,3,6,1,4,1,41112,1,4,5,1,8))
        radioRows("MikroTik",snmpOid(1,3,6,1,4,1,14988,1,1,1,1,1,4),
            snmpOid(1,3,6,1,4,1,14988,1,1,1,1,1,5),null)
        // MikroTik AP-mode radio table: noise and SSID, not an invented client RSSI.
        val apNoise=snmpOid(1,3,6,1,4,1,14988,1,1,1,3,1,9)
        val apSsid=snmpOid(1,3,6,1,4,1,14988,1,1,1,3,1,4)
        var apCursor=apNoise
        var apPrevious=0
        for(i in 0 until 8){
            val noise=optional(listOf(apCursor),true)?.singleOrNull() ?: break
            if(noise.tag==0x82)break
            val idx=snmpPortIndex(apNoise,noise.oid) ?: break
            if(idx<=apPrevious){partial=true;break}
            val suffix=noise.oid.copyOfRange(apNoise.size,noise.oid.size)
            val ssid=optional(listOf(apSsid+suffix))?.singleOrNull()?.text().orEmpty()
            val floor=noise.signed()?.takeIf{it in -150..-1}
            if(floor!=null || ssid.isNotBlank())radios+=SnmpRadioReading("MikroTik AP",idx,ssid,null,floor)
            apPrevious=idx;apCursor=noise.oid
            if(i==7)partial=true
        }
        // Sample a small bounded set of active interfaces, using 64-bit octet counters.
        suspend fun sample(index:Int):SnmpCounterSample? {
            val row=optional(listOf(snmpOid(1,3,6,1,2,1,31,1,1,1,6,index),
                snmpOid(1,3,6,1,2,1,31,1,1,1,10,index),
                snmpOid(1,3,6,1,2,1,31,1,1,1,19,index),snmpOid(1,3,6,1,2,1,1,3,0))) ?: return null
            return SnmpCounterSample(row[0].counter64(),row[1].counter64(),row[2].unsigned(0x43),row[3].unsigned(0x43),SystemClock.elapsedRealtime())
        }
        if(includePorts) {
            val active=ports.filter{it.operational==1}
            if(active.size>8)partial=true
            val selected=active.take(8)
            val first=mutableMapOf<Int,SnmpCounterSample>()
            for(port in selected)sample(port.index)?.let{first[port.index]=it}
            if(selected.isNotEmpty() && first.isEmpty())partial=true
            if(first.isNotEmpty()){
                delay(2000)
                for(port in selected){
                    val a=first[port.index]
                    val b=sample(port.index)
                    if(a==null || b==null){partial=true;continue}
                    val rx=snmpRate(a,b,true)
                    val tx=snmpRate(a,b,false)
                    if(rx==null || tx==null)partial=true
                    val at=ports.indexOfFirst{it.index==port.index}
                    ports[at]=ports[at].copy(rxBps=rx,txBps=tx)
                }
            }
        }
        if(temperature==null && voltage==null && radios.isEmpty())partial=true
        diagnostics=SnmpDiagnostics(temperature,voltage,radios,partial,includePorts)
    }
    if(includeNeighbors) {
        var cursor=lldpChassisOid
        val seen=mutableSetOf<List<Long>>()
        try {
            val localIdentity=query(listOf(snmpOid(1,0,8802,1,1,2,1,3,1,0),snmpOid(1,0,8802,1,1,2,1,3,2,0)))
            localChassisKey=lldpChassisKey(localIdentity[0].unsigned(2),localIdentity[1])
            if(localChassisKey==null)neighborsIncomplete=true
            while(neighbors.size<16) {
                val v=query(listOf(cursor),true).single()
                if(v.tag==0x82)break
                val index=lldpRowIndex(v.oid) ?: break
                check(seen.add(index) && v.tag==4)
                val suffix=v.oid.copyOfRange(lldpChassisOid.size,v.oid.size)
                val local=index[1].toInt()
                // LLDP port numbers are NOT necessarily IF-MIB ifIndex values.
                val row=query(listOf(
                    lldpRemoteOid(4,suffix),lldpRemoteOid(6,suffix),lldpRemoteOid(7,suffix),
                    lldpRemoteOid(8,suffix),lldpRemoteOid(9,suffix),
                    snmpOid(1,0,8802,1,1,2,1,3,7,1,3,local),
                    snmpOid(1,0,8802,1,1,2,1,3,7,1,4,local)))
                val chassis=lldpIdentifier(v,row[0].unsigned(2)==4L)
                val remotePort=row[3].text().ifBlank{lldpIdentifier(row[2],row[1].unsigned(2)==3L)}
                val localPort=row[6].text().ifBlank{lldpIdentifier(row[5],false)}.ifBlank{"LLDP #"+local}
                neighbors+=SnmpNeighbor(local,localPort,row[4].text().ifBlank{chassis.ifBlank{"—"}},remotePort,chassis,lldpChassisKey(row[0].unsigned(2),v))
                cursor=v.oid
            }
            if(neighbors.size==16)neighborsIncomplete=true
        } catch(e:CancellationException){throw e}
        catch(_:Exception){neighborsIncomplete=true}
    }
    guard()
    return SnmpReport(identity,ports,incomplete,neighbors,neighborsIncomplete,includeNeighbors,localChassisKey,diagnostics,includePorts)
}
