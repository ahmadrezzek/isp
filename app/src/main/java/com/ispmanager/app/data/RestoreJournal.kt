package com.ispmanager.app.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** No credentials or backup bytes are retained. A possibly dispatched reboot is never replayed. */
internal data class RestoreIntent(val serial:String,val version:String,val copy:Long,val file:String,
    val safety:String,val state:String="pending") {
    init {
        require(serial.isNotBlank() && backupVersion(version) && copy>0 &&
            file.matches(Regex("aram-restore-[0-9]+-[a-f0-9]{16}[.]backup")) &&
            safety.matches(Regex("isp-before-restore-[0-9]{8}-[0-9]{6}-[a-f0-9]{12}")) &&
            state in listOf("pending","ACCEPTED","REJECTED","UNKNOWN"))
    }
}

internal class RestoreJournal(private val context:Context,routerId:String) {
    private val fileName=context.accountFile("restore_intent_$routerId")
    private val prefs=context.getSharedPreferences(fileName,0)
    companion object {
        private val lock=Any()
        private val failed=mutableSetOf<String>()
    }
    // A fixed account-scoped name must never be written after an account switch.
    private val accountScope=context.accountFile("restore_scope")
    private fun ensureAccount(){
        check(context.accountFile("restore_scope")==accountScope){"Account changed"}
        check(fileName !in failed){"Restore journal storage failed"}
    }
    private fun commit(edit:SharedPreferences.Editor){
        ensureAccount()
        if(!edit.commit()){failed+=fileName;error("Restore journal could not be saved")}
    }
    private fun readLocked():RestoreIntent? {
        ensureAccount()
        return prefs.getString("intent",null)?.let{raw->
            val o=JSONObject(raw)
            RestoreIntent(o.getString("serial"),o.getString("version"),o.getLong("copy"),o.getString("file"),
                o.getString("safety"),o.getString("state"))
        }
    }
    fun read():RestoreIntent? = synchronized(lock){readLocked()}
    private fun save(intent:RestoreIntent)=commit(prefs.edit().putString("intent",
        JSONObject().put("serial",intent.serial).put("version",intent.version).put("copy",intent.copy)
            .put("file",intent.file).put("safety",intent.safety).put("state",intent.state).toString()))
    fun begin(intent:RestoreIntent)=synchronized(lock){
        check(intent.state=="pending" && readLocked()==null){"Review the previous restore first"}
        save(intent)
    }
    fun outcome(intent:RestoreIntent,result:RestoreOutcome)=synchronized(lock){
        check(readLocked()==intent)
        save(intent.copy(state=result.name))
    }
    fun acknowledge()=synchronized(lock){commit(prefs.edit().remove("intent"))}
}

/** Retention journal: only exact file snapshots created by this phone for this serial. */
internal class AutoBackupIndex(private val prefs:SharedPreferences,private val serial:String) {
    fun read():List<RouterFile>{
        if(prefs.getString("managedSerial",null)!=serial)return emptyList()
        val a=JSONArray(prefs.getString("managedBackups","[]"))
        return (0 until a.length()).map{i->backupFile(a.getJSONObject(i))}
            .also{require(it.size<=1000 && it.map{f->f.id}.distinct().size==it.size)}
    }
    fun save(files:List<RouterFile>){
        require(serial.isNotBlank() && files.size<=1000 && files.all{validBackupId(it.id)})
        val a=JSONArray()
        files.forEach{f->a.put(JSONObject().put("name",f.name).put("size",f.sizeBytes)
            .put("creation-time",f.created).put(".id",f.id))}
        check(prefs.edit().putString("managedSerial",serial).putString("managedBackups",a.toString()).commit()){
            "Automatic backup ownership was not saved"
        }
    }
}
