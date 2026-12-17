package com.ispmanager.app.data

import org.junit.Test

class TrafficTextTest {
    private fun String.plain()=replace("\u2066","").replace("\u2069","").replace('\u00a0',' ')
    @Test fun volumes(){
        check(TrafficText.usage(7_300_000_000,774_000_000,true).plain()=="تحميل = 7.3 GB\nرفع = 774 MB")
        check(TrafficText.usage(100_000_000,2_000_000,true).plain()=="تحميل = 100 MB\nرفع = 2 MB")
        check(TrafficText.volume(1_000_000)=="\u20661\u00a0MB\u2069")
        check(TrafficText.volume(1_000_000_000).plain()=="1 GB")
        check(TrafficText.usage(0,1000,false).plain()=="Download = 0 B\nUpload = 1 KB")
    }
    @Test fun speeds(){
        check(TrafficText.rates(1_000_000,1_000_000,true).plain()=="سرعة تحميل = 1 ميغا\nسرعة رفع = 1 ميغا")
        check(TrafficText.rates(1300,1100,true).plain()=="سرعة تحميل = 1.3 كيلو\nسرعة رفع = 1.1 كيلو")
        check(TrafficText.rates(97_000_000,6_900_000,false).plain()=="Download speed = 97 Mbps\nUpload speed = 6.9 Mbps")
        check(TrafficText.speed(1_000_000_000,true,true).plain()=="سرعة رفع = 1 غيغا")
    }
}
