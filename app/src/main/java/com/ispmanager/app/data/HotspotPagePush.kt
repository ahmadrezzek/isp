package com.ispmanager.app.data

import com.jcraft.jsch.ChannelSftp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

class HotspotPushException(message: String) : Exception(message)
val HOTSPOT_PAGE_NAMES = listOf("login.html", "status.html", "logout.html")

internal fun pageDigest(text:String):String =
    java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString(""){"%02x".format(it)}

/** Backup identity is bound to the exact router settings, directory and verified old contents. */
internal data class HotspotPageBackup(val id:String,val routerKey:String,val directory:String,val hashes:Map<String,String>) {
    init {
        require(id.matches(Regex("[a-f0-9]{32}")) && routerKey.matches(Regex("[a-f0-9]{64}")))
        require(safeHotspotDirectory(directory) && hashes.isNotEmpty() &&
            hashes.keys.all{it in HOTSPOT_PAGE_NAMES} && hashes.values.all{it.matches(Regex("[a-f0-9]{64}"))})
    }
}

object HotspotPush {
    /** All existing pages must be read and backed up before any live page can be changed. */
    internal suspend fun pushHotspotPages(
        api:RouterApi,conn:RouterConn,htmlDirectory:String,pages:Map<String,String>,sshCreds:SshCreds?,
        sshSecrets:SectorSecrets?=null,prepared:(HotspotPageBackup?)->Unit
    )=withContext(Dispatchers.IO) {
        require(safeHotspotDirectory(htmlDirectory) && pages.keys==HOTSPOT_PAGE_NAMES.toSet())
        val previous=HOTSPOT_PAGE_NAMES.associateWith{api.readHotspotFile("$htmlDirectory/$it")}
        val id=java.util.UUID.randomUUID().toString().replace("-","")
        val hashes=mutableMapOf<String,String>()
        // Back up all readable existing files, verifying every completed backup.
        for((name,old) in previous){
            if(old==null)continue
            val path="$htmlDirectory/$name.$id.bak"
            require(api.readHotspotFile(path)==null){"Backup name already exists"}
            writeVerified(api,sshCreds,sshSecrets,path,null,old)
            hashes[name]=pageDigest(old)
        }
        api.ensureCurrentRoute()
        val backup=if(hashes.isEmpty())null else HotspotPageBackup(id,widgetBinding(conn),htmlDirectory,hashes)
        // Recheck the configured directory and original page snapshots before making changes.
        require(api.hotspotHtmlDirectory()==htmlDirectory){"Hotspot directory changed; refresh before publishing"}
        for((name,old) in previous)require(api.readHotspotFile("$htmlDirectory/$name")==old){"Hotspot page changed; refresh before publishing"}
        // The recovery pointer must reach durable local storage BEFORE the first live write.
        prepared(backup)
        for((name,contents) in pages)writeVerified(api,sshCreds,sshSecrets,"$htmlDirectory/$name",previous[name],contents)
    }

    /** Verify all expected backup files first; never report success for a partial restoration. */
    internal suspend fun restoreHotspotPages(
        api:RouterApi,conn:RouterConn,backup:HotspotPageBackup,sshCreds:SshCreds?,sshSecrets:SectorSecrets?=null
    )=withContext(Dispatchers.IO) {
        require(backup.routerKey==widgetBinding(conn) && api.hotspotHtmlDirectory()==backup.directory){"Backup router or directory changed"}
        val contents=backup.hashes.mapValues{(name,digest)->
            val old=api.readHotspotFile("${backup.directory}/$name.${backup.id}.bak") ?: error("Expected backup is missing")
            require(pageDigest(old)==digest){"Backup contents changed"}
            old
        }
        val previous=contents.keys.associateWith{api.readHotspotFile("${backup.directory}/$it")}
        for((name,data) in contents)writeVerified(api,sshCreds,sshSecrets,"${backup.directory}/$name",previous[name],data)
    }

    /** A lost REST response is resolved by a read. SFTP is allowed only after a verified unchanged state. */
    private suspend fun writeVerified(api:RouterApi,sshCreds:SshCreds?,sshSecrets:SectorSecrets?,path:String,before:String?,contents:String) {
        require(api.readHotspotFile(path)==before){"Router file changed before write"}
        if(before==contents)return
        try { api.writeFile(path,contents) }
        catch(e:VerifyHttps){throw e}
        catch(e:RouterTlsFailure){throw e}
        catch(e:RouterException){if(e.code in listOf(401,403))throw e}
        val after=api.readHotspotFile(path)
        if(after==contents)return
        require(after==before){"Router file write is unconfirmed; review backup before retrying"}
        if(sshCreds==null || sshSecrets==null)throw HotspotPushException("Router file write not confirmed")
        api.ensureCurrentRoute()
        sftpWrite(api.connection().host,sshCreds,sshSecrets,path,contents)
        require(api.readHotspotFile(path)==contents){"SFTP file write not confirmed; review backup"}
    }

    private fun sftpWrite(host:String,creds:SshCreds,secrets:SectorSecrets,path:String,contents:String) {
        val session=SectorSsh.openSession(host,creds,secrets)
        try {
            val channel=session.openChannel("sftp") as ChannelSftp
            channel.connect(5000)
            try {channel.put(ByteArrayInputStream(contents.toByteArray(Charsets.UTF_8)),path)}
            finally {channel.disconnect()}
        } finally {session.disconnect()}
    }
}
