package com.ispmanager.app.data

import org.junit.Test
import org.junit.Assert.*

class EnrollmentSignatureTest {
    @Test fun verifyServerVector(){
        val pem="-----BEGIN PUBLIC KEY-----\nMCowBQYDK2VwAyEAIRxiRBTW2GhDejMuUxHlFnk0MW/ubYB2AgDtZEGY5Ec=\n-----END PUBLIC KEY-----\n"
        val sig="vO1X7R5nC-gJYH_I_MA1zTOxQMM7r_h9UYo8o2RvZ5pbB2haPIkvJXqoZPzxoN2x4FtHp46SsoJWBUA1ORGVAQ"
        val challenge="a".repeat(32)
        assertTrue(LicenceCheck.verifyEnrollment("demo",9,challenge,sig,pem))
        assertFalse(LicenceCheck.verifyEnrollment("demo!",9,challenge,sig,pem))
        assertFalse(LicenceCheck.verifyEnrollment("demo",8,challenge,sig,pem))
        assertFalse(LicenceCheck.verifyEnrollment("demo",9,"b".repeat(32),sig,pem))
    }
}
