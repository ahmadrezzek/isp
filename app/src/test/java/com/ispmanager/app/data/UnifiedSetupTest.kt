package com.ispmanager.app.data

import com.ispmanager.app.data.RouterLifecycle.SetupMode
import org.junit.Assert.assertEquals
import org.junit.Test

class UnifiedSetupTest {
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
}
