package com.ispmanager.app.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class AccountLicenceTest {
    @Test fun signedLicencesFromAnotherAccountNeverGrantAccess(){
        val pair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val pem="-----BEGIN PUBLIC KEY-----\n"+Base64.getEncoder().encodeToString(pair.public.encoded)+"\n-----END PUBLIC KEY-----"
        val enc=Base64.getUrlEncoder().withoutPadding()
        fun signed(account:Long?,serial:String):JSONObject{
            val payload=JSONObject().put("serial",serial).put("licence_expires_at","2030-01-01T00:00:00Z")
                .put("offline_until","2030-01-01T00:00:00Z").put("tunnel_ip","10.99.0.2")
            if(account!=null)payload.put("account_id",account)
            val body=enc.encodeToString(payload.toString().toByteArray(Charsets.UTF_8))
            val signature=Signature.getInstance("Ed25519").apply{initSign(pair.private);update(body.toByteArray(Charsets.UTF_8))}.sign()
            return JSONObject().put("token",body+"."+enc.encodeToString(signature))
        }
        val list=JSONArray().put(signed(42,"OWN")).put(signed(43,"OTHER")).put(signed(null,"LEGACY"))
        assertEquals(listOf("OWN"),LicenceCheck.windows(list,pem,42).map{it.serial})
        assertEquals(listOf("OTHER"),LicenceCheck.windows(list,pem,43).map{it.serial})
        assertTrue(LicenceCheck.windows(list,pem,44).isEmpty())
        assertTrue(LicenceCheck.windows(list,pem,0).isEmpty())
        assertEquals(3,LicenceCheck.windows(list,pem).size)
    }
}
