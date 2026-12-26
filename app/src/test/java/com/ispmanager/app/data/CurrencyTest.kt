package com.ispmanager.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

class CurrencyTest {
    @Test fun freePrices(){
        assertEquals(CurrencyAmount(13000.0,"ل. س"),parsePrice("١٣٬٠٠٠ل. س"))
        assertEquals(CurrencyAmount(12.5,"€"),parsePrice("€12.50"))
        assertEquals(CurrencyAmount(15.75,"ريال"),parsePrice("١٥٫٧٥","ريال"))
        assertEquals(CurrencyAmount(25.0,"$"),parsePrice("25"))
        listOf("-1","1,23","10 USD 20","20 | fee:1","1e5","NaN","١٢٫٣٫٥").forEach{assertEquals(null,parsePrice(it))}
    }
    @Test fun legacyAndNewComments(){
        assertEquals("$",CommentCodec.parse("A | - | fee:15").currency)
        val price=profilePriceText(13000.0,"ل.س")
        assertEquals("price:13000",price.substringBefore(" | "))
        assertEquals(CurrencyAmount(13000.0,"ل.س"),profilePrice("note | "+price))
        assertEquals(CurrencyAmount(15.0,"$"),profilePrice("price:15"))
        val info=PayInfo(name="test",fee=13000.0,currency="ل.س")
        assertEquals(info.currency,CommentCodec.parse(checkedSubscriberComment(info)).currency)
    }
    @Test fun inventoryOnly(){
        assertEquals(true,com.ispmanager.app.ui.inInventoryRange("192.168.48.70","192.168.48.1/24"))
        assertEquals(false,com.ispmanager.app.ui.inInventoryRange("192.168.49.1","192.168.48.1/24"))
        assertEquals(false,com.ispmanager.app.ui.inInventoryRange("192.168.48.2","192.168.48.1/33"))
    }
}
