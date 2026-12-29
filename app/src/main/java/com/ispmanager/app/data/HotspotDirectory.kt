package com.ispmanager.app.data

import org.json.JSONObject

/**
 * The pure resolution logic behind [RouterApi.hotspotHtmlDirectory], split out so it can be
 * unit-tested without a router: given the router's `/ip/hotspot` servers (each with `disabled`
 * and `profile`) and `/ip/hotspot/profile` entries (each with `name`, `html-directory`,
 * `html-directory-override`), returns the one directory every enabled server resolves to, or
 * null when there is no single safe answer (see [RouterApi.hotspotHtmlDirectory] for why).
 */
fun resolveHotspotHtmlDirectory(servers: List<JSONObject>, profiles: List<JSONObject>): String? {
    val enabled = servers.filter { it.optString("disabled") != "true" }
    if (enabled.isEmpty()) return null
    val directories = mutableSetOf<String>()
    for (server in enabled) {
        val profileName = server.optString("profile").ifBlank { "default" }
        val profile = profiles.singleOrNull { it.optString("name") == profileName } ?: return null
        val override = profile.optString("html-directory-override")
        val base = profile.optString("html-directory")
        val directory = override.ifBlank { base.ifBlank { "hotspot" } }.trimEnd('/')
        if (!safeHotspotDirectory(directory)) return null
        directories.add(directory)
    }
    return directories.singleOrNull()
}


internal fun safeHotspotDirectory(directory:String):Boolean =
    directory.isNotBlank() && directory.length<=200 && directory.split("/").all{part->
        part.isNotBlank() && part!="." && part!=".." && part.none{it.isISOControl() || it in "\\?#"}
    }
