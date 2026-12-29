package com.ispmanager.app.data
import org.junit.Test
import org.junit.Assert.*
class SnmpWatchTest {
    private val limits=SnmpWatchLimits()
    @Test fun twoBadAndTwoGoodSamples() {
        val bad=SnmpWatchReading(true,-80,70.0)
        val good=SnmpWatchReading(true,-60,45.0)
        val first=snmpWatchStep(SnmpWatchState(),bad,limits)
        assertTrue(first.changes.isEmpty())
        val second=snmpWatchStep(first.state,bad,limits)
        assertEquals(2,second.changes.size)
        assertEquals(2,second.state.active.size)
        val steady=snmpWatchStep(second.state,bad,limits)
        assertTrue(steady.changes.isEmpty())
        val recovery=snmpWatchStep(snmpWatchStep(steady.state,good,limits).state,good,limits)
        assertEquals(2,recovery.changes.count{!it.raised})
        assertTrue(recovery.state.active.isEmpty())
    }
    @Test fun unavailableDoesNotClearOrInventSensorAlarm() {
        val bad=SnmpWatchReading(true,-80,null)
        val raised=snmpWatchStep(snmpWatchStep(SnmpWatchState(),bad,limits).state,bad,limits)
        val unavailable=SnmpWatchReading(false,null,null)
        val next=snmpWatchStep(snmpWatchStep(raised.state,unavailable,limits).state,unavailable,limits)
        assertTrue(SnmpWatchIssue.WEAK_SIGNAL in next.state.active)
        assertTrue(SnmpWatchIssue.NO_RESPONSE in next.state.active)
        assertFalse(SnmpWatchIssue.HIGH_TEMPERATURE in next.state.active)
    }
}
