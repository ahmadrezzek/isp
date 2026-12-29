package com.ispmanager.app.data
import org.junit.Test
import org.junit.Assert.*

class LocalSnmpV3Test {
    @Test fun validatesUsmCredentialByteLengths() {
        assertTrue(validSnmpV3Credentials("monitor","longauth","longpriv"))
        assertFalse(validSnmpV3Credentials("","longauth","longpriv"))
        assertFalse(validSnmpV3Credentials("a".repeat(33),"longauth","longpriv"))
        assertFalse(validSnmpV3Credentials("monitor","short","longpriv"))
        assertFalse(validSnmpV3Credentials("monitor","longauth","short"))
        assertFalse(validSnmpV3Credentials("monitor","a".repeat(129),"longpriv"))
    }
}
