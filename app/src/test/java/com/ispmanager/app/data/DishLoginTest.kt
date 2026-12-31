package com.ispmanager.app.data

import com.jcraft.jsch.HostKeyRepository
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class DishLoginTest {
    private val host = "192.168.48.5"
    private val key = ByteArray(32) { 1 }
    private val replacement = ByteArray(32) { 2 }
    private val router = RouterConn("a", "office", "192.168.1.1", 8443, "test", "", true, "ab".repeat(32), "10.99.1.2")

    @Test fun firstLocalLoginSavesOnceAndContinuesInTheSameHandshake() {
        val saved = mutableListOf<String>()
        val repo = StrictSshRepository(null, rememberFirst = { saved.add(it) })
        assertEquals(HostKeyRepository.OK, repo.check(host, key))
        assertEquals(HostKeyRepository.OK, repo.check(host, key))
        assertEquals(HostKeyRepository.CHANGED, repo.check(host, replacement))
        assertEquals(listOf(sshSha256(key)), saved)
        assertEquals(HostKeyRepository.OK, StrictSshRepository(saved.single()).check(host, key))
        assertEquals(HostKeyRepository.NOT_INCLUDED, StrictSshRepository(null).check(host, key))
    }

    @Test fun storedAndLegacyIdentitiesCannotBeReplacedByFirstLogin() {
        val changed = StrictSshRepository(sshSha256(key), rememberFirst = { error("must not save") })
        assertEquals(HostKeyRepository.CHANGED, changed.check(host, replacement))
        val legacy = StrictSshRepository("00:11:22", rememberFirst = { error("must not save") })
        assertEquals(HostKeyRepository.NOT_INCLUDED, legacy.check(host, key))
    }

    @Test fun failedSaveOrChangedNetworkStopsAuthentication() {
        val repo = StrictSshRepository(null, rememberFirst = { false })
        assertEquals(HostKeyRepository.NOT_INCLUDED, repo.check(host, key))
        assertNull(repo.pin)
        for (pin in listOf(null, sshSha256(key))) {
            val lost = StrictSshRepository(pin, checkRoute = { throw IOException() },
                rememberFirst = { error("must not save") })
            assertTrue(runCatching { lost.check(host, key) }.exceptionOrNull() is IOException)
            assertNull(lost.seen)
        }
    }

    @Test fun onlyPrivateReceiverAddressesOnTheLocalRouterAreEligible() {
        listOf(host, "172.16.2.3", "10.0.0.4").forEach { assertTrue(localDishAddress(it, router)) }
        listOf(router.host, "10.99.2.7", "localhost", "127.0.0.1", "8.8.8.8",
            "192.168.1.256", "192.168.01.2", " $host").forEach { assertFalse(localDishAddress(it, router)) }
        assertFalse(localDishAddress(host, router.copy(useHttps = false)))
        assertFalse(localDishAddress(host, router.copy(certFingerprint = null)))
        assertFalse(localDishAddress(host, router.copy(host = router.tunnelHost!!)))
    }
}
