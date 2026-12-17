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
    @Test fun networkAndPorts(){
        assertTrue(overlapsManagementAddress("10.99.44.1/24"))
        assertTrue(overlapsManagementAddress("10.0.0.1/8"))
        assertFalse(overlapsManagementAddress("192.168.99.1/24"))
        assertFalse(overlapsManagementAddress("10.98.0.1/16"))
        assertEquals(listOf(8443,443),setupHttpsPorts(null))
        assertEquals(listOf(9443),setupHttpsPorts(9443))
        assertTrue(runCatching { setupHttpsPorts(65536) }.isFailure)
        assertEquals("network",setupReason("يوجد مسار آخر يستخدم شبكة النفق."))
        assertEquals("tlsconflict",setupReason("تعارض TLS-ID."))
    }
    @Test fun bounded(){
        assertTrue(runCatching { SetupPolicy(1,100,0) }.isFailure)
        assertEquals("dns",setupReason("failure: resolving error"))
        assertEquals("certificate",setupReason("بصمة شهادة الراوتر غير مطابقة"))
        assertEquals("other",setupReason("sensitive raw text"))
    }
}
