package com.ispmanager.app.data
import org.json.JSONObject
class RouterVaultTest {
 @org.junit.Test fun encryptedRoundTrip(){
 val k=RouterVault.derive("Test@a","secret")
 val r=JSONObject().put("binding","one").put("id",1).put("revision","").put("tunnel_ip","10.99.0.2").put("digest","ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb")
 val c=RouterConn("1","اسم","192.168.2.1",8443,"ispapp","xyz",true,"AA:".repeat(31)+"AA","10.99.0.2")
 r.put("payload",RouterVault.seal(k,r,c).getString("payload"))
 check(RouterVault.open(RouterVault.derive("test@a","secret"),r).copy(id="1")==c)
 check(runCatching {RouterVault.seal(k,r,c.copy(username="admin"))}.isFailure)
 check(runCatching {RouterVault.open(RouterVault.derive("test@a","wrong"),r)}.isFailure)
 check(runCatching {RouterVault.open(k,r.put("binding","two"))}.isFailure)
 check(runCatching {RouterVault.open(k,r.put("binding","one").put("digest","bad"))}.isFailure)
 }
}
