package com.ispmanager.app.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HotspotDirectoryTest {

    private fun server(profile: String, disabled: Boolean = false) =
        JSONObject().put("profile", profile).put("disabled", if (disabled) "true" else "false")

    private fun profile(name: String, dir: String? = null, override: String? = null): JSONObject {
        val o = JSONObject().put("name", name)
        if (dir != null) o.put("html-directory", dir)
        if (override != null) o.put("html-directory-override", override)
        return o
    }

    @Test fun `falls back to RouterOS's own default when a profile sets neither field`() {
        assertEquals("hotspot", resolveHotspotHtmlDirectory(listOf(server("default")), listOf(profile("default"))))
    }

    @Test fun `uses the profile's html-directory when set`() {
        assertEquals("flows/portal", resolveHotspotHtmlDirectory(listOf(server("default")), listOf(profile("default", dir = "flows/portal"))))
    }

    @Test fun `prefers html-directory-override over html-directory`() {
        val p = profile("default", dir = "flows/portal", override = "custom/pages")
        assertEquals("custom/pages", resolveHotspotHtmlDirectory(listOf(server("default")), listOf(p)))
    }

    @Test fun `trims a trailing slash`() {
        assertEquals("hotspot", resolveHotspotHtmlDirectory(listOf(server("default")), listOf(profile("default", dir = "hotspot/"))))
    }

    @Test fun `ignores a disabled server entirely`() {
        val servers = listOf(server("default", disabled = true))
        assertNull(resolveHotspotHtmlDirectory(servers, listOf(profile("default"))))
    }

    @Test fun `an unnamed server profile defaults to 'default'`() {
        val noProfileField = JSONObject().put("disabled", "false")
        assertEquals("hotspot", resolveHotspotHtmlDirectory(listOf(noProfileField), listOf(profile("default"))))
    }

    @Test fun `returns null when the server names a profile that does not exist`() {
        assertNull(resolveHotspotHtmlDirectory(listOf(server("ghost")), listOf(profile("default"))))
    }

    @Test fun `returns null when two enabled servers resolve to different directories`() {
        val servers = listOf(server("a"), server("b"))
        val profiles = listOf(profile("a", dir = "hotspot"), profile("b", dir = "other"))
        assertNull(resolveHotspotHtmlDirectory(servers, profiles))
    }

    @Test fun `agreeing servers on different profiles with the same directory is fine`() {
        val servers = listOf(server("a"), server("b"))
        val profiles = listOf(profile("a", dir = "hotspot"), profile("b", dir = "hotspot"))
        assertEquals("hotspot", resolveHotspotHtmlDirectory(servers, profiles))
    }

    @Test fun `rejects an absolute path`() {
        assertNull(resolveHotspotHtmlDirectory(listOf(server("default")), listOf(profile("default", dir = "/etc"))))
    }

    @Test fun `rejects a parent-directory traversal segment`() {
        assertNull(resolveHotspotHtmlDirectory(listOf(server("default")), listOf(profile("default", dir = "hotspot/../../etc"))))
    }

    @Test fun `returns null with no enabled servers at all`() {
        assertNull(resolveHotspotHtmlDirectory(emptyList(), listOf(profile("default"))))
    }
}
