package com.ispmanager.app.data

import org.junit.Assert.*
import org.junit.Test

class NetworkDoctorTest {
    private fun node(id:String,parent:String?)=MapNode(id,id,MapKind.SECTOR,parent,0f,0f)
    private val map=MapLayout(listOf(node("root",null),node("tx","root"),node("rx","tx"),node("tower","rx"),node("sector","tower"),node("client","sector")),160f,600f)
    private val groups=setOf("tower")
    @Test fun isolatesFirstUnreachableAndCountsObservedFailures(){
        val r=diagnoseNetwork(map,mapOf("root" to DoctorReach.UP,"tx" to DoctorReach.UP,"rx" to DoctorReach.DOWN,"sector" to DoctorReach.DOWN,"client" to DoctorReach.DOWN),groups)
        assertEquals("rx",r.findings.single().node.id)
        assertEquals(2,r.findings.single().affected)
        assertEquals(DoctorReason.FIRST_UNREACHABLE,r.findings.single().reason)
        assertEquals(0,r.unknown)
    }
    @Test fun reachableDescendantContradictsTotalPathFailure(){
        val r=diagnoseNetwork(map,mapOf("root" to DoctorReach.UP,"tx" to DoctorReach.DOWN,"rx" to DoctorReach.UP),groups)
        assertEquals(DoctorReason.DOWNSTREAM_REACHABLE,r.findings.single().reason)
    }
    @Test fun unknownIsNotDownAndDoesNotProveCause(){
        val r=diagnoseNetwork(map,mapOf("root" to DoctorReach.UP,"rx" to DoctorReach.DOWN),groups)
        assertEquals(DoctorReason.UPSTREAM_UNKNOWN,r.findings.single().reason)
        assertEquals(3,r.unknown)
        assertEquals(DoctorReach.UNKNOWN,doctorNetwatch(listOf("up","down")))
        assertEquals(DoctorReach.UNKNOWN,doctorNetwatch(listOf("unknown")))
        assertEquals(DoctorReach.DOWN,doctorNetwatch(listOf("DOWN")))
    }
}
