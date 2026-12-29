package com.ispmanager.app.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SnmpSessionTest {
    @Test fun registeredTargetsNeverIncludeSessionAddressesOrPublicHosts(){
        val sector=Sector("1","10.0.0.2",1,"AP","", "", "",null,0,"","up","","")
        val subscriber=Subscriber("1","client","",false,"",PayInfo(name="Client",dishIp="10.0.0.3"),true,"10.90.0.99","")
        val second=subscriber.copy(id="2",username="other",info=PayInfo(dishIp="192.168.0.9"))
        val public=second.copy(id="3",username="public",info=PayInfo(dishIp="8.8.8.8"))
        val watched=DishWatch("1","10.0.0.3","client","up","")
        val targets=registeredSnmpTargets(SnmpTarget("Router","10.0.0.1"),listOf(sector),listOf(watched),listOf(subscriber,second,public))
        assertEquals(listOf("10.0.0.1","10.0.0.2","10.0.0.3","192.168.0.9"),targets.map{it.host})
        assertEquals("Client",targets[2].name)
        assertFalse(snmpPrivateIp("010.0.0.1"))
        assertFalse(snmpPrivateIp("10.0.0.256"))
    }

    @Test fun sharedCollectorUsesOnlyRequestedIdentityOids()=runBlocking {
        var calls=0
        val r=collectSnmpReport(false,false,false,{}, {oids,next->
            calls++
            assertFalse(next)
            assertTrue(oids[0].contentEquals(SnmpGet.oids[0]))
            listOf(SnmpValue(oids[0],4,"device".toByteArray()),SnmpValue(oids[1],4,"AP".toByteArray()),SnmpValue(oids[2],0x43,byteArrayOf(100)))
        })
        assertEquals(1,calls)
        assertEquals("AP",r.identity.name)
        assertEquals(100L,r.identity.uptimeTicks)
    }
    @Test fun sharedCollectorReadsSparsePortAndActualVendorValues()=runBlocking {
        val ifIndex=snmpOid(1,3,6,1,2,1,2,2,1,1)
        val air=snmpOid(1,3,6,1,4,1,41112,1,4,5,1,5)
        val ap=snmpOid(1,3,6,1,4,1,14988,1,1,1,3,1,9)
        val device=collectSnmpReport(true,false,true,{}, {oids,next->
            fun number(oid:ByteArray,tag:Int,value:Long)=SnmpValue(oid,tag,java.math.BigInteger.valueOf(value).toByteArray())
            fun string(oid:ByteArray,value:String)=SnmpValue(oid,4,value.toByteArray())
            when {
                next -> {
                    val oid=oids.single()
                    listOf(when {
                        oid.contentEquals(ifIndex)->number(ifIndex+byteArrayOf(7),2,7)
                        oid.contentEquals(air)->number(air+byteArrayOf(2),2,-63)
                        oid.contentEquals(ap)->number(ap+byteArrayOf(5),2,-108)
                        else->SnmpValue(oid,0x82,byteArrayOf())
                    })
                }
                oids[0].contentEquals(SnmpGet.oids[0])->listOf(string(oids[0],"test device"),string(oids[1],"radio"),number(oids[2],0x43,300))
                oids.size==6->listOf(string(oids[0],"ether7"),string(oids[1],"Ethernet"),number(oids[2],2,2),number(oids[3],2,1),number(oids[4],0x42,100000000),number(oids[5],0x42,100))
                oids.size==3->listOf(number(oids[0],2,453),number(oids[1],2,241),SnmpValue(oids[2],0x80,byteArrayOf()))
                oids.size==2->listOf(string(oids[0],"AirMAX"),number(oids[1],2,-95))
                oids.size==1->listOf(string(oids[0],"AP"))
                else->error("Unexpected request")
            }
        })
        assertTrue(device.portsRequested)
        assertFalse(device.portsIncomplete)
        val iface=device.ports.single()
        assertEquals(7,iface.index)
        assertEquals("ether7",iface.name)
        assertEquals(2,iface.operational)
        assertEquals(100_000_000L,iface.capacityBps)
        assertNull(iface.rxBps)
        val health=checkNotNull(device.diagnostics)
        assertEquals(45.3,health.temperatureC!!,0.001)
        assertEquals(24.1,health.voltageV!!,0.001)
        val radio=health.radios.single{it.vendor=="Ubiquiti"}
        assertEquals(-63,radio.signalDbm)
        assertEquals(-95,radio.noiseDbm)
        val apRadio=health.radios.single{it.vendor=="MikroTik AP"}
        assertNull(apRadio.signalDbm)
        assertEquals(-108,apRadio.noiseDbm)
    }

    @Test fun emptyIdentityIsNotConfirmedRead()=runBlocking {
        val thrown=runCatching{collectSnmpReport(false,false,false,{}, {oids,_->oids.map{SnmpValue(it,0x80,byteArrayOf())}})}.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
    }

    @Test fun missingOptionalFieldsRemainUnknown()=runBlocking {
        val r=collectSnmpReport(true,false,true,{}, {oids,next->
            if(next)oids.map{SnmpValue(it,0x82,byteArrayOf())}
            else if(oids[0].contentEquals(SnmpGet.oids[0]))listOf(SnmpValue(oids[0],4,"device".toByteArray()),
                SnmpValue(oids[1],4,byteArrayOf()),SnmpValue(oids[2],0x80,byteArrayOf()))
            else oids.map{SnmpValue(it,0x80,byteArrayOf())}
        })
        assertTrue(r.portsIncomplete)
        assertNull(r.identity.uptimeTicks)
        assertNull(r.diagnostics!!.temperatureC)
        assertNull(r.diagnostics!!.voltageV)
        assertTrue(r.diagnostics!!.partial)
    }
}
