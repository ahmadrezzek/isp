package com.ispmanager.app.data

import com.ispmanager.app.data.RouterLifecycle.SetupMode
import org.junit.Assert.assertEquals
import org.junit.Test

class UnifiedSetupTest {
    @Test fun reminderMatchesNameAccountAndFormattedNumbers(){
        fun matches(q:String)=matchesReminder(q,"أحمد","Client32","093 700","96393700")
        for(q in listOf("","أحم","client٣٢","٠٩٣-٧","۹۶۳۹۳")) assertEquals(true,matches(q))
        assertEquals(false,matches("unrelated93"))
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
}
