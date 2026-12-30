package com.ispmanager.app.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray

internal object BackupGate {
    private val lock=Mutex()
    suspend fun exclusive(work:suspend ()->Unit):Boolean {
        if(!lock.tryLock())return false
        try { currentCoroutineContext().ensureActive(); work(); return true }
        finally { lock.unlock() }
    }
}

internal enum class RestoreOutcome { ACCEPTED, REJECTED, UNKNOWN }

internal suspend fun requestRestore(current:()->Boolean,load:suspend ()->Unit):RestoreOutcome {
    currentCoroutineContext().ensureActive()
    check(current())
    return try { load(); RestoreOutcome.ACCEPTED }
    catch(_:RouterUnreachable){RestoreOutcome.UNKNOWN}
    catch(e:RouterException){if(e.code in 400..499 && e.code!=408)RestoreOutcome.REJECTED else RestoreOutcome.UNKNOWN}
}

internal fun stagedBackupMatches(files:JSONArray,name:String,expected:Long):Boolean {
    if(expected<=0 || files.length()!=1)return false
    val item=files.optJSONObject(0) ?: return false
    return item.optString("name")==name && item.optString("size").toLongOrNull()==expected
}

internal fun backupPairExists(files:List<RouterFile>,name:String)=listOf(".backup",".rsc").all { ext ->
    files.singleOrNull{it.name==name+ext}?.let{it.sizeBytes>0}==true
}

// Ignore unrelated files, incomplete pairs and ambiguous names. Keep seven complete sets.
internal fun expiredAutoBackups(files:List<RouterFile>):List<RouterFile> {
    val pattern=Regex("""isp-auto-[0-9]{8}-[0-9]{4}([0-9]{2})?\.(backup|rsc)""")
    val format=java.time.format.DateTimeFormatter.ofPattern("uuuuMMdd-HHmm[ss]",java.util.Locale.ROOT)
        .withResolverStyle(java.time.format.ResolverStyle.STRICT)
    return files.filter{pattern.matches(it.name) && runCatching {
        java.time.LocalDateTime.parse(it.name.removePrefix("isp-auto-").substringBeforeLast('.'),format)
    }.isSuccess}.groupBy{it.name.substringBeforeLast('.')}
        .filter { (base,pair)-> backupPairExists(pair,base) && pair.all{it.id.isNotBlank()} }
        .toSortedMap(reverseOrder()).values.drop(7).flatten()
}


// A snapshot identifies the file, not just the name or the size.
internal fun validBackupBase(name:String)=name.matches(Regex("[A-Za-z0-9_-]{1,100}"))
internal fun validBackupId(id:String)=id.matches(Regex("[*][a-fA-F0-9]+"))
internal fun exactBackupPair(files:List<RouterFile>,name:String):List<RouterFile>? {
    if(!validBackupBase(name))return null
    val pair=listOf(".backup",".rsc").map{ext->files.singleOrNull{it.name==name+ext} ?: return null}
    return pair.takeIf{it.all{f->f.sizeBytes>0 && validBackupId(f.id)} && it.map{f->f.id}.distinct().size==2}
}

// Only pairs recorded by this app after successful readback are eligible for automatic deletion.
internal fun ownedAutoBackups(files:List<RouterFile>,known:List<RouterFile>):List<RouterFile> =
    files.filter{f->known.count{it==f}==1 && files.count{it.id==f.id}==1}
        .groupBy{it.name.substringBeforeLast('.')}.flatMap{(base,rows)->exactBackupPair(rows,base).orEmpty()}

internal fun expiredOwnedBackups(files:List<RouterFile>,known:List<RouterFile>):List<RouterFile> =
    expiredAutoBackups(ownedAutoBackups(files,known))

internal fun backupFile(o:org.json.JSONObject):RouterFile=RouterFile(
    o.optString("name"),o.optString("size").toLongOrNull() ?: 0L,
    o.optString("creation-time").ifBlank{o.optString("last-modified")},o.optString(".id"))

internal fun backupHash(text:String)=text.matches(Regex("[a-f0-9]{64}"))
internal fun backupVersion(text:String)=text.length<=80 &&
    text.matches(Regex("[0-9]+(?:[.][0-9]+){1,3}[a-zA-Z0-9.-]*(?: [(][a-zA-Z0-9 -]+[)])?"))

internal data class RestorePlan(val ticket:String,val serial:String,val router:Int,val copy:Long,
    val version:String,val size:Long,val digest:String) {
    fun matchesValidation(o:org.json.JSONObject):Boolean =
        o.optString("serial")==serial && o.optString("version")==version && o.optInt("router_id")==router &&
            o.optLong("copy_id")==copy && o.optLong("size")==size && o.optString("sha256")==digest

    companion object {
        fun parse(o:org.json.JSONObject,router:Int,copy:Long,serial:String,version:String,size:Long):RestorePlan {
            val plan=RestorePlan(o.getString("ticket"),o.getString("serial"),o.getInt("router_id"),o.getLong("copy_id"),
                o.getString("version"),o.getLong("size"),o.getString("sha256"))
            require(plan.ticket.matches(Regex("[a-f0-9]{64}")) && plan.serial==serial && serial.isNotBlank() &&
                plan.router==router && plan.copy==copy && plan.version==version && backupVersion(version) &&
                plan.size==size && size in 1L..134217728L && backupHash(plan.digest)){"Restore manifest does not match"}
            return plan
        }
    }
}

internal fun decodeBackupChunk(reply:String,expected:Int):ByteArray {
    val raw=singletonReply(reply).getString("ret").trim().filterNot{it in " \r\n\t"}
    require(raw.length==((expected+2)/3)*4 && raw.matches(Regex("[A-Za-z0-9+/]*={0,2}"))){"Backup chunk unreadable"}
    val bytes=java.util.Base64.getDecoder().decode(raw)
    require(bytes.size==expected && java.util.Base64.getEncoder().encodeToString(bytes)==raw){"Backup chunk incomplete"}
    return bytes
}

internal suspend fun verifyBackupDigest(size:Long,digest:String,current:()->Boolean,
    read:suspend (Long,Int)->String,progress:(Long)->Unit={}):Boolean {
    require(size in 1L..134217728L && backupHash(digest))
    val sha=java.security.MessageDigest.getInstance("SHA-256")
    var offset=0L
    while(offset<size){
        currentCoroutineContext().ensureActive()
        check(current()){"Restore target changed"}
        val count=minOf(32766L,size-offset).toInt()
        val data=decodeBackupChunk(read(offset,count),count)
        sha.update(data)
        offset+=count
        progress(offset)
    }
    currentCoroutineContext().ensureActive()
    check(current()){"Restore target changed"}
    return sha.digest().joinToString(""){"%02x".format(it)}==digest
}


internal data class VerifiedRestoreFile(val file:RouterFile,val plan:RestorePlan)
