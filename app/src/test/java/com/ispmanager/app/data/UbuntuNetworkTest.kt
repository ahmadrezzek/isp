package com.ispmanager.app.data

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.net.InetAddress
import java.util.Collections
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UbuntuNetworkTest {
    @Test fun dnsUsesSubscribersOnly() {
        assertEquals("ether2", Addons.gatewayInterface("192.0.2.1%ether2", "192.0.2.1"))
        assertEquals("pppoe-out1", Addons.gatewayInterface("", "pppoe-out1"))
        assertNull(Addons.gatewayInterface("", "192.0.2.1"))
        for (protocol in listOf("udp", "tcp")) {
            val matcher = Addons.forceDnsRule(protocol).toMap()
            assertEquals("ARAMTEK-DNS-CLIENTS", matcher["src-address-list"])
            assertTrue(matcher.keys.none { it.contains("interface") })
            assertFalse(matcher.containsKey("in-interface-list"))
        }
    }

    @Test fun limitedCardsOnly() {
        assertFalse(Addons.limitedCard(""))
        assertFalse(Addons.limitedCard("0/0"))
        assertTrue(Addons.limitedCard("512k/2M 1M/4M"))
        assertTrue(Addons.limitedCard("0/5M"))
    }

    @Test fun deviceThroughHub() {
        val source = TempOpen.openSource("test77","192.168.1.20",443,24567,15,"10.99.200.2","10.99.0.2")
        assertTrue(source.contains("dst-address=10.99.0.2"))
        assertTrue(source.contains("to-addresses=192.168.1.20 to-ports=443"))
        assertEquals(3, source.lines().count { it.contains("src-address=10.99.200.2/32") })
        assertTrue("policy" in RouterSetup.BASE_POLICIES)
        assertFalse("reboot" in RouterSetup.BASE_POLICIES)
    }

    private fun exercise(acceptChange: Boolean) {
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val http = MockWebServer()
        http.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore('?').removePrefix("/rest")
                val method = request.method.orEmpty()
                val body = request.body.readUtf8()
                calls.add("$method $path $body")
                val enabled = !acceptChange || calls.none { it.startsWith("PATCH /ip/hotspot/profile/") }
                val response = when {
                    method != "GET" -> "{}"
                    path == "/ip/hotspot/profile" -> """[{".id":"*9","name":"custom","install-hotspot-queue":"$enabled"}]"""
                    path == "/ip/hotspot/user/profile" -> """[{".id":"*1","rate-limit":"2M/4M"},{".id":"*2","rate-limit":""}]"""
                    else -> "[]"
                }
                return MockResponse().setResponseCode(200).setBody(response)
            }
        }
        http.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val api=RouterApi(RouterConn("test","test","127.0.0.1",http.port,"u","p",false,null),allowPlainHttp=true)
            val result=runCatching { runBlocking { api.placeCardQueuesLast() } }
            assertEquals(acceptChange,result.isSuccess)
            assertTrue(calls.none { it.contains("/ppp/") })
            val updates=calls.filter { it.startsWith("PATCH ") }
            assertEquals(if (acceptChange) 2 else 1,updates.size)
            assertEquals("no",JSONObject(updates.first().substringAfter("*9 ")).getString("install-hotspot-queue"))
            if (acceptChange) {
                assertTrue(updates.last().startsWith("PATCH /ip/hotspot/user/profile/*1 "))
                assertEquals("bottom",JSONObject(updates.last().substringAfter("*1 ")).getString("insert-queue-before"))
            }
        } finally { http.shutdown() }
    }
    @Test fun queueDisabledBeforeCardChange() = exercise(true)
    @Test fun noChangeWhenServerQueueRemainsEnabled() = exercise(false)
}
