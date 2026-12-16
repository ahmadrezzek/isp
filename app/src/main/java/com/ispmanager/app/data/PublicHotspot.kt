package com.ispmanager.app.data

/** Only restore rows carrying the exact marker for this opening. Never embed router-supplied text in code. */
object PublicHotspot {
    const val JOB="aramtek-public-hotspot"
    private const val TAG="ARAM-TEK - Public Hotspot "
    private val marker=Regex("^ARAM-TEK - Public Hotspot ([a-z0-9]{12})[|]")
    data class State(val count:Int,val token:String?,val managed:Int)
    suspend fun read(api:RouterApi):State {
        val rows=api.objects(api.call("GET","/ip/hotspot?.proplist=.id,disabled,comment"))
        val keys=rows.mapNotNull{marker.find(it.optString("comment"))?.groupValues?.get(1)}
        val jobs=api.objects(api.call("GET","/system/scheduler?name=$JOB&.proplist=name,comment"))
            .filter{it.optString("name")==JOB}
        val tags=jobs.map { requireNotNull(marker.find(it.optString("comment"))).groupValues[1] }
        val tokens=(keys+tags).distinct()
        check(tokens.size<=1)
        return State(rows.count{it.optString("disabled") in listOf("no","false")},tokens.singleOrNull(),keys.size)
    }

    internal fun source(token:String,minutes:Int):String {
        require(token.matches(Regex("[a-z0-9]{12}")))
        require(minutes in -1..1440)
        val prefix="$TAG$token|"
        val size=prefix.length
        val close="""
:foreach r in=[/ip hotspot find] do={
    :local note [/ip hotspot get ZZr comment]
    :if ([:pick ZZnote 0 $size]="$prefix") do={
        /ip hotspot set ZZr disabled=no comment=[:pick ZZnote $size [:len ZZnote]]
    }
}
:foreach j in=[/system scheduler find where name="$JOB"] do={
    :if ([:pick [/system scheduler get ZZj comment] 0 $size]="$prefix") do={ /system scheduler remove ZZj }
}
""".trimIndent().replace("ZZ","$")
        if(minutes<0) return close
        val timer=if(minutes==0) "" else {
            val event="""
:local jobId [/system scheduler find where name="$JOB"]
:local header [/system scheduler get ZZjobId comment]
:if ([:pick ZZheader 0 $size]="$prefix") do={
    :if ([:timestamp] >= [:totime [:pick ZZheader $size [:len ZZheader]]]) do={
$close
    }
}
""".trimIndent().replace("ZZ","$")
            val escaped=event.replace("\\","\\\\").replace("\"","\\\"").replace("$","\\$").replace("\n","\\r\\n")
            """:local deadline [:tostr ([:timestamp] + [:totime "${minutes}m"])]
/system scheduler add name="$JOB" interval=10s start-time=00:00:00 policy=read,write,test comment=("$prefix" . ZZdeadline) on-event="$escaped" """
        }
        return """
:if ([:len [/system scheduler find where name="$JOB"]]>0) do={ :error "Already scheduled" }
:foreach r in=[/ip hotspot find] do={
    :if ([:pick [/ip hotspot get ZZr comment] 0 ${TAG.length}]="$TAG") do={ :error "Already open" }
}
:local targets [/ip hotspot find where disabled=no]
:if ([:len ZZtargets]=0) do={ :error "No enabled Hotspot" }
$timer
:do {
    :foreach r in=ZZtargets do={
        :if ([/ip hotspot get ZZr disabled]=false) do={
            :local note [/ip hotspot get ZZr comment]
            /ip hotspot set ZZr disabled=yes comment=("$prefix" . ZZnote)
        }
    }
} on-error={
$close
    :error "Open failed"
}
""".trimIndent().replace("ZZ","$")
    }

    suspend fun change(api:RouterApi,expected:State,minutes:Int) {
        check(read(api)==expected)
        require((minutes<0)==(expected.token!=null))
        val key=expected.token ?: (TempOpen.newToken()+TempOpen.newToken())
        api.runTemporaryScript("aramtek-public-"+TempOpen.newToken()+TempOpen.newToken(),source(key,minutes),"read,write,test,policy")
        val after=read(api)
        check(if(minutes<0) after.token==null else after.token==key && after.managed>0 && after.count==0)
    }
}
