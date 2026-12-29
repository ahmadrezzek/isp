package com.ispmanager.app.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class HotspotPageSafetyTest {
    private fun server(block:(MockWebServer,RouterApi,RouterConn)->Unit) {
        val http=MockWebServer()
        http.start(InetAddress.getByName("127.0.0.1"),0)
        val c=RouterConn("test","test","127.0.0.1",http.port,"u","p",false,null)
        try { block(http,RouterApi(c,allowPlainHttp=true),c) } finally {http.shutdown()}
    }

    @Test fun missingAndUnreadableFilesAreDifferent()=server{http,api,_->
        http.enqueue(MockResponse().setBody("[]"))
        assertNull(runBlocking{api.readHotspotFile("hotspot/login.html")})
        http.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
        assertTrue(runCatching{runBlocking{api.readHotspotFile("hotspot/login.html")}}.isFailure)
        http.enqueue(MockResponse().setBody("""[{".id":"*A","name":"hotspot/login.html","size":"100"}]"""))
        http.enqueue(MockResponse().setBody("""{".id":"*A","name":"hotspot/login.html","contents":"truncated"}"""))
        assertTrue(runCatching{runBlocking{api.readHotspotFile("hotspot/login.html")}}.isFailure)
    }

    @Test fun failedReadAbortsBeforeAnyWrites()=server{http,api,c->
        http.enqueue(MockResponse().setBody("[]"))
        http.enqueue(MockResponse().setResponseCode(500).setBody("{}"))
        val pages=HOTSPOT_PAGE_NAMES.associateWith{"new"}
        assertTrue(runCatching{runBlocking{HotspotPush.pushHotspotPages(api,c,"hotspot",pages,null){error("Unexpected prepare")}}}.isFailure)
        assertEquals(2,http.requestCount)
        assertEquals(listOf("GET","GET"),List(2){http.takeRequest().method})
    }

    @Test fun unconfirmedBackupNeverReplacesLivePage()=server{http,api,c->
        http.enqueue(MockResponse().setBody("""[{".id":"*A","name":"hotspot/login.html","size":"3"}]"""))
        http.enqueue(MockResponse().setBody("""{".id":"*A","name":"hotspot/login.html","contents":"old"}"""))
        repeat(4){http.enqueue(MockResponse().setBody("[]"))} // other pages, backup absence, pre-write check
        http.enqueue(MockResponse().setBody("{}"))
        http.enqueue(MockResponse().setBody("[]")) // backup never landed
        val pages=HOTSPOT_PAGE_NAMES.associateWith{"new"}
        assertTrue(runCatching{runBlocking{HotspotPush.pushHotspotPages(api,c,"hotspot",pages,null){error("Unexpected prepare")}}}.isFailure)
        assertEquals(8,http.requestCount)
        val requests=List(8){http.takeRequest()}
        val write=requests.single{it.method=="PUT"}
        assertTrue(write.path!!.endsWith(".bak"))
    }

    @Test fun backupIsBoundToIdentityDirectoryAndContents()=server{http,api,c->
        val backup=HotspotPageBackup("a".repeat(32),widgetBinding(c.copy(host="127.0.0.2")),"hotspot",
            mapOf("login.html" to pageDigest("old")))
        assertTrue(runCatching{runBlocking{HotspotPush.restoreHotspotPages(api,c,backup,null)}}.isFailure)
        assertEquals(0,http.requestCount)
        assertFalse(safeHotspotDirectory("hotspot/../other"))
        assertFalse(safeHotspotDirectory("hotspot\\other"))
        assertTrue(safeHotspotDirectory("flash/hotspot"))
    }
}
