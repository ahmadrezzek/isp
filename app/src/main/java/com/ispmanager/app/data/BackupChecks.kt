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
