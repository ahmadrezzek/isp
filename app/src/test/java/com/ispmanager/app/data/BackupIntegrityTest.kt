package com.ispmanager.app.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Base64

class BackupIntegrityTest {
    private val version="7.24.1 (stable)"
    private val serial="ROUTER123"
    private val fileName="aram-restore-7-1234567890abcdef.backup"
    private fun sha(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
    private fun encoded(bytes:ByteArray)=JSONObject().put("ret",Base64.getEncoder().encodeToString(bytes)).toString()
    private val manifest=JSONObject().put("ticket","a".repeat(64)).put("router_id",1).put("copy_id",7)
        .put("serial",serial).put("version",version).put("size",4).put("sha256",sha(byteArrayOf(1,2,3,4)))

    @Test fun manifestRequiresExactVersionIdentityAndHash(){
        val plan=RestorePlan.parse(manifest,1,7,serial,version,4)
        assertTrue(plan.matchesValidation(manifest))
        assertFalse(plan.matchesValidation(JSONObject(manifest.toString()).put("sha256","0".repeat(64))))
        for((key,value) in listOf("router_id" to 2,"copy_id" to 8,"serial" to "OTHER",
            "version" to "7.25 (stable)","size" to 5,"sha256" to "bad","ticket" to "bad")){
            val changed=JSONObject(manifest.toString()).put(key,value)
            assertTrue(runCatching{RestorePlan.parse(changed,1,7,serial,version,4)}.isFailure)
        }
    }

    @Test fun chunkVerificationChecksEveryByteAndRejectsSameSizeCorruption()=runBlocking {
        val bytes=ByteArray(70_000){(it%251).toByte()}
        val offsets=mutableListOf<Long>()
        assertTrue(verifyBackupDigest(bytes.size.toLong(),sha(bytes),{true},{off,count->
            offsets+=off
            encoded(bytes.copyOfRange(off.toInt(),off.toInt()+count))
        }))
        assertEquals(listOf(0L,32766L,65532L),offsets)
        assertFalse(verifyBackupDigest(bytes.size.toLong(),sha(bytes),{true},{off,count->
            val part=bytes.copyOfRange(off.toInt(),off.toInt()+count)
            if(off==32766L)part[0]=0
            encoded(part)
        }))
        assertTrue(runCatching{decodeBackupChunk("""{"ret":"RouterOS error"}""",4)}.isFailure)
        assertTrue(runCatching{decodeBackupChunk("""{"ret":"YQ"}""",1)}.isFailure)
        assertTrue(runCatching{verifyBackupDigest(4,sha(byteArrayOf(1,2,3,4)),{false},{_,_->error("must not read")})}.isFailure)
    }

    @Test fun onlyExactRecordedAutoBackupPairsCanBePruned(){
        val pairs=(1..9).flatMap{i->listOf(RouterFile("isp-auto-2026010$i-120000.backup",100,"date","*"+(i*2).toString(16)),
            RouterFile("isp-auto-2026010$i-120000.rsc",30,"date","*"+(i*2+1).toString(16)))}
        val unowned=pairs.take(2)
        assertEquals(emptyList<RouterFile>(),expiredOwnedBackups(pairs,pairs.drop(4)))
        assertEquals(pairs.slice(2..3),expiredOwnedBackups(pairs,pairs.drop(2)))
        val changed=pairs.map{if(it==pairs[2])it.copy(sizeBytes=101) else it}
        assertEquals(emptyList<RouterFile>(),expiredOwnedBackups(changed,pairs.drop(2)))
        assertNull(exactBackupPair(unowned.map{it.copy(id="bad")},unowned.first().name.substringBeforeLast('.')))
    }

    private fun server(block:(MockWebServer,RouterApi)->Unit){
        val http=MockWebServer();http.start(InetAddress.getByName("127.0.0.1"),0)
        try{block(http,RouterApi(RouterConn("test","test","127.0.0.1",http.port,"u","p",false,null),allowPlainHttp=true))}
        finally{http.shutdown()}
    }
    private fun info(name:String,size:Int,id:String="*A")=JSONArray().put(JSONObject().put("name",name).put("size",size)
        .put(".id",id).put("creation-time","date")).toString()

    @Test fun createDoesNotOverwriteExistingFileOrExportAfterUnconfirmedBinary()=server{http,api->
        http.enqueue(MockResponse().setBody(info("isp-app-test.backup",10)))
        assertTrue(runCatching{runBlocking{api.createBackup("isp-app-test")}}.isFailure)
        assertEquals(1,http.requestCount)
        repeat(2){http.enqueue(MockResponse().setBody("[]"))}
        http.enqueue(MockResponse().setBody("{}"))
        http.enqueue(MockResponse().setBody("[]"))
        assertTrue(runCatching{runBlocking{api.createBackup("isp-app-test")}}.isFailure)
        assertEquals(5,http.requestCount)
        val reqs=List(5){http.takeRequest()}
        assertEquals(1,reqs.count{it.method=="POST"})
        assertEquals("/rest/system/backup/save",reqs.single{it.method=="POST"}.path)
    }

    @Test fun stagedBackupWithMatchingSizeButDifferentBytesIsNotAccepted()=server{http,api->
        val plan=RestorePlan.parse(manifest,1,7,serial,version,4)
        http.enqueue(MockResponse().setBody("[]"))
        http.enqueue(MockResponse().setBody("{}"))
        http.enqueue(MockResponse().setBody(info(fileName,4)))
        http.enqueue(MockResponse().setBody(encoded(byteArrayOf(1,2,3,5))))
        assertTrue(runCatching{runBlocking{api.stageRestoreFile(fileName,plan,{true},{})}}.isFailure)
        assertEquals(4,http.requestCount)
        val reqs=List(4){http.takeRequest()}
        assertTrue(reqs.none{it.path.orEmpty().contains("/system/backup/load")})
        assertTrue(reqs.last().body.readUtf8().contains("from=raw to=base64"))
    }

    @Test fun retentionRechecksLivePairBeforeDeleting()=server{http,api->
        val pair=listOf(RouterFile("isp-auto-20260101-120000.backup",10,"date","*A"),
            RouterFile("isp-auto-20260101-120000.rsc",20,"date","*B"))
        http.enqueue(MockResponse().setBody(info(pair.first().name,999)))
        assertTrue(runCatching{runBlocking{api.deleteOwnedAutoBackup(pair)}}.isFailure)
        assertEquals(1,http.requestCount)
        assertEquals("GET",http.takeRequest().method)
    }
}
