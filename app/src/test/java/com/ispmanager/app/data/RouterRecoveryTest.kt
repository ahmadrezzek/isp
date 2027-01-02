package com.ispmanager.app.data

import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

class RouterRecoveryTest {
    private fun router(test: suspend (MockWebServer, RouterConn) -> Unit) {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val c = RouterConn("id", "test", "127.0.0.1", server.port, "test", "test", false, null)
        try { runBlocking { test(server, c) } } finally { server.shutdown() }
    }
    private fun drop() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    @Test fun droppedReadReconnectsOnceOnANewSocket() = router { server, c ->
        server.enqueue(drop())
        server.enqueue(MockResponse().setBody("[]"))
        val api = RouterApi(c, allowPlainHttp = true)
        assertEquals("[]", api.call("GET", "/ppp/active"))
        assertEquals(2, server.requestCount)
        repeat(2) {
            val req = server.takeRequest()
            assertEquals("GET", req.method)
            assertEquals("/rest/ppp/active", req.path)
            assertEquals(0, req.sequenceNumber)
        }
    }

    @Test fun retryIsBoundedAndProbeCanOptOut() = router { server, c ->
        repeat(3) { server.enqueue(drop()) }
        val api = RouterApi(c, allowPlainHttp = true)
        assertTrue(runCatching { api.call("GET", "/system/resource") }.exceptionOrNull() is RouterUnreachable)
        assertEquals(2, server.requestCount)
        val probe = RouterApi(c, allowPlainHttp = true, retryReads = false)
        assertTrue(runCatching { probe.call("GET", "/system/resource") }.exceptionOrNull() is RouterUnreachable)
        assertEquals(3, server.requestCount)
    }

    @Test fun droppedMutationIsNeverReplayed() = router { server, c ->
        val api = RouterApi(c, allowPlainHttp = true)
        for (method in listOf("PATCH", "PUT", "POST", "DELETE")) {
            server.enqueue(drop())
            val err = runCatching { api.call(method, "/ppp/secret/*1") }.exceptionOrNull()
            assertTrue(err is RouterUnreachable)
            assertEquals(method, server.takeRequest().method)
        }
        assertEquals(4, server.requestCount)
    }

    @Test fun permissionOrHttpFailureDoesNotTriggerTransportReplay() = router { server, c ->
        val api = RouterApi(c, allowPlainHttp = true)
        for (code in listOf(400, 401, 403, 429, 500)) {
            server.enqueue(MockResponse().setResponseCode(code))
            val err = runCatching { api.call("GET", "/system/resource") }.exceptionOrNull()
            assertEquals(code, (err as RouterException).code)
        }
        assertEquals(5, server.requestCount)
    }

    @Test fun noRetryAfterRouteChange() = router { server, c ->
        val current = AtomicBoolean(true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                current.set(false)
                return drop()
            }
        }
        val api = RouterApi(c, routeCurrent = current::get, allowPlainHttp = true)
        assertTrue(runCatching { api.call("GET", "/system/resource") }.exceptionOrNull() is CancellationException)
        assertEquals(1, server.requestCount)
    }

    @Test fun clientsShareFiveRequestSlotsAndReleaseThem() = router { server, c ->
        val firstFive = CountDownLatch(5)
        val overflow = CountDownLatch(1)
        val release = CountDownLatch(1)
        val active = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (active.incrementAndGet() > 5) overflow.countDown()
                firstFive.countDown()
                try { release.await(10, TimeUnit.SECONDS) } finally { active.decrementAndGet() }
                return MockResponse().setBody("[]")
            }
        }
        val clients = List(3) { RouterApi(c, allowPlainHttp = true) }
        coroutineScope {
            val reads = List(12) { idx ->
                async(Dispatchers.IO) { clients[idx % clients.size].call("GET", "/ppp/active") }
            }
            try {
                assertTrue(firstFive.await(6, TimeUnit.SECONDS))
                assertFalse(overflow.await(350, TimeUnit.MILLISECONDS))
            } finally { release.countDown() }
            assertEquals(12, reads.awaitAll().size)
            assertEquals(12, server.requestCount)
        }
    }
}
