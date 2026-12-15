package com.ispmanager.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class HotspotPageEngineTest {

    @Test fun `escapes a literal dollar-paren so RouterOS cannot match it as its own placeholder`() {
        val out = escapeForHotspotPage("عرض خاص \$(500 ل.س)")
        assertFalse(out.contains("\$("))
        assertTrue(out.contains("500"))
    }

    @Test fun `escapes angle brackets and ampersand so markup cannot be injected`() {
        val out = escapeForHotspotPage("<script>&\"'")
        assertEquals("&lt;script&gt;&amp;&quot;&#39;", out)
    }

    @Test fun `leaves ordinary Arabic text untouched`() {
        assertEquals("شبكة الأمل - مرحباً بكم", escapeForHotspotPage("شبكة الأمل - مرحباً بكم"))
    }

    private val skin = HOTSPOT_SKINS.first()
    private val data = HotspotTemplateData(
        networkName = "شبكة الأمل", welcome = "أهلاً بك",
        pos = listOf(PosEntry("سوق النور", "مقابل الصيدلية")),
        adminNumbers = listOf(AdminNumber("صيانة", "0933000000")),
        skinId = skin.id
    )

    @Test fun `login page keeps every RouterOS placeholder the login form needs`() {
        val html = buildLoginPage(skin, data)
        for (token in listOf("\$(link-login-only)", "\$(error)", "\$(chap-id)", "\$(chap-challenge)")) {
            assertTrue("missing $token", html.contains(token))
        }
        assertTrue(html.contains("name=\"username\""))
        assertTrue(html.contains("name=\"password\""))
        assertTrue(html.contains("شبكة الأمل"))
    }

    @Test fun `status page keeps the session placeholders and the logout link`() {
        val html = buildStatusPage(skin, data)
        for (token in listOf("\$(username)", "\$(session-time-left)", "\$(bytes-in-nice)", "\$(bytes-out-nice)", "\$(link-logout)")) {
            assertTrue("missing $token", html.contains(token))
        }
    }

    @Test fun `logout page keeps the re-login link`() {
        assertTrue(buildLogoutPage(skin, data).contains("\$(link-login)"))
    }

    @Test fun `every skin produces a page containing that skin's accent color`() {
        HOTSPOT_SKINS.forEach { s ->
            assertTrue(buildLoginPage(s, data).contains(s.palette.accent))
        }
    }

    @Test fun `an empty point-of-sale list omits that section instead of rendering empty`() {
        val html = buildStatusPage(skin, data.copy(pos = emptyList()))
        assertFalse(html.contains("سوق النور"))
    }

    @Test fun `an empty admin-numbers list omits that section instead of rendering empty`() {
        val html = buildStatusPage(skin, data.copy(adminNumbers = emptyList()))
        assertFalse(html.contains("صيانة"))
        assertFalse(html.contains("0933000000"))
    }

    @Test fun `a dollar-paren or angle bracket in a pos note or admin label cannot break the page or be re-read as a placeholder`() {
        val tricky = data.copy(
            pos = listOf(PosEntry("سوق النور", "خصم \$(100)% <b>اليوم</b>")),
            adminNumbers = listOf(AdminNumber("<صيانة>", "09\$(1)23"))
        )
        val html = buildStatusPage(skin, tricky)
        // The router's own placeholders must still be present, unescaped...
        assertTrue(html.contains("\$(username)"))
        // ...while every placeholder-shaped or markup-shaped character the owner typed is neutralized.
        assertFalse(html.contains("\$(100)"))
        // The status template itself uses bold tags. Check the submitted note specifically.
        assertFalse(html.contains("<b>اليوم</b>"))
        assertTrue(html.contains("&lt;b&gt;اليوم&lt;/b&gt;"))
        assertFalse(html.contains("\$(1)"))
        assertTrue(html.contains("&lt;صيانة&gt;"))
        assertFalse(html.contains("<صيانة>"))
        assertTrue(html.contains("100"))
    }

    /**
     * MD5_JS cannot be executed from a JVM unit test (this project adds no JS engine
     * dependency), so its correctness was proven once, outside the build, by extracting this
     * exact text and running it in Node against known MD5/CHAP vectors (all matching Python's
     * hashlib byte-for-byte — see the implementation plan's ledger). This test cannot re-prove
     * that; it only pins the text's hash so an accidental future edit to the embedded script is
     * caught here instead of silently breaking subscriber logins in the field.
     */
    @Test fun `the embedded MD5 JavaScript is still exactly the externally-verified text`() {
        // The verified text excludes the two newlines surrounding the Kotlin raw string.
        val script = MD5_JS.removePrefix("\n").removeSuffix("\n")
        val digest = MessageDigest.getInstance("SHA-256").digest(script.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        assertEquals("5f29ea55b35e67cee29327775f6e596adc196ac9e819491a8264b7843fa36d5e", hex)
    }
}
