package com.ispmanager.app.data

import com.ispmanager.app.service.wanRate
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HotspotUpdateTest {
    @Test fun sessionCountersAndSearch() {
        val row = HsEntry.parse(JSONObject().put("user","ABC").put("address","10.2.0.5")
            .put("bytes-in","33").put("bytes-out","44"),true)
        assertTrue(row.matches("abc"))
        assertTrue(row.matches("10.2"))
        assertEquals(33L,row.uploaded)
        assertEquals(44L,row.downloaded)
    }
    @Test fun expiredCardAndLegacyUser() {
        val obj = JSONObject().put("name","123")
        assertFalse(HsEntry.parse(obj,false).managed)
        obj.put("email", CardCodec.encode("1d"))
        assertEquals("New",HsEntry.parse(obj,false).status)
        obj.put("disabled","true").put("comment", CardCodec.metadata("batch01","10") + " expired=1")
        assertEquals("Expired",HsEntry.parse(obj,false).status)
        assertTrue(HsEntry.parse(obj,false).matches("batch01"))
    }
    @Test fun nobindHoursAndDays() {
        assertEquals("30h@nobind.com", CardCodec.encode("30h"))
        assertEquals("30@nobind.com", CardCodec.encode("30d"))
        val meta = CardCodec.metadata("B01", "100 SYP")
        val c = "2026-12-16_09:30:10" + meta + " first=1w at=2026-12-16_09:30:10"
        assertEquals(Triple("30h","B01","100 SYP"),CardCodec.details("30h@nobind.com",c))
        assertEquals("30d",CardCodec.details("30@nobind.com").first)
        assertEquals("2026-12-16_09:30:10",CardCodec.tokens("2026-12-16_09:30:10")["at"])
        assertEquals(Triple("2d","old","10"),CardCodec.details("2d_old_x3130@card.isp"))
        assertFalse(CardCodec.isCard("30d@nobind.com"))
        assertFalse(CardCodec.isCard("30@other.com"))
        assertFalse(CardCodec.isCard("0@nobind.com"))
    }
    @Test fun scriptUpgrade() {
        val old = "# custom\n# isp-app:begin\n# old\n# isp-app:end"
        assertFalse(HotspotScripts.hasOurs(old))
        assertTrue(runCatching{HotspotScripts.withOurs(old)}.isFailure)
        assertTrue(runCatching{HotspotScripts.strip(old)}.isFailure)
        val once = HotspotScripts.withOurs("# custom")
        assertEquals(once, HotspotScripts.withOurs(once))
        assertEquals("# custom",HotspotScripts.strip(once))
        assertFalse((once + HotspotScripts.MONITOR_SOURCE).contains("/tool fetch"))
    }
    @Test fun a4Capacity() {
        val sheet = SheetSpec(accent=0)
        assertEquals(10,CardSheet.perPage(sheet))
        assertEquals(21,CardSheet.perPage(sheet.copy(widthMm=55f,heightMm=35f)))
        assertEquals(0,CardSheet.perPage(sheet.copy(widthMm=200f,marginMm=10f)))
    }
    @Test fun ratesAreBits() {
        assertEquals("0 b/s",wanRate(0))
        assertEquals("2.5 Mb/s",wanRate(2500000))
        assertEquals("12 Kb/s",wanRate(12000))
    }
}
