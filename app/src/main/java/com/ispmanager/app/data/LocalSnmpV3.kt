package com.ispmanager.app.data

import android.content.Context
import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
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
    algorithm:LocalSnmpAuth,allowed:()->Boolean):SnmpIdentity = runInterruptible(Dispatchers.IO) {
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
        val ids=listOf("1.3.6.1.2.1.1.5.0","1.3.6.1.2.1.1.1.0","1.3.6.1.2.1.1.3.0").map{OID(it)}
        val pdu=ScopedPDU().apply {
            type=PDU.GET
            ids.forEach{add(VariableBinding(it))}
        }
        val event=client.send(pdu,target)
        check(valid())
        val response=checkNotNull(event.response)
        check(event.peerAddress==destination && response.type==PDU.RESPONSE && response.errorStatus==0 && response.size()==ids.size)
        for(i in ids.indices)check(response.get(i).oid==ids[i])
        fun text(i:Int)=(response.get(i).variable as? OctetString)?.toString()
            ?.filter{!it.isISOControl()}?.take(512).orEmpty()
        SnmpIdentity(text(0),text(1),(response.get(2).variable as? TimeTicks)?.value)
    }finally{
        try{session?.close() ?: transport.close()}finally{
            auth.value.fill(0);privacy.value.fill(0)
        }
    }
}
