package com.ispmanager.app.data

import com.jcraft.jsch.HostKeyRepository
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

class DeviceTrustTest {
    private fun resource(name:String)=requireNotNull(javaClass.getResourceAsStream("/$name"))
    private fun cert():X509Certificate=resource("stage2-test-cert.pem").use{
        CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
    }
    private fun tls():SSLContext {
        val pem=resource("stage2-test-key.pem").bufferedReader().use{it.readText()}
        val raw=Base64.getMimeDecoder().decode(pem.replace("-----BEGIN PRIVATE KEY-----","").replace("-----END PRIVATE KEY-----",""))
        val key=KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(raw))
        val store=KeyStore.getInstance("PKCS12").apply{load(null);setKeyEntry("test",key,"test".toCharArray(),arrayOf(cert()))}
        val km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply{init(store,"test".toCharArray())}
        return SSLContext.getInstance("TLS").apply{init(km.keyManagers,null,null)}
    }
    private fun conn(port:Int, pin:String?,https:Boolean=true)=RouterConn("test","test","127.0.0.1",port,"user","test-only-password",https,pin)

    @Test fun sshKeyCheckRejectsUnknownAndChangedBeforeAuthentication(){
        val key=ByteArray(32){3};val changed=ByteArray(32){4}
        val pin=sshSha256(key)
        val unknown=StrictSshRepository(null)
        assertEquals(HostKeyRepository.NOT_INCLUDED,unknown.check("192.168.1.2",key))
        assertEquals(pin,unknown.seen)
        val trusted=StrictSshRepository(pin)
        assertEquals(HostKeyRepository.OK,trusted.check("192.168.1.2",key))
        assertEquals(HostKeyRepository.CHANGED,trusted.check("192.168.1.2",changed))
        assertEquals(sshSha256(changed),trusted.seen)
        assertEquals(HostKeyRepository.NOT_INCLUDED,StrictSshRepository("00:11:22:33:44:55:66:77:88:99:aa:bb:cc:dd:ee:ff").check("host",key))
        assertEquals(pin,canonicalSshPin(pin.removePrefix("SHA256:")))
    }

    @Test fun tlsHandshakeRejectsUnknownAndWrongPinBeforeAnyHttpRequest()=runBlocking {
        val server=MockWebServer()
        try {
            server.useHttps(tls().socketFactory,false)
            server.start(InetAddress.getByName("127.0.0.1"),0)
            val fp=PinningTrustManager.fingerprint(cert())
            val first=runCatching{RouterApi(conn(server.port,null)).systemSummary()}.exceptionOrNull()
            assertTrue(first is VerifyHttps)
            assertEquals(fp,(first as VerifyHttps).fingerprint)
            assertNull(server.takeRequest(100,TimeUnit.MILLISECONDS))
            val wrong=runCatching{RouterApi(conn(server.port,"00".repeat(32))).systemSummary()}.exceptionOrNull()
            assertTrue(wrong is VerifyHttps)
            assertTrue(runCatching{RouterApi(conn(server.port,null)).readFile("hotspot/login.html")}.exceptionOrNull() is VerifyHttps)
            assertTrue(runCatching{RouterApi(conn(server.port,null)).hotspotHtmlDirectory()}.exceptionOrNull() is VerifyHttps)
            assertNull(server.takeRequest(100,TimeUnit.MILLISECONDS))
            server.enqueue(MockResponse().setBody("""{"version":"7.24","board-name":"Test"}"""))
            assertTrue(RouterApi(conn(server.port,fp)).systemSummary().contains("7.24"))
            val request=server.takeRequest(1,TimeUnit.SECONDS)
            assertNotNull(request)
            assertTrue(request!!.getHeader("Authorization")!!.startsWith("Basic "))
            assertEquals(1,server.requestCount)
        } finally {server.shutdown()}
    }

    @Test fun plaintextRequiresExplicitApprovalAndPrivateAddress()=runBlocking {
        val server=MockWebServer()
        try {
            server.start(InetAddress.getByName("127.0.0.1"),0)
            val target=conn(server.port,null,false)
            assertTrue(runCatching{RouterApi(target).systemSummary()}.exceptionOrNull() is RouterException)
            assertEquals(0,server.requestCount)
            assertTrue(runCatching{RouterApi(target.copy(host="8.8.8.8"),allowPlainHttp=true).systemSummary()}.exceptionOrNull() is RouterException)
            server.enqueue(MockResponse().setBody("""{"version":"7.24"}"""))
            assertTrue(RouterApi(target,allowPlainHttp=true).systemSummary().contains("7.24"))
            assertEquals(1,server.requestCount)
        } finally{server.shutdown()}
    }
}
