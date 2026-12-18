package com.ispmanager.app.data

import com.jcraft.jsch.*
import java.io.*
import java.net.*
import java.security.MessageDigest
import java.util.Base64


enum class SetupMethod { Auto, HTTPS, HTTP, API, SSH }

internal data class WebState(val port:Int,val disabled:Boolean,val address:String)
internal interface ServiceControl : AutoCloseable {
    fun read():WebState
    fun set(disabled:Boolean,address:String)
}

// Only touch a previously disabled www service. Never widen an existing ACL.
internal class SetupBridge(private val control:ServiceControl):AutoCloseable {
    private var changed:String?=null
    fun start(source:String):Int {
        val old=control.read()
        require(old.port in 1..65535)
        if(old.disabled) {
            require(source.matches(Regex("""[0-9]{1,3}(\.[0-9]{1,3}){3}""")) && source!="0.0.0.0")
            if(old.address.isNotBlank()) throw SetupFailure(tr("Review the existing www address list in WinBox."))
            changed=source
            control.set(false,"$source/32")
            val now=control.read()
            check(!now.disabled && now.address.removeSuffix("/32")==source && now.port==old.port)
        }
        return old.port
    }
    override fun close() {
        try {
            changed?.let { source ->
                val current=control.read()
                if(current.address.removeSuffix("/32")==source) {
                    control.set(true,"")
                    val restored=control.read()
                    check(restored.disabled && restored.address.isBlank())
                } else check(current.disabled && current.address.isBlank())
            }
        } catch(e:Exception) {
            throw SetupFailure(tr("Could not confirm cleanup. Check IP > Services > www in WinBox."))
        } finally { runCatching { control.close() } }
    }
}

internal fun setupSource(host:String):String = DatagramSocket().use {
    it.connect(InetAddress.getByName(host),80)
    it.localAddress.hostAddress.orEmpty()
}

internal class ApiWire(private val input:DataInputStream,private val out:DataOutputStream) {
    fun query(vararg words:String):List<Map<String,String>> {
        for(word in words) {
            val b=word.toByteArray()
            require(b.size in 1..16383)
            if(b.size<128)out.writeByte(b.size) else out.writeShort(0x8000 or b.size)
            out.write(b)
        }
        out.writeByte(0)
        out.flush()
        val rows=mutableListOf<Map<String,String>>()
        var failed=false
        repeat(32) {
            val line=mutableListOf<String>()
            while(true) {
                val n=input.readUnsignedByte()
                if(n==0)break
                require(n<192 && line.size<64)
                val size=if(n<128)n else ((n and 63) shl 8) or input.readUnsignedByte()
                val data=ByteArray(size)
                input.readFully(data)
                line.add(String(data,Charsets.UTF_8))
            }
            when(line.firstOrNull()) {
                "!done" -> { check(!failed); return rows }
                "!empty" -> Unit
                "!trap" -> failed=true
                "!re" -> rows.add(line.drop(1).filter { it.startsWith("=") }.associate {
                    val field=it.drop(1)
                    field.substringBefore("=") to field.substringAfter("=")
                })
                else -> error("API response")
            }
        }
        error("API response limit")
    }
}

internal fun apiService(i:SetupInput):ServiceControl {
    val ms=i.policy.timeout*1000
    val socket=Socket()
    val api:ApiWire
    try {
        socket.connect(InetSocketAddress(i.host,i.httpsPort?:8728),ms)
        socket.soTimeout=ms
        api=ApiWire(DataInputStream(socket.getInputStream().buffered()),DataOutputStream(socket.getOutputStream().buffered()))
        try { api.query("/login","=name="+i.adminUser.trim(),"=password="+i.adminPassword) }
        catch(e:Exception) { throw SetupFailure(tr("API login failed. Check credentials and permissions (401).")) }
    } catch(e:Exception) { socket.close(); throw e }
    return object:ServiceControl {
        private lateinit var id:String
        override fun read():WebState {
            val row=api.query("/ip/service/print","=.proplist=.id,port,disabled,address,dynamic","?name=www").single { it["dynamic"]!="true" }
            id=row.getValue(".id")
            return WebState(row.getValue("port").toInt(),row.getValue("disabled").toBooleanStrict(),row["address"].orEmpty())
        }
        override fun set(disabled:Boolean,address:String) {
            api.query("/ip/service/set","=.id=$id","=disabled=$disabled","=address=$address")
        }
        override fun close()=socket.close()
    }
}

internal class VerifySsh(val fingerprint:String):Exception()
internal fun sshService(i:SetupInput):ServiceControl {
    val ms=i.policy.timeout*1000
    var pending:String?=null
    val j=JSch()
    j.setHostKeyRepository(object:HostKeyRepository {
        override fun check(host:String,key:ByteArray):Int {
            val fp="SHA256:"+Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(key))
            if(fp==i.sshFingerprint)return HostKeyRepository.OK
            pending=fp
            return HostKeyRepository.NOT_INCLUDED
        }
        override fun add(k:HostKey,u:UserInfo?) {}
        override fun remove(h:String,t:String?) {}
        override fun remove(h:String,t:String?,k:ByteArray?) {}
        override fun getKnownHostsRepositoryID()="ARAM-TEK"
        override fun getHostKey()=emptyArray<HostKey>()
        override fun getHostKey(h:String?,t:String?)=emptyArray<HostKey>()
    })
    val s=j.getSession(i.adminUser.trim(),i.host,i.httpsPort?:22)
    s.setConfig("StrictHostKeyChecking","yes")
    s.setConfig("PreferredAuthentications","password")
    s.setPassword(i.adminPassword)
    try { s.connect(ms) } catch(e:Exception) {
        s.disconnect()
        pending?.let { throw VerifySsh(it) }
        throw e
    }
    return object:ServiceControl {
        private fun exec(command:String):String {
            val c=s.openChannel("exec") as ChannelExec
            try {
                c.setCommand(command)
                val input=c.inputStream
                c.connect(ms)
                val until=System.nanoTime()+ms*1000000L
                while(!c.isClosed) {
                    check(System.nanoTime()<until)
                    Thread.sleep(30)
                }
                check(c.exitStatus<=0)
                return input.bufferedReader().readText().trim()
            } finally { c.disconnect() }
        }
        override fun read():WebState {
            val parts=exec(""":put ("web|" . [/ip service get www port] . "|" . [/ip service get www disabled] . "|" . [/ip service get www address] . "|end")""").split('|')
            check(parts.size==5 && parts.first()=="web" && parts.last()=="end")
            return WebState(parts[1].toInt(),parts[2].toBooleanStrict(),parts[3])
        }
        override fun set(disabled:Boolean,address:String) {
            exec("/ip service set www disabled=$disabled address=\"$address\"")
        }
        override fun close()=s.disconnect()
    }
}
