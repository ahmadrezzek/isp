package com.ispmanager.app.data

import org.junit.Assert.*
import org.junit.Test
import java.io.*

class SetupBridgeTest {
    private class Fake(var state:WebState):ServiceControl {
        var writes=0
        var closed=false
        override fun read()=state
        override fun set(disabled:Boolean,address:String) {
            writes++
            state=state.copy(disabled=disabled,address=address)
        }
        override fun close(){ closed=true }
    }
    @Test fun disabledRestoredOnError(){
        val old=WebState(8080,true,"")
        val f=Fake(old)
        val bridge=SetupBridge(f)
        try {
            assertEquals(8080,bridge.start("192.168.1.2"))
            assertEquals(WebState(8080,false,"192.168.1.2/32"),f.state)
        } finally { bridge.close() }
        assertEquals(old,f.state)
        assertTrue(f.closed)
    }
    @Test fun existingServiceUntouched(){
        val f=Fake(WebState(8081,false,"10.0.0.0/8"))
        SetupBridge(f).use { assertEquals(8081,it.start("10.1.1.1")) }
        assertEquals(0,f.writes)
    }
    @Test fun preserveAcl(){
        val f=Fake(WebState(80,true,"10.0.0.0/8"))
        assertThrows(SetupFailure::class.java){ SetupBridge(f).use { it.start("10.1.1.1") } }
        assertEquals(0,f.writes)
    }
    @Test fun concurrentChange(){
        val f=Fake(WebState(80,true,""))
        val bridge=SetupBridge(f)
        bridge.start("10.1.1.1")
        f.state=f.state.copy(address="10.1.1.2/32")
        assertThrows(SetupFailure::class.java){ bridge.close() }
        assertEquals(1,f.writes)
        assertTrue(f.closed)
    }
    private fun wire(vararg words:String):ApiWire {
        val b=ByteArrayOutputStream()
        for(w in words){b.write(w.length);b.write(w.toByteArray())}
        return ApiWire(DataInputStream(b.toByteArray().inputStream()),DataOutputStream(ByteArrayOutputStream()))
    }
    @Test fun apiRead(){
        assertEquals("8080",wire("!re","=port=8080","","!done","").query("/ip/service/print").single()["port"])
    }
    @Test fun apiEmpty(){
        assertTrue(wire("!empty","","!done","").query("/ip/service/set").isEmpty())
    }
    @Test fun apiTrap(){
        assertThrows(IllegalStateException::class.java){wire("!trap","","!done","").query("/login")}
    }
}
