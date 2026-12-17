package com.ispmanager.app.data

import org.junit.Assert.*
import org.junit.Test

class SetupPolicyTest {
    @Test fun localOnly(){
        listOf("192.168.99.1","10.0.0.1","172.31.1.1").forEach { assertTrue(privateSetupHost(it)) }
        listOf("149.50.231.157","172.32.1.1","192.168.1.256","010.1.2.3","10.1.2.3@host","host","").forEach {
            assertFalse(privateSetupHost(it))
        }
    }
    @Test fun bounded(){
        assertTrue(runCatching { SetupPolicy(1,100,0) }.isFailure)
        assertEquals("dns",setupReason("failure: resolving error"))
        assertEquals("certificate",setupReason("بصمة شهادة الراوتر غير مطابقة"))
        assertEquals("other",setupReason("sensitive raw text"))
    }
}
