package com.ispmanager.app.data

import org.junit.Assert.*
import org.junit.Test

class DishModeTest {
    private fun radio(mode:String)=DishProbe("XM","radio","SSID",mode,true)
    @Test fun unknownModeIsNeverAReceiver(){
        for(mode in listOf("","unknown","bridge","master","ap"))assertFalse(radio(mode).isStation)
        for(mode in listOf("managed","sta","station","STA"))assertTrue(radio(mode).isStation)
        assertTrue(radio("master").isAccessPoint)
        assertFalse(radio("managed").isAccessPoint)
        assertFalse(radio("").isAccessPoint)
    }
}
