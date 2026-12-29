package com.ispmanager.app.data

internal data class SnmpWatchLimits(val weakDbm:Int=-75,val hotC:Int=65) {
    init { require(weakDbm in -110..-40 && hotC in 35..100) }
}
internal enum class SnmpWatchIssue { NO_RESPONSE, WEAK_SIGNAL, HIGH_TEMPERATURE }
internal data class SnmpWatchReading(val responded:Boolean,val signalDbm:Int?,val temperatureC:Double?,val partial:Boolean=false)
internal data class SnmpWatchState(
    val active:Set<SnmpWatchIssue> = emptySet(),
    val streaks:Map<SnmpWatchIssue,Int> = emptyMap()
)
internal data class SnmpWatchChange(val issue:SnmpWatchIssue,val raised:Boolean)
internal data class SnmpWatchStep(val state:SnmpWatchState,val changes:List<SnmpWatchChange>)

/** Require two consecutive confirmed bad or normal samples; unknown data never clears an alarm. */
internal fun snmpWatchStep(prior:SnmpWatchState,reading:SnmpWatchReading,limits:SnmpWatchLimits):SnmpWatchStep {
    val checks=mapOf(
        SnmpWatchIssue.NO_RESPONSE to !reading.responded,
        SnmpWatchIssue.WEAK_SIGNAL to reading.signalDbm?.takeIf{reading.responded}?.let{
            if(it<=limits.weakDbm)true else if(reading.partial)null else false
        },
        SnmpWatchIssue.HIGH_TEMPERATURE to reading.temperatureC?.takeIf{reading.responded}?.let{it>=limits.hotC})
    val active=prior.active.toMutableSet()
    val streaks=mutableMapOf<SnmpWatchIssue,Int>()
    val changes=mutableListOf<SnmpWatchChange>()
    checks.forEach{(issue,bad)->
        if(bad!=null && bad!=(issue in active)) {
            val n=(prior.streaks[issue]?:0)+1
            if(n>=2){
                if(bad)active.add(issue) else active.remove(issue)
                changes+=SnmpWatchChange(issue,bad)
            }else streaks[issue]=n
        }
    }
    return SnmpWatchStep(SnmpWatchState(active,streaks),changes)
}
internal fun snmpWatchReading(report:SnmpReport?):SnmpWatchReading {
    if(report==null)return SnmpWatchReading(false,null,null)
    val diagnostics=report.diagnostics
    return SnmpWatchReading(true,diagnostics?.radios?.mapNotNull{it.signalDbm}?.minOrNull(),
        diagnostics?.temperatureC,diagnostics==null || diagnostics.partial)
}
