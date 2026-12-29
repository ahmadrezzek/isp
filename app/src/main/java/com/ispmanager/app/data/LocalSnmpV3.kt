package com.ispmanager.app.data

import android.content.Context
import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.coroutineContext
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import org.snmp4j.asn1.BERInputStream
import java.nio.ByteBuffer
import org.snmp4j.MessageDispatcherImpl
import org.snmp4j.PDU
import org.snmp4j.ScopedPDU
import org.snmp4j.Snmp
import org.snmp4j.TransportStateReference
import org.snmp4j.UserTarget
import org.snmp4j.mp.MPv3
import org.snmp4j.mp.SnmpConstants
import org.snmp4j.security.AuthHMAC192SHA256
import org.snmp4j.security.AuthSHA
import org.snmp4j.security.PrivAES128
import org.snmp4j.security.SecurityLevel
import org.snmp4j.security.SecurityProtocols
import org.snmp4j.security.USM
import org.snmp4j.security.UsmUser
import org.snmp4j.smi.OID
import org.snmp4j.smi.OctetString
import org.snmp4j.smi.TimeTicks
import org.snmp4j.smi.UdpAddress
import org.snmp4j.smi.VariableBinding
import org.snmp4j.transport.DefaultUdpTransportMapping
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException

internal enum class LocalSnmpAuth { SHA256, SHA1 }
internal fun validSnmpV3Credentials(user:String,auth:String,privacy:String):Boolean =
    user.isNotBlank() && user.toByteArray(Charsets.UTF_8).size in 1..32 &&
        auth.toByteArray(Charsets.UTF_8).size in 8..128 &&
        privacy.toByteArray(Charsets.UTF_8).size in 8..128

/**
 * Every packet, including discovery and retries from library threads, uses one connected
 * UDP socket bound to the selected Android Network. Never renew or fall back to default routing.
 */
private class LanV3Transport(
    private val network:Network,
    private val destination:UdpAddress,
    private val allowed:()->Boolean
):DefaultUdpTransportMapping(UdpAddress("0.0.0.0/0")) {
    private val pinned:DatagramSocket=ensureSocket().also { sock ->
        try {
            if(!allowed())throw SocketException("Local route unavailable")
            network.bindSocket(sock)
            sock.connect(destination.inetAddress,destination.port)
            if(!allowed())throw SocketException("Local route unavailable")
        }catch(e:Exception){sock.close();throw e}
    }

    override fun sendMessage(targetAddress:UdpAddress,message:ByteArray,tmStateReference:TransportStateReference?,
        timeoutMillis:Long,maxRetries:Int) {
        if(!allowed() || targetAddress!=destination || socket!==pinned || pinned.isClosed)
            throw IOException("Local SNMP route unavailable")
        // Do not invoke a library send method that could reopen a socket.
        pinned.send(DatagramPacket(message,message.size,destination.inetAddress,destination.port))
    }

    override fun renewSocketAfterException(socketException:SocketException,failedSocket:DatagramSocket):DatagramSocket {
        failedSocket.close()
        throw socketException
    }
}

internal suspend fun readLocalSnmpV3(context:Context,host:String,user:String,authPassword:String,privacyPassword:String,
    algorithm:LocalSnmpAuth,allowed:()->Boolean):SnmpIdentity =
    readLocalSnmpV3Report(context,host,user,authPassword,privacyPassword,algorithm,false,false,false,allowed).identity

internal suspend fun readLocalSnmpV3Report(context:Context,host:String,user:String,authPassword:String,privacyPassword:String,
    algorithm:LocalSnmpAuth,includePorts:Boolean,includeNeighbors:Boolean,includeDiagnostics:Boolean,allowed:()->Boolean):SnmpReport = withContext(Dispatchers.IO) {
    require(snmpPrivateIp(host) && validSnmpV3Credentials(user,authPassword,privacyPassword))
    check(allowed())
    val network=checkNotNull(localSnmpNetwork(context))
    fun valid()=allowed() && localSnmpNetwork(context)==network
    val address=InetAddress.getByAddress(host.split('.').map{it.toInt().toByte()}.toByteArray())
    val destination=UdpAddress(address,161)
    val transport=LanV3Transport(network,destination,::valid)
    val name=OctetString(user)
    val auth=OctetString(authPassword)
    val privacy=OctetString(privacyPassword)
    var session:Snmp?=null
    try {
        check(valid())
        val protocols=SecurityProtocols.getInstance()
        protocols.addAuthenticationProtocol(AuthHMAC192SHA256())
        protocols.addAuthenticationProtocol(AuthSHA())
        protocols.addPrivacyProtocol(PrivAES128())
        val authOid=if(algorithm==LocalSnmpAuth.SHA256)AuthHMAC192SHA256.ID else AuthSHA.ID
        val usm=USM(protocols,OctetString(MPv3.createLocalEngineID()),0)
        usm.addUser(name,UsmUser(name,authOid,auth,PrivAES128.ID,privacy))
        val dispatcher=MessageDispatcherImpl()
        dispatcher.addMessageProcessingModel(MPv3(usm))
        val client=Snmp(dispatcher,transport)
        session=client
        val target=UserTarget<UdpAddress>().apply {
            this.address=destination
            version=SnmpConstants.version3
            securityName=name
            securityLevel=SecurityLevel.AUTH_PRIV
            retries=0
            timeout=2500L
        }
        client.listen()
        check(valid())
        val deadline=SystemClock.elapsedRealtime()+if(includeDiagnostics)40_000L else if(includePorts && includeNeighbors)25_000L else 15_000L
        suspend fun guard(){
            coroutineContext.ensureActive()
            if(!valid())throw CancellationException("Local route changed")
        }
        suspend fun query(oids:List<ByteArray>,next:Boolean):List<SnmpValue>{
            guard()
            val remaining=deadline-SystemClock.elapsedRealtime()
            check(remaining>0)
            target.timeout=minOf(2500L,remaining)
            val ids=oids.map{snmp4jOid(it)}
            val pdu=ScopedPDU().apply {
                type=if(next)PDU.GETNEXT else PDU.GET
                ids.forEach{add(VariableBinding(it))}
            }
            val event=runInterruptible{client.send(pdu,target)}
            guard()
            val response=checkNotNull(event.response)
            check(event.peerAddress==destination && response.type==PDU.RESPONSE && response.errorStatus==0 && response.size()==ids.size)
            return ids.indices.map{i->
                val vb=response.get(i)
                if(!next)check(vb.oid==ids[i])
                val (_,oid)=snmp4jBer(vb.oid)
                val (tag,body)=snmp4jBer(vb.variable)
                SnmpValue(oid,tag,body)
            }
        }
        collectSnmpReport(includePorts,includeNeighbors,includeDiagnostics,::guard,::query)
    }finally{
        try{session?.close() ?: transport.close()}finally{
            auth.value.fill(0);privacy.value.fill(0)
        }
    }
}

/** Convert only the BER value bytes, preserving signed integers and unsigned Counter64. */
private fun snmp4jBer(value:org.snmp4j.asn1.BERSerializable):Pair<Int,ByteArray>{
    val out=ByteArrayOutputStream()
    value.encodeBER(out)
    val bytes=out.toByteArray()
    require(bytes.size in 2..8192)
    var pos=2
    var len=bytes[1].toInt() and 255
    if(len>=128){
        val count=len and 127
        require(count in 1..2 && pos+count<=bytes.size)
        len=0
        repeat(count){len=(len shl 8) or (bytes[pos++].toInt() and 255)}
    }
    require(len==bytes.size-pos)
    return (bytes[0].toInt() and 255) to bytes.copyOfRange(pos,bytes.size)
}
private fun snmp4jOid(body:ByteArray):OID{
    require(body.size in 1..255)
    val length=if(body.size<128)byteArrayOf(body.size.toByte()) else byteArrayOf(0x81.toByte(),body.size.toByte())
    return OID().apply{decodeBER(BERInputStream(ByteBuffer.wrap(byteArrayOf(6)+length+body)))}
}
