package com.ispmanager.app.data

import org.junit.Assert.*
import org.junit.Test

class RangeUsabilityTest {
    @Test fun changedFingerprintIsNeverBatched(){
        val new=SshApproval("192.168.1.2",22,"a",null)
        val changed=SshApproval("192.168.1.3",22,"b","old")
        assertEquals(listOf(new),batchApprovals(listOf(new,changed)))
    }
    @Test fun newerUbiquitiPrefixesAreRecognised(){
        assertTrue(Oui.isUbiquiti("D0:21:F9:00:00:01"))
        assertTrue(Oui.isUbiquiti("00:15:6D:00:00:01"))
        assertFalse(Oui.isUbiquiti("00:11:22:00:00:01"))
    }
}
