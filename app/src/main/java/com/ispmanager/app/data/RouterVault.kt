package com.ispmanager.app.data

import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.*
import org.json.JSONObject

internal object RouterVault {
    private fun hash(s:String)=MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
    fun derive(email:String,password:String):String {
        val spec=PBEKeySpec(password.toCharArray(),hash("aram-tek/v1/"+email.trim().lowercase()),600000,256)
        return try { Base64.getEncoder().encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded) }
        finally { spec.clearPassword() }
    }
    private fun cipher(key:String,row:JSONObject,nonce:ByteArray?):Cipher {
        val c=Cipher.getInstance("AES/GCM/NoPadding")
        val k=SecretKeySpec(Base64.getDecoder().decode(key),"AES")
        if(nonce==null)c.init(Cipher.ENCRYPT_MODE,k) else c.init(Cipher.DECRYPT_MODE,k,GCMParameterSpec(128,nonce))
        c.updateAAD(row.getString("binding").toByteArray())
        return c
    }
    fun matches(r:JSONObject,c:RouterConn):Boolean {
        val pin=c.certFingerprint.orEmpty().replace(":","").lowercase()
        return c.useHttps && c.username=="ispapp" && c.password.isNotBlank() &&
            c.tunnelHost==r.getString("tunnel_ip") && pin.matches(Regex("[a-f0-9]{64}")) &&
            hash(pin).joinToString(""){"%02x".format(it)}==r.getString("digest") &&
            c.port in 1..65535 && c.host.matches(Regex("[A-Za-z0-9._-]{1,253}"))
    }
    fun seal(key:String,r:JSONObject,c:RouterConn):JSONObject {
        require(matches(r,c))
        val raw=JSONObject().put("name",c.name).put("host",c.host).put("port",c.port)
            .put("password",c.password).put("pin",c.certFingerprint).toString()
        val aes=cipher(key,r,null)
        require(aes.iv.size==12)
        val body=JSONObject()
        for(field in listOf("id","binding","revision"))body.put(field,r.get(field))
        return body.put("payload","v1."+Base64.getEncoder().encodeToString(aes.iv+aes.doFinal(raw.toByteArray())))
    }
    fun open(key:String,r:JSONObject):RouterConn {
        val payload=r.getString("payload")
        require(payload.startsWith("v1."))
        val bytes=Base64.getDecoder().decode(payload.substring(3))
        val raw=cipher(key,r,bytes.copyOf(12)).doFinal(bytes,12,bytes.size-12)
        val obj=JSONObject(String(raw,Charsets.UTF_8))
        val pin=obj.getString("pin").replace(":","").uppercase().chunked(2).joinToString(":")
        return RouterConn(UUID.randomUUID().toString(),obj.getString("name"),obj.getString("host"),
            obj.getInt("port"),"ispapp",obj.getString("password"),true,pin,r.getString("tunnel_ip"))
            .also { require(matches(r,it)) }
    }
}
