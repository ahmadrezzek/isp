package com.ispmanager.app.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal fun singletonReply(raw:String):JSONObject {
    val text=raw.trim()
    if(!text.startsWith("["))return JSONObject(text)
    val rows=JSONArray(text)
    if(rows.length()!=1)throw JSONException("Expected a single RouterOS record")
    return rows.getJSONObject(0)
}

// Only these read-only singleton menus have a /print fallback. Never retry writes.
internal suspend fun setupRead(path:String, request:suspend (String,String)->String):JSONObject {
    require(path in setOf("/system/resource","/system/clock","/ip/service/webserver","/certificate/settings"))
    val raw=try{request("GET",path)}catch(e:RouterException){
        if(e.code!=500)throw e
        try{request("POST","$path/print")}catch(second:RouterException){
            if(second is RouterUnreachable || second.code in listOf(401,403))throw second
            throw e
        }
    }
    return try{singletonReply(raw)}catch(_:JSONException){throw SetupFailure("REST $path · "+tr("Request failed"))}
}

internal suspend fun RouterApi.setupRead(path:String)=setupRead(path){method,menu->call(method,menu)}

internal fun legacyTrust(version:String,settings:JSONObject):Boolean =
    RouterSetup.versionAtLeast(version,7,19) && !RouterSetup.versionAtLeast(version,7,21) &&
        settings.optString("builtin-trust-anchors")=="not-trusted"

internal fun setupEndpoint(path:String):String = when(path.substringBefore('?').removeSuffix("/print")){
    "/system/resource" -> "REST /system/resource"
    "/system/clock" -> "REST /system/clock"
    "/ip/service/webserver" -> "REST /ip/service/webserver"
    "/certificate/import" -> "REST /certificate/import"
    "/certificate" -> "REST /certificate"
    "/file" -> "REST /file"
    "/tool/fetch" -> "REST /tool/fetch"
    else -> "REST"
}
