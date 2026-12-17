package com.ispmanager.app.data

import java.util.Locale

/** Display only. Router counters are bytes, throughput is bits per second. */
internal object TrafficText {
    private fun number(raw:Long, scale:Double):String {
        val v=raw/scale
        return String.format(Locale.US,if(v<10)"%.2f" else "%.1f",v).trimEnd('0').trimEnd('.')
    }

    // Keep Latin units with their numbers even in an RTL paragraph or a copied WhatsApp report.
    private fun ltr(s:String)="\u2066$s\u2069"
    fun volume(bytes:Long):String {
        val (scale,unit)=when {
            bytes>=1_000_000_000_000L -> 1e12 to "TB"
            bytes>=1_000_000_000 -> 1e9 to "GB"
            bytes>=1_000_000 -> 1e6 to "MB"
            bytes>=1_000 -> 1e3 to "KB"
            else -> 1.0 to "B"
        }
        return ltr(number(bytes,scale)+"\u00a0"+unit)
    }

    fun usage(down:Long,up:Long,ar:Boolean=I18n.current==Lang.AR):String =
        if(ar) "تحميل = ${volume(down)}\nرفع = ${volume(up)}"
        else "Download = ${volume(down)}\nUpload = ${volume(up)}"

    fun speed(bits:Long,upload:Boolean,ar:Boolean=I18n.current==Lang.AR):String {
        val (scale,unit)=when {
            bits>=1_000_000_000 -> 1e9 to if(ar)"غيغا" else "Gbps"
            bits>=1_000_000 -> 1e6 to if(ar)"ميغا" else "Mbps"
            bits>=1_000 -> 1e3 to if(ar)"كيلو" else "Kbps"
            else -> 1.0 to if(ar)"بت/ث" else "bps"
        }
        val n=number(bits,scale)
        val title=if(ar) (if(upload)"سرعة رفع" else "سرعة تحميل")
            else (if(upload)"Upload speed" else "Download speed")
        val amount=if(ar) ltr(n)+"\u00a0"+unit else ltr(n+"\u00a0"+unit)
        return "$title = $amount"
    }

    fun rates(down:Long,up:Long,ar:Boolean=I18n.current==Lang.AR)=
        speed(down,false,ar)+"\n"+speed(up,true,ar)
}
