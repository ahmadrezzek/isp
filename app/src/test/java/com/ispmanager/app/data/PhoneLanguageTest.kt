package com.ispmanager.app.data

import java.util.Locale
import org.junit.Test

class PhoneLanguageTest {
    @Test fun phoneAndOverride(){
        fun checkLang(saved:String?,tag:String,expected:Lang){
            check(Lang.resolve(saved,Locale.forLanguageTag(tag))==expected)
        }
        checkLang(null,"ar-SY",Lang.AR)
        checkLang(null,"ar-SA",Lang.AR)
        checkLang(null,"ar",Lang.AR)
        checkLang(null,"en-GB",Lang.EN)
        checkLang(null,"tr-TR",Lang.EN)
        checkLang("en","ar-SY",Lang.EN)
        checkLang("ar","en-US",Lang.AR)
        checkLang("ar","tr-TR",Lang.AR)
        checkLang("unknown","ar-EG",Lang.AR)
    }
}
