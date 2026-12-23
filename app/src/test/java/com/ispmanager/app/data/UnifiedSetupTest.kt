package com.ispmanager.app.data

import com.ispmanager.app.data.RouterLifecycle.SetupMode
import org.junit.Assert.assertEquals
import org.junit.Test

class UnifiedSetupTest {
    @Test fun cardPricesSupportArabicDecimalsAndRejectAmbiguousNumbers(){
        assertEquals(2.5 to "ل.س",CardCodec.parsePrice("٢٫٥ ل.س"))
        assertEquals(1250.75 to "SYP",CardCodec.parsePrice("۱٬۲۵۰٫۷۵ SYP"))
        assertEquals(1250.5 to "$",CardCodec.parsePrice("$1,250.50"))
        assertEquals(2.5 to "USD",CardCodec.parsePrice("2,5 USD"))
        for(raw in listOf("-10","٠ - ٥","3 / 4","2.3.4",".5","1٬5","NaN","9".repeat(400)))
            assertEquals(null,CardCodec.parsePrice(raw))
    }

    @Test fun salesSeparateCurrenciesAndDoNotAssumeLegacyUnits(){
        val card=SaleEntry("1","2026-12-22",SaleEntry.HOTSPOT,0.1,"a","USD")
        val legacy=card.copy(id="4",amount=20.0,unit="")
        val rows=listOf(card,card.copy(id="2",amount=0.2),card.copy(id="3",amount=500.0,unit="SYP"),
            legacy,legacy.copy(id="5"),card.copy(id="6",amount=2.0,kind=SaleEntry.BROADBAND))
        assertEquals("2 × 20 ? · 500 SYP · 0.3 USD",hotspotTotals(rows))
        assertEquals(2.0,rows.paymentTotal(),0.0)
        assertEquals("0",hotspotTotals(emptyList()))
    }

    @Test fun discountAndRoundingMatchDisplayedPayment(){
        assertEquals(1.01,PayInfo(fee=1.105,discount=0.1).net!!,0.0)
        assertEquals(0.0,PayInfo(fee=5.5,discount=6.0).net!!,0.0)
        assertEquals(null,PayInfo(fee=Double.NaN).net)
        assertEquals(null,PayInfo(fee=5.0,discount=Double.POSITIVE_INFINITY).net)
    }

    @Test fun onlyChangedPaymentMonthsAreApplied(){
        val info=PayInfo().withMonth(2026,1,true).withMonth(2026,2,false)
        assertEquals(false,paymentChanges(info,2026,1,true))
        assertEquals(false,paymentChanges(info,2026,2,false))
        assertEquals(true,paymentChanges(info,2026,1,false))
        assertEquals(true,paymentChanges(info,2026,3,false))
        assertEquals(true,paymentChanges(info,2027,1,true))
    }

    @Test fun monthEditPreservesNotesPastYearsAndOriginalFee(){
        val raw="علي | 123 | fee:10 | disc:2 | custom:abc | 2024: paid2 | 2025: paid3 | 2026: UNPAID01 paid11"
        val next=CommentCodec.paymentComment(raw,2026,1,true)
        assertEquals(raw.replace("UNPAID01 paid11","paid11 paid1"),next)
        assertEquals(CommentCodec.parse(raw).withMonth(2026,1,true),CommentCodec.parse(next))
        val future=CommentCodec.paymentComment(next,2027,2,false)
        assertEquals(next+" | 2027: unpaid2",future)
        assertEquals(true,CommentCodec.parse(CommentCodec.paymentComment("",2026,12,true)).isPaid(2026,12))
    }

    @Test fun paymentRequiresUnchangedRouterDataAndEffectiveFee(){
        val raw="A | - | fee:10 | disc:2"
        val sub=Subscriber("*1","a","p",false,raw,CommentCodec.parse(raw).copy(fee=15.0),false,"","")
        val row=PaymentRow("a","p",raw)
        assertEquals(true,paymentMatches(sub,row,15.0))
        assertEquals(false,paymentMatches(sub,row,16.0))
        assertEquals(false,paymentMatches(sub,row,null))
        assertEquals(false,paymentMatches(sub,null,15.0))
        assertEquals(false,paymentMatches(sub,row.copy(user="b"),15.0))
        assertEquals(false,paymentMatches(sub,row.copy(profile="q"),15.0))
        assertEquals(false,paymentMatches(sub,row.copy(comment=raw+" | 2026: paid1"),15.0))
        assertEquals(false,paymentMatches(sub,row,Double.NaN))
    }

    @Test fun invalidNumbersDoNotReachBillingTotals(){
        assertEquals(null,CommentCodec.parse("fee:NaN | disc:Infinity").fee)
        assertEquals(null,CommentCodec.parse("fee:-10 | disc:Infinity").discount)
        assertEquals(0.0,CommentCodec.parse("fee:2 | disc:3").net!!,0.0)
    }

    @Test fun readFallbackRetainsBothCodesWithoutResponseText() {
        kotlinx.coroutines.runBlocking {
            val error=runCatching {
                setupRead("/system/resource"){ method,_ ->
                    throw RouterException("private detail",if(method=="GET")500 else 404)
                }
            }.exceptionOrNull()
            assertEquals("REST GET /system/resource [500] · POST /system/resource/print [404]",error?.message)
            for(code in listOf(401,403)) {
                val denied=RouterException("denied",code)
                val result=runCatching {
                    setupRead("/system/resource"){method,_->
                        if(method=="GET")throw RouterException("first",500)
                        throw denied
                    }
                }.exceptionOrNull()
                assertEquals(denied,result)
            }
            val mode=setupRead("/system/device-mode"){method,path ->
                if(method=="GET") throw RouterException("unknown",500)
                assertEquals("/system/device-mode/print",path)
                """[{"fetch":"no"}]"""
            }
            assertEquals(true,fetchDisabled(mode.toString()))
            for(text in listOf("insufficient rights","not enough policies","not allowed to run fetch"))
                assertEquals(FetchIssue.RIGHTS,fetchIssue(500,text))
        }
    }

    @Test fun runtimeResourceReadsUseTheSameFallbackAndWritesAreNotReplayed() {
        val http=okhttp3.mockwebserver.MockWebServer()
        http.start(java.net.InetAddress.getByName("127.0.0.1"),0)
        try {
            val api=RouterApi(RouterConn("t","test","127.0.0.1",http.port,"u","p",false,null))
            fun respond(code:Int,text:String)=http.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(code).setBody(text))
            kotlinx.coroutines.runBlocking {
                repeat(2) { index ->
                    respond(500,"{}")
                    respond(200,"""[{"version":"7.20.8","board-name":"CCR2004"}]""")
                    if(index==0) {
                        respond(200,"""[{"serial-number":"ABC123"}]""")
                        assertEquals("ABC123",api.identity().serial)
                    } else assertEquals(true,api.systemSummary().contains("7.20.8"))
                    assertEquals("GET /rest/system/resource HTTP/1.1",http.takeRequest().requestLine)
                    assertEquals("POST /rest/system/resource/print HTTP/1.1",http.takeRequest().requestLine)
                    if(index==0) assertEquals("/rest/system/routerboard",http.takeRequest().path)
                }
                http.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(503).setHeader("Retry-After","0"))
                respond(200,"{}")
                val result=runCatching { api.call("POST","/test-command") }.exceptionOrNull()
                assertEquals(503,(result as RouterException).code)
                assertEquals(6,http.requestCount)
            }
        } finally { http.shutdown() }
    }

    @Test fun tunnelProbeStopsWhenNetworkOrRouterChanges() {
        kotlinx.coroutines.runBlocking {
            var current=true
            var attempts=0
            assertEquals(false,verifyTunnelRoute({current},{true},{current=false}) {
                attempts++
                false
            })
            assertEquals(1,attempts)
            assertEquals(false,verifyTunnelRoute({true},{false},{}) { error("tunnel is down") })
            current=true
            assertEquals(false,verifyTunnelRoute({current},{true},{}) { current=false; true })
            attempts=0
            assertEquals(true,verifyTunnelRoute({true},{true},{}) { ++attempts==3 })
            assertEquals(3,attempts)
            val cancelled=kotlinx.coroutines.CancellationException("stop")
            assertEquals(cancelled,runCatching{
                verifyTunnelRoute({true},{true},{}){throw cancelled}
            }.exceptionOrNull())
        }
    }
    @Test fun trafficWindowHandlesBrokenRowsAndShortMonths(){
        fun sample(date:String)=org.json.JSONObject().put("date",date).put("down",15)
        val rows=org.json.JSONArray().put("bad").put(sample("bad-date")).put(sample("2026-12-01"))
            .put(sample("2026-12-02")).put(sample("2026-12-31")).put(sample("2027-01-01"))
        val answer=org.json.JSONObject().put("days",rows)
        assertEquals(null,usageWindow(answer))
        val last=requireNotNull(usageWindow(answer.put("today","2026-12-31")))
        assertEquals(true,last.partialMonth)
        assertEquals(30,last.days.size)
        assertEquals(30L,last.days.sumOf{it.second})
        assertEquals(2,last.rows.size)
        val jan=requireNotNull(usageWindow(answer.put("today","2027-01-01")))
        assertEquals(false,jan.partialMonth)
        assertEquals(1,jan.month.size)
        assertEquals(15L,jan.month.sumOf{it.second})
    }

    @Test fun restoreNeverRetriesAndRejectsStaleTargets(){
        kotlinx.coroutines.runBlocking {
            var calls=0
            assertEquals(RestoreOutcome.UNKNOWN,requestRestore({true}){calls++;throw RouterUnreachable("timeout")})
            assertEquals(1,calls)
            assertEquals(RestoreOutcome.REJECTED,requestRestore({true}){throw RouterException("denied",403)})
            assertEquals(RestoreOutcome.UNKNOWN,requestRestore({true}){throw RouterException("unknown",500)})
            assertEquals(RestoreOutcome.ACCEPTED,requestRestore({true}){})
            assertEquals(true,runCatching{requestRestore({false}){calls++}}.isFailure)
            assertEquals(1,calls)
            val cancel=kotlinx.coroutines.CancellationException()
            assertEquals(cancel,runCatching{BackupGate.exclusive{throw cancel}}.exceptionOrNull())
            assertEquals(true,BackupGate.exclusive{assertEquals(false,BackupGate.exclusive{error("overlap")})})
        }
    }

    @Test fun incompleteOrAmbiguousTransfersCannotRestartRouter(){
        val row=org.json.JSONObject().put("name","a.backup").put("size","123")
        val files=org.json.JSONArray().put(row)
        assertEquals(true,stagedBackupMatches(files,"a.backup",123))
        assertEquals(false,stagedBackupMatches(files,"a.backup",124))
        assertEquals(false,stagedBackupMatches(files,"b.backup",123))
        assertEquals(false,stagedBackupMatches(files.put(row),"a.backup",123))
    }

    @Test fun retentionCountsCompletePairsAndIgnoresOtherFiles(){
        fun pair(base:String)=listOf("backup","rsc").map { RouterFile("$base.$it",12L,"","$base.$it") }
        val sets=(1..8).flatMap{pair("isp-auto-2026010$it-1200")}
        val unowned=pair("isp-auto-manual")+pair("isp-app-20260109-1200")+pair("isp-auto-20251332-2561")
        val partial=pair("isp-auto-20260109-120000").take(1)
        val empty=pair("isp-auto-20260110-120000").map{it.copy(sizeBytes=0)}
        assertEquals(sets.take(2),expiredAutoBackups(sets+unowned+partial+empty))
        assertEquals(emptyList<RouterFile>(),expiredAutoBackups(sets.drop(2)+partial+empty))
    }

    @Test fun sectorStorageNeverGuessesBetweenRoutersWithSameHost(){
        assertEquals("one",legacySectorOwner("one",listOf("one")))
        assertEquals("",legacySectorOwner("one",listOf("one","two")))
        assertEquals("",legacySectorOwner("two",listOf("one")))
        assertEquals("",sectorSuffix("one","one"))
        assertEquals(false,sectorSuffix("one","")==sectorSuffix("two",""))
        assertEquals(false,sectorSuffix(null,null)=="")
        assertEquals(false,sectorSuffix("../router","").contains("/"))
    }

    @Test fun speedAddonsKeepDnsWhenTheOtherUsesIt(){
        val list=Addons.specs.getValue(Addons.SPEED_FREE).dns!!.list
        for(state in listOf(AddonState.ON,AddonState.PARTIAL)){
            assertEquals(setOf(list),Addons.keepLists(Addons.SPEED_FREE,mapOf(Addons.SPEED_BLOCK to state)))
        }
        assertEquals(emptySet<String>(),Addons.keepLists(Addons.SPEED_FREE,mapOf(Addons.SPEED_BLOCK to AddonState.OFF)))
    }

    @Test fun billingKeepsCentsAndClosesOnlyCompletedPeriods(){
        assertEquals("$12.50",billingMoney(12.5))
        assertEquals("$1,250",billingMoney(1250.0))
        assertEquals("$1.01",billingMoney(1.005))
        val jan=java.time.LocalDate.of(2027,1,1)
        assertEquals(jan.minusDays(1) to java.time.YearMonth.of(2026,12),closedReportDates(jan))
        assertEquals(java.time.YearMonth.of(2026,11),closedReportDates(jan.minusDays(1)).second)
    }
    @Test fun cutoffConfirmationIsBoundToExactRouterAndBillingRecords(){
        val t=BillingTarget("*1","sam","",PayInfo(day=5))
        val original=listOf(t)
        assertEquals(true,sameCutoff("a","a",original,original))
        assertEquals(false,sameCutoff("a","b",original,original))
        assertEquals(false,sameCutoff("a","a",original,listOf(t.copy(user="other"))))
        assertEquals(false,sameCutoff("a","a",original,listOf(t.copy(info=PayInfo(day=10)))))
        assertEquals(false,sameCutoff("a","a",original,emptyList()))
    }
    @Test fun futurePaymentDoesNotHideCurrentDebtAndFebruaryEndsOnTime(){
        val date=java.time.LocalDate.of(2028,2,29)
        assertEquals(PayKind.SOON,payStatus(PayInfo(day=31),date).kind)
        assertEquals("Due today",payStatus(PayInfo(day=31),date).label)
        assertEquals(listOf(2028 to 2),unpaidMonths(PayInfo(day=2).withMonth(2028,3,true),date))
    }

    @Test fun setupReadRecoversOnlyAReadOnly500(){
        kotlinx.coroutines.runBlocking {
            val calls=mutableListOf<String>()
            val result=setupRead("/system/resource"){method,path->
                calls.add("$method $path")
                if(method=="GET")throw RouterException("internal",500)
                """[{"version":"7.20.8"}]"""
            }
            assertEquals("7.20.8",result.getString("version"))
            assertEquals(listOf("GET /system/resource","POST /system/resource/print"),calls)
            for(code in listOf(401,403,404)){
                val failure=runCatching{setupRead("/system/clock"){method,_->
                    assertEquals("GET",method)
                    throw RouterException("private",code)
                }}.exceptionOrNull()
                assertEquals(code,(failure as RouterException).code)
            }
            assertEquals(true,runCatching{setupRead("/certificate/import"){_,_->error("write")}}.exceptionOrNull() is IllegalArgumentException)
            assertEquals("REST /system/clock",setupEndpoint("/system/clock/print?private"))
            assertEquals("REST",setupEndpoint("/unknown/private"))
        }
    }
    @Test fun promptOnlyForConfirmedLegacyTrustSetting(){
        val settings=singletonReply("""[{"builtin-trust-anchors":"not-trusted"}]""")
        assertEquals(true,legacyTrust("7.20.8 (long-term)",settings))
        assertEquals(false,legacyTrust("7.21",settings))
        assertEquals(false,legacyTrust("7.18",settings))
        assertEquals(false,legacyTrust("7.20.8",settings.put("builtin-trust-anchors","trusted")))
        assertEquals(true,runCatching{singletonReply("[{},{}]")}.isFailure)
    }

    @Test fun setupDoesNotRequireDefaultAdminOrFullGroupName(){
        fun check(group:String,policy:String)=missingSetupPolicies("operator",listOf(
            org.json.JSONObject().put("name","operator").put("group",group)
        ),listOf(org.json.JSONObject().put("name",group).put("policy",policy)))
        val grants="read,write,test,ftp,sensitive,rest-api,policy"
        assertEquals(emptySet<String>(),check("full",grants))
        assertEquals(emptySet<String>(),check("custom",grants))
        assertEquals(setOf("test"),check("full",grants.replace("test","!test")))
        assertEquals(null,missingSetupPolicies("remote",emptyList(),emptyList()))
        val failure=RouterException("fetch not enough permissions private-token",500)
        val run=enrollmentFailure("run",failure,false)
        assertEquals(true,run.contains("Fetch denied"))
        assertEquals(false,run.contains("private-token"))
        assertEquals(false,enrollmentFailure("create",failure,false).contains("Fetch denied"))
    }
    @Test fun lateRouterReadCannotReplaceNewRouterState(){
        kotlinx.coroutines.runBlocking {
            var current=true
            var state="new"
            routerRead({current},{current=false;"old"}){state=it}
            routerRead({current},{error("stale read")}){error("stale publish")}
            assertEquals("new",state)
            routerRead({true},{"fresh"}){state=it}
            assertEquals("fresh",state)
        }
    }
    @Test fun routerSwitchStopsBatchWithoutRepeatingCompletedWrites(){
        kotlinx.coroutines.runBlocking {
            var current=true
            val writes=mutableListOf<Int>()
            val shown=mutableListOf<Int>()
            routerBatch(listOf(1,2,3),{current},{writes.add(it);if(it==2)current=false}){shown.add(it)}
            assertEquals(listOf(1,2),writes)
            assertEquals(listOf(1),shown)
            val cancel=kotlinx.coroutines.CancellationException()
            val failure=runCatching{routerBatch(listOf(4,5),{true},{writes.add(it);throw cancel})}.exceptionOrNull()
            assertEquals(cancel,failure)
            assertEquals(listOf(1,2,4),writes)
        }
    }
    @Test fun paymentUndoRestoresExactDateAndAmountWithoutChangingOtherSales(){
        val original=SaleEntry("bb:client:2026-11","2026-11-01",SaleEntry.BROADBAND,13.5,"client")
        val other=SaleEntry("hs:card:1","2026-11-01",SaleEntry.HOTSPOT,2.0,"card")
        assertEquals(listOf(other,original),restoreSale(listOf(other),original.id,original))
        assertEquals(listOf(other),restoreSale(listOf(original,other),original.id,null))
        assertEquals(listOf(other,original),restoreSale(listOf(other,original.copy(amount=20.0)),original.id,original))
    }
    @Test fun salesLedgerRetainsOriginalHistoryAndSeparatesOtherRouters(){
        assertEquals("sales_v1",SalesStore.ledgerName("A","A"))
        assertEquals("sales_v1_B",SalesStore.ledgerName("B","A"))
        assertEquals("sales_v1_C",SalesStore.ledgerName("C","A"))
    }
    @Test fun routeGrantNeedsConsistentIdentityAndLiveDeadlines(){
        val a=LicenceCheck.Window("BOARD1",90,120,110,"10.99.0.2")
        val b=a.copy(serial="BOARD2",ip="10.99.0.3")
        val rows=listOf(a,b,a.copy(serial="",ip=""))
        assertEquals("10.99.0.3",rows.uniqueTunnel("board2",100))
        assertEquals(listOf(a),rows.routerGrants(a.ip,null,100))
        assertEquals(listOf(a),rows.routerGrants(null,a.serial,100))
        assertEquals(0,rows.routerGrants(null,null,100).size)
        assertEquals(0,rows.routerGrants(a.ip,b.serial,100).size)
        assertEquals(0,rows.routerGrants("10.99.0.9",null,100).size)
        assertEquals(0,rows.routerGrants(a.ip,a.serial,110).size)
        assertEquals(0,listOf(a.copy(offline=200)).routerGrants(a.ip,a.serial,120).size)
        assertEquals(null,(rows+a.copy(ip="10.99.0.8")).uniqueTunnel(a.serial,100))
        assertEquals(listOf(a.copy(ip="")),listOf(a.copy(ip="")).routerGrants(a.ip,a.serial,100))
    }
    @Test fun widgetCountsSubscribersOnceAndDistinguishesUnavailableSessions(){
        val users=setOf("client","offline","disabled")
        val sessions=listOf("client","client","unknown")
        assertEquals(1 to 1,widgetTotals(users,sessions,true,setOf("disabled")))
        assertEquals(null to null,widgetTotals(users,emptyList(),false,emptySet()))
    }
    @Test fun reminderMatchesNameAccountAndFormattedNumbers(){
        fun matches(q:String)=matchesReminder(q,"أحمد","Client32","093 700","96393700")
        for(q in listOf("","أحم","client٣٢","٠٩٣-٧","۹۶۳۹۳")) assertEquals(true,matches(q))
        assertEquals(false,matches("unrelated93"))
    }
    @Test fun widgetRejectsRatesFromOtherContextsOrStaleSamples(){
        val sample=WidgetRate("account","router","ether1",100L,20L to 5L)
        assertEquals(20L to 5L,sample.current("account","router","ether1",20100L))
        assertEquals(null,sample.current("other","router","ether1",101L))
        assertEquals(null,sample.current("account","other","ether1",101L))
        assertEquals(null,sample.current("account","router","ether2",101L))
        assertEquals(null,sample.current("account","router","ether1",20101L))
        assertEquals(null,sample.current("account","router","ether1",99L))
    }
    @Test fun widgetKeepsPriorityAndPaginates(){
        assertEquals(listOf(listOf(5),listOf(2),listOf(0)),widgetPages("5,2,5,0,9",96))
        assertEquals(listOf(listOf(5,2,0)),widgetPages("5,2,0",200))
        assertEquals(listOf(0,1,2,3),widgetPages("",0).flatten())
    }
    private fun mode(registered:Boolean=false, tunnel:Boolean=false, scheduler:Boolean=false,
                     user:String?=null, cert:Boolean=false, groupOnly:Boolean=false, saved:Boolean=false) =
        RouterLifecycle.setupMode(registered,tunnel,scheduler,user,cert,groupOnly,saved)

    @Test fun cleanRouterStartsNewSetup() {
        assertEquals(SetupMode.Install,mode())
    }

    @Test fun localInstallationWithoutAccountRowIsRepaired() {
        assertEquals(SetupMode.Repair,mode(tunnel=true))
        assertEquals(SetupMode.Repair,mode(scheduler=true))
        assertEquals(SetupMode.Repair,mode(user="ARAM-TEK - Management Account"))
        assertEquals(SetupMode.Repair,mode(cert=true))
        assertEquals(SetupMode.Repair,mode(groupOnly=true,saved=true))
    }

    @Test fun serverRegistrationStillSelectsRepair() {
        assertEquals(SetupMode.Repair,mode(registered=true))
        assertEquals(SetupMode.Repair,mode(registered=true,tunnel=true))
    }

    @Test fun ambiguousOwnershipStillRequiresReview() {
        assertEquals(SetupMode.Review,mode(user=""))
        assertEquals(SetupMode.Review,mode(registered=true,user=""))
        assertEquals(SetupMode.Review,mode(groupOnly=true))
        assertEquals(SetupMode.Repair,mode(user="",scheduler=true))
    }

    @Test fun handoverIgnoresOrderingAndKeepsRetryDeadlines(){
        val a=routeFingerprint(mapOf("1" to listOf("b","a"),"2" to emptyList()))
        assertEquals(a,routeFingerprint(mapOf("2" to emptyList(),"1" to listOf("a","b"))))
        assertEquals(false,a==routeFingerprint(mapOf("1" to listOf("a","b"))))
        assertEquals(false,a==routeFingerprint(mapOf("1" to listOf("c"),"2" to emptyList())))
        assertEquals(30000L,routePollDelay(true,false,30000L))
        assertEquals(10000L,routePollDelay(true,true,30000L))
        assertEquals(3000L,routePollDelay(false,false,30000L))
        assertEquals(800L,routePollDelay(true,false,800L))
        assertEquals(350L,routePollDelay(true,false,-1L))
    }

    @Test fun retryOnceOnAutomaticLanOnly() {
        kotlinx.coroutines.runBlocking {
            var attempts = 0
            var pauses = 0
            val ok = localRouteReady(0, true, true, { pauses++ }) {
                if (++attempts == 1) throw RouterUnreachable("timeout")
                true
            }
            assertEquals(true, ok)
            assertEquals(2, attempts)
            assertEquals(1, pauses)
            for ((mode, lan) in listOf(1 to true, 0 to false)) {
                assertEquals(false, localRouteReady(mode,true,lan,{ error("unwanted retry") }) {
                    throw RouterUnreachable("timeout")
                })
            }
            assertEquals(false,localRouteReady(2,true,true) { error("VPN only") })
            assertEquals(false,localRouteReady(0,false,true) { error("no local address") })
            assertEquals(false,localRouteReady(0,true,true,{ error("identity rejected") }) { false })
        }
    }

    @Test fun cancelledRouteCheckDoesNotBecomeVpnFallback() {
        kotlinx.coroutines.runBlocking {
            val result=runCatching {
                localRouteReady(0,true,true,{ error("cancelled") }) {
                    throw kotlinx.coroutines.CancellationException("route changed")
                }
            }
            assertEquals(true,result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        }
    }

    @Test fun setupProbeRetriesOnlyTransientChecks(){
        kotlinx.coroutines.runBlocking {
            for(detail in listOf("dns failure","connection timed out")){
                var calls=0
                checkedFetch(false,{error("mode")},{}) {
                    if(++calls==1) throw RouterException(detail,500)
                }
                assertEquals(2,calls)
            }
            val cases=listOf(
                Triple(500,"not allowed by device-mode",FetchIssue.MODE),
                Triple(500,"not enough permissions",FetchIssue.RIGHTS),
                Triple(401,"",FetchIssue.LOGIN), Triple(403,"",FetchIssue.RIGHTS),
                Triple(500,"certificate expired",FetchIssue.TLS),
                Triple(500,"no route to host",FetchIssue.NETWORK),
                Triple(500,"unknown confidential string",FetchIssue.UNKNOWN))
            for((code,detail,expected) in cases){
                var calls=0
                val result=runCatching { checkedFetch(true,{false},{error("retry")}) {
                    calls++;throw RouterException(detail,code)
                }}.exceptionOrNull()
                assertEquals(1,calls)
                assertEquals(true,result is SetupFailure)
                assertEquals(fetchMessage(expected,code,true),result?.message)
            }
        }
    }

    @Test fun distinguishRouterLinkFromFetchAndReadSingletonMode(){
        assertEquals(true,fetchDisabled("""[{"fetch":"no"}]"""))
        assertEquals(true,fetchDisabled("""{"fetch":false}"""))
        assertEquals(false,fetchDisabled("""[{"fetch":"yes"}]"""))
        assertEquals(false,fetchDisabled("[]"))
        assertEquals(false,fetchDisabled("""[{"fetch":false},{}]"""))
        assertEquals(FetchIssue.RIGHTS,fetchIssue(500,"insufficient permissions"))
        kotlinx.coroutines.runBlocking {
            val failure=runCatching { checkedFetch(true,{error("mode")},{error("retry")}) {
                throw RouterUnreachable("timeout private details")
            }}.exceptionOrNull()
            assertEquals(fetchMessage(FetchIssue.LINK,0,true),failure?.message)
        }
    }

    @Test fun setupProbeKeepsTrustFlowAndCancellation(){
        kotlinx.coroutines.runBlocking {
            val blocked=runCatching{ checkedFetch(false,{true}){
                throw RouterException("generic",500)
            }}.exceptionOrNull()
            assertEquals(fetchMessage(FetchIssue.MODE,500,false),blocked?.message)
            val ca=RouterException("no trusted CA certificate found",500)
            assertEquals(ca,runCatching{checkedFetch(false,{false}){throw ca}}.exceptionOrNull())
            val cancel=kotlinx.coroutines.CancellationException()
            assertEquals(cancel,runCatching{checkedFetch(false,{false}){throw cancel}}.exceptionOrNull())
            var calls=0
            val timeout=runCatching {checkedFetch(false,{false},{}) {
                calls++;throw RouterException("timeout",500)
            }}.exceptionOrNull()
            assertEquals(2,calls)
            assertEquals(fetchMessage(FetchIssue.TIMEOUT,500,false),timeout?.message)
        }
    }
}
