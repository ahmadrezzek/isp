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
    @Test fun sparseInterfaceIndexesAndCapacity() {
        val base=snmpOid(1,3,6,1,2,1,2,2,1,1)
        assertEquals(4096,snmpPortIndex(base,snmpOid(1,3,6,1,2,1,2,2,1,1,4096)))
        assertNull(snmpPortIndex(base,snmpOid(1,3,6,1,2,1,2,2,1,2,1)))
        assertNull(snmpPortIndex(base,base+byteArrayOf(1,2)))
        assertEquals(10_000_000_000L,snmpCapacity(0xffffffffL,10000))
        assertEquals(100_000_000L,snmpCapacity(100_000_000L,0))
        assertNull(snmpCapacity(0xffffffffL,null))
    }
    @Test fun validResponseDecodesIdentityAndRejectsWrongId() {
        fun tlv(tag:Int,b:ByteArray)=byteArrayOf(tag.toByte(),b.size.toByte())+b
        fun integer(n:Int)=tlv(2,byteArrayOf(n.toByte()))
        val community="ro".toByteArray()
        val values=listOf(tlv(4,"Radio".toByteArray()),tlv(4,"AP-1".toByteArray()),tlv(0x43,byteArrayOf(0,100)))
        val bindings=SnmpGet.oids.zip(values).map{(oid,value)->tlv(0x30,tlv(6,oid)+value)}.fold(byteArrayOf()){a,b->a+b}
        val reply=tlv(0x30,integer(1)+tlv(4,community)+tlv(0xa2,integer(7)+integer(0)+integer(0)+tlv(0x30,bindings)))
        val row=SnmpGet.parse(reply,7,community)
        assertEquals("AP-1",row.name)
        assertEquals("Radio",row.description)
        assertEquals(100L,row.uptimeTicks)
        assertThrows(IllegalArgumentException::class.java){SnmpGet.parse(reply,8,community)}
    }
    @Test fun lldpUsesThreePartIndexAndDoesNotAssumeIfIndex() {
        val suffix=snmpOid(1,3,200,17,300).copyOfRange(1,snmpOid(1,3,200,17,300).size)
        val full=lldpChassisOid+suffix
        assertEquals(listOf(200L,17L,300L),lldpRowIndex(full))
        assertNull(lldpRowIndex(lldpChassisOid+byteArrayOf(1,2)))
        assertNull(lldpRowIndex(lldpChassisOid+byteArrayOf(1,0,2)))
        assertNull(lldpRowIndex(lldpChassisOid+byteArrayOf(1,2,3,4)))
        assertTrue(lldpRemoteOid(9,suffix).contentEquals(snmpOid(1,0,8802,1,1,2,1,4,1,1,9,200,17,300)))
        val mac=SnmpValue(full,4,byteArrayOf(0,1,2,3,4,0xff.toByte()))
        assertEquals("00:01:02:03:04:FF",lldpIdentifier(mac,true))
    }
    @Test fun signedValuesAndCounter64Rates() {
        assertEquals(-65,SnmpValue(byteArrayOf(),2,byteArrayOf((-65).toByte())).signed())
        assertEquals(java.math.BigInteger("18446744073709551615"),SnmpValue(byteArrayOf(),0x46,byteArrayOf(0)+ByteArray(8){(-1).toByte()}).counter64())
        val a=SnmpCounterSample(java.math.BigInteger("1000"),java.math.BigInteger("2000"),0,100,1000)
        val b=SnmpCounterSample(java.math.BigInteger("251000"),java.math.BigInteger("127000"),0,300,3000)
        assertEquals(1_000_000.0,snmpRate(a,b,true)!!,0.01)
        assertEquals(500_000.0,snmpRate(a,b,false)!!,0.01)
        assertNull(snmpRate(a,b.copy(discontinuity=1),true))
        assertNull(snmpRate(a,b.copy(uptime=1),true))
        assertNull(snmpRate(a,b.copy(rx=java.math.BigInteger.ZERO),true))
        assertNull(snmpRate(a,b.copy(discontinuity=null),true))
    }
    @Test fun rejectsWrongOrMalformedReply() {
        assertThrows(IllegalArgumentException::class.java){SnmpGet.parse(byteArrayOf(0x30,0x7f),1,byteArrayOf(1))}
        assertThrows(IllegalArgumentException::class.java){SnmpGet.parse(SnmpGet.request(5,byteArrayOf(1)),5,byteArrayOf(1))}
    }
}
