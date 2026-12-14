package com.ispmanager.app.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupHealthTest {

    private val token = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abc"

    /** The text the server sends: the token goes where the placeholder is, inside its own quotes. */
    private fun code(tail: String) =
        "/tool fetch url=\"https://aramtek.tech/routers/7/x\" http-header-field=(\"Authorization: Bearer \" . \"" +
            SetupHealth.PLACEHOLDER + "\" . \",Content-Type: text/plain\") " + tail

    private val spec = SchedulerSpec("aramtek-backup", "30m", "ftp,read,write,test,sensitive", code("check-certificate=yes"))

    private fun row(name: String, interval: String, onEvent: String, disabled: Boolean = false) =
        JSONObject().put(".id", "*1").put("name", name).put("interval", interval).put("on-event", onEvent)
            .put("disabled", if (disabled) "true" else "false")

    private fun stored(tail: String) = code(tail).replace(SetupHealth.PLACEHOLDER, token)

    @Test fun `the token is read from the stored code`() {
        assertEquals(token, SetupHealth.tokenFrom(listOf("nothing here", stored("output=none"))))
    }

    @Test fun `no token in any scheduler gives null`() {
        assertNull(SetupHealth.tokenFrom(listOf("", "/log info hi")))
    }

    @Test fun `the same code with the token matches, spaces and line endings aside`() {
        assertTrue(SetupHealth.codeMatches(spec, token, stored("check-certificate=yes")))
        assertTrue(SetupHealth.codeMatches(spec, token, stored("check-certificate=yes").replace(" ", "  ") + "\r\n"))
    }

    @Test fun `old code with output none does not match`() {
        assertFalse(SetupHealth.codeMatches(spec, token, stored("output=none check-certificate=yes")))
    }

    @Test fun `intervals are read in every form the router uses`() {
        assertEquals(1800L, SetupHealth.intervalSeconds("30m"))
        assertEquals(86400L, SetupHealth.intervalSeconds("1d"))
        assertEquals(60L, SetupHealth.intervalSeconds("1m"))
        assertEquals(1800L, SetupHealth.intervalSeconds("00:30:00"))
        assertEquals(86400L, SetupHealth.intervalSeconds("1d 00:00:00"))
        assertEquals(90061L, SetupHealth.intervalSeconds("1d1h1m1s"))
        assertNull(SetupHealth.intervalSeconds("soon"))
        assertNull(SetupHealth.intervalSeconds(""))
    }

    @Test fun `a scheduler that is as wanted has no problem`() {
        val rows = listOf(row("aramtek-backup", "30m", stored("check-certificate=yes")))
        assertTrue(SetupHealth.problems(listOf(spec), rows, token).isEmpty())
    }

    @Test fun `a missing scheduler is reported`() {
        val p = SetupHealth.problems(listOf(spec), emptyList(), token).single()
        assertEquals(SchedulerIssue.Missing, p.issue)
        assertNull(p.id)
    }

    @Test fun `a disabled scheduler is reported`() {
        val rows = listOf(row("aramtek-backup", "30m", stored("check-certificate=yes"), disabled = true))
        assertEquals(SchedulerIssue.Disabled, SetupHealth.problems(listOf(spec), rows, token).single().issue)
    }

    @Test fun `another interval is reported, the same one written differently is not`() {
        val other = listOf(row("aramtek-backup", "1h", stored("check-certificate=yes")))
        assertEquals(SchedulerIssue.Interval, SetupHealth.problems(listOf(spec), other, token).single().issue)
        val same = listOf(row("aramtek-backup", "00:30:00", stored("check-certificate=yes")))
        assertTrue(SetupHealth.problems(listOf(spec), same, token).isEmpty())
    }

    @Test fun `old code is reported as a code problem and keeps the scheduler id`() {
        val rows = listOf(row("aramtek-backup", "30m", stored("output=none check-certificate=yes")))
        val p = SetupHealth.problems(listOf(spec), rows, token).single()
        assertEquals(SchedulerIssue.Code, p.issue)
        assertEquals("*1", p.id)
    }

    @Test fun `without a token the code cannot match and the report says it is not repairable`() {
        val rows = listOf(row("aramtek-backup", "30m", "/log info nothing"))
        val problems = SetupHealth.problems(listOf(spec), rows, null)
        assertEquals(SchedulerIssue.Code, problems.single().issue)
        assertFalse(SetupReport(true, null, problems).repairable)
        assertTrue(SetupReport(true, token, problems).repairable)
        assertFalse(SetupReport(true, token, problems).healthy)
    }
}
