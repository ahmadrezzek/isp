package com.ispmanager.app.data

import org.junit.Test
import org.junit.Assert.*

class LocalSnmpTest {
    @Test fun localTargetsOnly() {
        assertTrue(snmpPrivateIp("10.0.0.5"))
        assertTrue(snmpPrivateIp("172.16.1.1"))
        assertTrue(snmpPrivateIp("192.168.0.1"))
        assertFalse(snmpPrivateIp("172.32.1.1"))
        assertFalse(snmpPrivateIp("8.8.8.8"))
        assertFalse(snmpPrivateIp("127.0.0.1"))
        assertFalse(snmpPrivateIp("example.org"))
    }
    @Test fun requestContainsReadOnlyGetAndStandardOids() {
        val packet=SnmpGet.request(123,"readonly".toByteArray())
        val hex=packet.joinToString(""){"%02x".format(it.toInt() and 255)}
        assertTrue(hex.contains("a0"))
        assertTrue(hex.contains("06082b06010201010100"))
        assertTrue(hex.contains("06082b06010201010500"))
        assertTrue(hex.contains("06082b06010201010300"))
    }
    @Test fun rejectsWrongOrMalformedReply() {
        assertThrows(IllegalArgumentException::class.java){SnmpGet.parse(byteArrayOf(0x30,0x7f),1,byteArrayOf(1))}
        assertThrows(IllegalArgumentException::class.java){SnmpGet.parse(SnmpGet.request(5,byteArrayOf(1)),5,byteArrayOf(1))}
    }
}
