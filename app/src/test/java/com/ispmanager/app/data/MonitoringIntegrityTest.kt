package com.ispmanager.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class MonitoringIntegrityTest {
    private val router=RouterConn("router","Router","192.168.1.1",8443,"ispapp","test",true,"pin","10.99.0.2")
    private fun row(name:String,rx:String,tx:String)=JSONObject().put("name",name)
        .put("rx-bits-per-second",rx).put("tx-bits-per-second",tx)
    private fun sector(status:String,host:String="10.0.0.1",id:String="*1")=
        Sector(id,host,1,"Sector","","","",null,40,"30s",status,"","Sector 1")
    private fun dish(status:String,host:String="10.0.0.2")=DishWatch("*2",host,"alice",status,"")
    private fun snapshot()=Snapshot(listOf(sector("up")),listOf(dish("up")),
        mapOf("alice" to ("Alice" to 1)),listOf(Port("ether1","ether",true,false,"","1Gbps")),
        listOf("alice"))

    @Test fun plansHonorModeAndOnlyUseAlreadyAvailableTunnel() {
        val remote=router.copy(host="10.99.0.2")
        assertEquals(listOf(router,remote),monitoringTargets(router,0,true,true,false))
        assertEquals(listOf(remote,router),monitoringTargets(router,0,true,true,true))
        assertEquals(listOf(remote),monitoringTargets(router,0,false,true,true))
        assertTrue(monitoringTargets(router,0,false,false,true).isEmpty())
        assertEquals(listOf(router),monitoringTargets(router,1,false,true,true))
        assertEquals(listOf(remote),monitoringTargets(router,2,true,true,false))
        assertTrue(monitoringTargets(router,2,true,false,false).isEmpty())
        assertTrue(monitoringTargets(router.copy(host="10.99.0.2"),1,true,true,false).isEmpty())
        assertTrue(monitoringTargets(router.copy(tunnelHost=null),2,true,true,true).isEmpty())
    }

    @Test fun invalidAndDuplicateRatesAreUnknownNotZero() {
        val rows=listOf(row("eth1","0","0"),row("eth2","15","-1"),row("eth3","bad","10"),
            row("eth4","10","20"),row("eth4","30","40"),row("foreign","1","2"),row("eth5","100","200"))
        assertEquals(mapOf("eth1" to (0L to 0L),"eth5" to (100L to 200L)),
            trafficMeasurements(rows,listOf("eth1","eth2","eth3","eth4","eth5","missing")))
    }

    @Test fun incompletePingIsNotAConfirmedOutageAndRttIsStrict() {
        assertEquals(2.34,routerRttMs("2ms340us")!!,0.000001)
        assertEquals(1005.0,routerRttMs("1s5ms")!!,0.000001)
        for(value in listOf("","NaN","Infinity","-1","garbage2ms","1ms+2ms"))assertNull(routerRttMs(value))
        fun result(sent:Int,received:Int,loss:String,avg:String="")=JSONObject().put("sent",sent).put("received",received)
            .put("packet-loss",loss).put("avg-rtt",avg)
        assertEquals(PingResult(null,100,4,0),pingMeasurement(listOf(result(4,0,"100%")),4))
        assertEquals(PingResult(null,0,4,4),pingMeasurement(listOf(result(4,4,"0")),4))
        assertEquals(PingResult(2.34,25,4,3),pingMeasurement(listOf(result(4,3,"25","2ms340us")),4))
        assertTrue(runCatching{pingMeasurement(emptyList(),4)}.isFailure)
        assertTrue(runCatching{pingMeasurement(listOf(result(2,1,"50")),4)}.isFailure)
        assertTrue(runCatching{pingMeasurement(listOf(result(4,4,"100")),4)}.isFailure)
    }

    @Test fun defaultRoutesAreVerifiedAndAmbiguousWanIsUnknown() {
        fun route(dst:String,table:String,distance:Int,iface:String)=JSONObject().put("dst-address",dst)
            .put("routing-table",table).put("distance",distance).put("immediate-gw","10.0.0.1%"+iface)
            .put("active","true").put("disabled","false")
        val valid=route("0.0.0.0/0","main",1,"ether1")
        val other=route("0.0.0.0/0","main",1,"ether2")
        assertEquals(listOf(valid,other),defaultRouteRows(listOf(route("10.0.0.0/24","main",0,"lan"),
            route("0.0.0.0/0","other",0,"lan"),route("0.0.0.0/0","main",2,"backup"),valid,other)))
        assertNull(agreedMeasurement(listOf("ether1","ether2")))
        assertNull(agreedMeasurement(listOf("ether1",null)))
        assertEquals("ether1",agreedMeasurement(listOf("ether1","ether1")))
    }

    @Test fun unknownNetwatchAndReplacedRowsNeverGenerateFalseTransitions() {
        val base=snapshot()
        assertTrue(Monitor.diff(base.copy(netwatchKnown=false),base.copy(sectors=listOf(sector("down")))).isEmpty())
        assertTrue(Monitor.diff(base.copy(sectors=listOf(sector("unknown")),dishes=listOf(dish("unknown"))),
            base.copy(sectors=listOf(sector("down")),dishes=listOf(dish("down")))).isEmpty())
        assertTrue(Monitor.diff(base,base.copy(sectors=listOf(sector("down","10.0.0.9")),
            dishes=listOf(dish("down","10.0.0.8")))).isEmpty())
        assertEquals(listOf("sector_down"),Monitor.diff(base,base.copy(sectors=listOf(sector("down")),
            dishes=listOf(dish("down")))).map{it.kind})
        assertNull(base.copy(netwatchKnown=false).downSectors)
        assertNull(base.copy(sectors=listOf(sector("unknown"))).downSectors)
        assertTrue(Monitor.diff(base,base.copy(sectors=listOf(sector("unknown")),dishes=listOf(dish("down")))).isEmpty())
        assertFalse(sectorConfirmedUp(1,listOf(sector("unknown"))))
    }

    @Test fun duplicateAndDhcpAlertsRequireTwoValidReads() {
        val base=snapshot()
        val current=base.copy(activeNames=listOf("alice","alice"),rogueDhcp=listOf(RogueDhcp("ether1","AA:BB:CC:DD:EE:FF","ether2")))
        assertTrue(Monitor.diff(base.copy(activeKnown=false,rogueKnown=false),current).isEmpty())
        assertEquals(setOf("dup_session","rogue_dhcp"),Monitor.diff(base,current).map{it.kind}.toSet())
        assertTrue(Monitor.diff(current,current).isEmpty())
    }

    @Test fun massDropCountsUniqueEnabledSubscribersNotSessionsOrAdminChanges() {
        val users=(1..10).associate{"user$it" to ("User $it" to 1)}
        val base=snapshot().copy(subs=users,activeNames=users.keys.flatMap{listOf(it,it)})
        assertEquals(listOf("mass_drop"),Monitor.diff(base,base.copy(activeNames=listOf("user1","user1"))).map{it.kind})
        assertTrue(Monitor.diff(base,base.copy(activeNames=users.keys.toList())).isEmpty())
        assertTrue(Monitor.diff(base,base.copy(activeNames=emptyList(),disabledUsers=users.keys)).isEmpty())
        assertTrue(Monitor.diff(base,base.copy(subs=emptyMap(),activeNames=emptyList())).isEmpty())
    }

    @Test fun unsupportedPortRateDoesNotSignalDowngrade() {
        val base=snapshot()
        val old=base.ports.single()
        assertTrue(Monitor.diff(base,base.copy(ports=listOf(old.copy(rate="unknown")))).isEmpty())
        assertTrue(Monitor.diff(base.copy(portsKnown=false),base.copy(ports=listOf(old.copy(running=false)))).isEmpty())
        assertTrue(Monitor.diff(base.copy(ports=listOf(old.copy(disabled=true,running=false))),base).isEmpty())
        assertEquals(listOf("port_rate"),Monitor.diff(base,base.copy(ports=listOf(old.copy(rate="100Mbps")))).map{it.kind})
    }

    @Test fun optionalFailureDoesNotSwallowCancellation()=runBlocking {
        assertNull(optionalMonitoringRead<String>{throw RouterException("denied",403)})
        val cancel=CancellationException("changed")
        assertSame(cancel,runCatching{optionalMonitoringRead<String>{throw cancel}}.exceptionOrNull())
    }

    @Test fun widgetExpiryAndBindingRejectChangedConnections() {
        assertTrue(widgetFresh(1000,500,500))
        assertFalse(widgetFresh(1001,500,500))
        assertFalse(widgetFresh(499,500,500))
        assertFalse(widgetFresh(100,0,500))
        assertNotEquals(widgetBinding(router),widgetBinding(router.copy(host="192.168.1.2")))
        assertNotEquals(widgetBinding(router),widgetBinding(router.copy(certFingerprint="other")))
        assertEquals(15,monitoringInterval(0))
        assertEquals(300,monitoringInterval(Int.MAX_VALUE))
    }

    @Test fun routerTrafficEndpointOmitsMalformedRowsAndPingRequiresActualSummary() {
        val http=MockWebServer()
        http.start(InetAddress.getByName("127.0.0.1"),0)
        try {
            http.enqueue(MockResponse().setBody("""[{"name":"ether1","rx-bits-per-second":"0","tx-bits-per-second":"25"},{"name":"ether2","rx-bits-per-second":"100"}]"""))
            http.enqueue(MockResponse().setBody("[]"))
            val api=RouterApi(router.copy(host="127.0.0.1",port=http.port,useHttps=false,certFingerprint=null),allowPlainHttp=true)
            assertEquals(mapOf("ether1" to (0L to 25L)),runBlocking{api.trafficNow(listOf("ether1","ether2"))})
            assertTrue(runCatching{runBlocking{api.ping("8.8.8.8",4)}}.isFailure)
            assertEquals(2,http.requestCount)
        }finally{http.shutdown()}
    }
}
