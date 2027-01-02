package com.ispmanager.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RouterStartupTest {
    private fun router(current: () -> Boolean = { true }, block: suspend (MockWebServer, RouterApi) -> Unit) {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val conn = RouterConn("test", "test", "127.0.0.1", server.port, "ispapp", "test", false, null)
            val api = RouterApi(conn, readSeconds = 12, routeCurrent = current, allowPlainHttp = true)
            runBlocking { block(server, api) }
        } finally { server.shutdown() }
    }

    private fun service(port: Int, limit: Int, id: String = "*3") =
        """{".id":"$id","name":"www-ssl","dynamic":"false","port":"$port","max-sessions":"$limit"}"""

    private val connection = """{".id":"*F","name":"www-ssl","dynamic":"true","max-sessions":"0"}"""

    @Test fun raisesOnlyStaticServiceAndReadsItBack() = router { server, api ->
        server.enqueue(MockResponse().setBody("[$connection,${service(server.port, 4)}]"))
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setBody("[${service(server.port, 20)},$connection]"))
        assertEquals(20, api.raiseRestSessionLimit())
        assertEquals("GET", server.takeRequest().method)
        val write = server.takeRequest()
        assertEquals("PATCH", write.method)
        assertEquals("/rest/ip/service/*3", write.path)
        val body = JSONObject(write.body.readUtf8())
        assertEquals(1, body.length())
        assertEquals("20", body.getString("max-sessions"))
        assertEquals("GET", server.takeRequest().method)
    }

    @Test fun skipsHigherLimitsAndRejectsAmbiguousRowsOrWrongPorts() = router { server, api ->
        for (limit in listOf(20, 40)) {
            server.enqueue(MockResponse().setBody("[${service(server.port, limit)}]"))
            assertEquals(limit, api.raiseRestSessionLimit())
        }
        val row = service(server.port, 5)
        for (bad in listOf(connection, "$row,$row", service(0, 8), service(server.port, 0),
            service(server.port, 2, "../bad"), row.replace("\"false\"", "\"yes\""))) {
            server.enqueue(MockResponse().setBody("[$bad]"))
            assertTrue(runCatching { api.raiseRestSessionLimit() }.isFailure)
        }
        repeat(server.requestCount) { assertEquals("GET", server.takeRequest().method) }
    }

    @Test fun anUnconfirmedWriteDoesNotReportSuccessOrRetry() = router { server, api ->
        val old = "[${service(server.port, 3)}]"
        server.enqueue(MockResponse().setBody(old))
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setBody(old))
        assertTrue(runCatching { api.raiseRestSessionLimit() }.isFailure)
        assertEquals(3, server.requestCount)
    }

    @Test fun setupRaisesLowLimitButPreservesHigherOrUnsupportedSettings() = router { server, api ->
        for (limit in listOf(3, 20, 50, null)) {
            val static = JSONObject(service(server.port, limit ?: 0))
            if (limit == null) static.remove("max-sessions")
            server.enqueue(MockResponse().setBody("[$connection,$static]"))
            server.enqueue(MockResponse().setBody("{}"))
            api.enableRestOverTls("cert", 8443)
            assertEquals("GET", server.takeRequest().method)
            val patch = server.takeRequest()
            assertEquals("/rest/ip/service/*3", patch.path)
            val body = JSONObject(patch.body.readUtf8())
            assertEquals("cert", body.getString("certificate"))
            assertEquals("8443", body.getString("port"))
            if (limit == 3) assertEquals("20", body.getString("max-sessions"))
            else assertFalse(body.has("max-sessions"))
        }
    }

    @Test fun readsOverlapAndSubscribersArePublishedBeforeOptionalReplies() = router { server, api ->
        val started = CountDownLatch(5)
        val published = CountDownLatch(1)
        val archive = BillingArchive(paymentSubject("","alice"), "2025-02=P")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                started.countDown()
                if (!started.await(6, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                val url = requireNotNull(request.requestUrl)
                val props = url.queryParameter(".proplist") ?: return MockResponse().setResponseCode(400)
                return when (url.encodedPath) {
                    "/rest/ppp/secret" -> {
                        if ("password" in props) return MockResponse().setResponseCode(400)
                        MockResponse().setBody("""[{".id":"*1","name":"alice","profile":"home","disabled":"false","comment":"A | fee:1 | aram-arc:${archive.ref}"}]""")
                    }
                    "/rest/ppp/active" -> MockResponse().setBody("""[{"name":"alice","address":"10.0.0.2","uptime":"2h"}]""")
                    "/rest/ppp/profile" -> MockResponse().setBody("""[{".id":"*2","name":"home","comment":"price:15"}]""")
                    else -> {
                        if (!published.await(6, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                        if (url.encodedPath == "/rest/tool/netwatch") MockResponse().setResponseCode(403)
                        else MockResponse().setBody("[]")
                    }
                }
            }
        }
        val extras = api.readRouterSnapshot({ refs ->
            assertEquals(setOf(archive.ref), refs)
            mapOf(archive.ref to archive)
        }) { _, rows ->
            published.countDown()
            val s = rows.single()
            assertTrue(s.online)
            assertEquals("10.0.0.2", s.address)
            assertEquals(15.0, s.info.fee!!, 0.0)
            assertEquals(true, s.info.isPaid(2025, 2))
            assertFalse(s.historyMissing)
        }
        assertEquals(5, server.requestCount)
        assertNull(extras.watches)
        assertTrue(requireNotNull(extras.queues).isEmpty())
    }

    @Test fun routeChangeDuringArchiveReadPreventsPublication() {
        val current = AtomicBoolean(true)
        router(current::get) { server, api ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody(
                    if (request.requestUrl?.encodedPath == "/rest/ppp/secret")
                        """[{".id":"*1","name":"a","disabled":"false","comment":"aram-arc:${"a".repeat(32)}"}]"""
                    else "[]"
                )
            }
            val result = runCatching {
                api.readRouterSnapshot({ current.set(false); emptyMap() }) { _, _ -> fail("Stale publication") }
            }
            assertTrue(result.exceptionOrNull() is CancellationException)
        }
    }

    @Test fun invalidSubscriberRowsCannotPublish() = router { server, api ->
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(
                if (request.requestUrl?.encodedPath == "/rest/ppp/secret") """[{"name":"a"}]""" else "[]"
            )
        }
        val result = runCatching {
            api.readRouterSnapshot({ emptyMap() }) { _, _ -> fail("Invalid publication") }
        }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }
}
