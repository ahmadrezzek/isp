package com.ispmanager.app.data

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import org.junit.Assert.assertEquals
import org.junit.Test

class PinnedRadioKeysTest {
    @Test fun onlyStoredIdentityIsAccepted(){
        val client=JSch()
        val host="radio.invalid"
        val sample=byteArrayOf(0,0,0,11)+"ssh-ed25519".toByteArray()+byteArrayOf(0,0,0,32)+ByteArray(32){it.toByte()}
        val keys=PinnedRadioKeys(client,HostKey(host,sample).getFingerPrint(client))
        assertEquals(HostKeyRepository.OK,keys.check(host,sample))
        org.junit.Assert.assertFalse(keys.rejected)
        assertEquals(HostKeyRepository.CHANGED,keys.check(host,sample.copyOf().apply{this[lastIndex]=0}))
        assertEquals(HostKeyRepository.CHANGED,keys.check(host,byteArrayOf()))
        org.junit.Assert.assertTrue(keys.rejected)
        assertEquals(HostKeyRepository.CHANGED,PinnedRadioKeys(client,"").check(host,sample))
    }
}
