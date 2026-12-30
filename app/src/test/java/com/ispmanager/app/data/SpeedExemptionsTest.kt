package com.ispmanager.app.data

import org.junit.Assert.*
import org.junit.Test

class SpeedExemptionsTest {
    private fun snapshot(spec: AddonSpec, extra: Set<String> = emptySet()): AddonSnapshot {
        val queue = requireNotNull(spec.queue)
        return AddonSnapshot(
            spec.dns?.let { mapOf(it.list to it.domains.toSet()) }.orEmpty(),
            spec.mangle.map { it.comment }.toSet() + extra, emptySet(),
            mapOf(queue.name to queue.mark), emptySet(), emptyList()
        )
    }

    @Test fun portOnlyRulesReplaceLegacyMatchers() {
        for (id in listOf(Addons.WHATSAPP, Addons.PUBG)) {
            val spec = Addons.specs.getValue(id)
            assertFalse(spec.needsDns)
            assertNull(spec.dns)
            assertEquals(2, spec.mangle.size)
            assertEquals(setOf("tcp", "udp"), spec.mangle.map { it.fields.toMap()["protocol"] }.toSet())
            for (rule in spec.mangle) {
                assertTrue(rule.fields.toMap().getValue("port").isNotBlank())
                assertFalse(rule.fields.any { it.first.contains("address") })
            }
            val old = Addons.legacyRules.getValue(id).map { it.comment }.toSet()
            assertEquals(AddonState.PARTIAL, Addons.state(spec, snapshot(spec, old)))
            assertEquals(AddonState.ON, Addons.state(spec, snapshot(spec)))
        }
    }

    @Test fun newExemptionsAreIndependent() {
        val ids = listOf(Addons.SHAM_CASH, Addons.TELEGRAM, Addons.AI)
        for (id in ids) {
            val spec = Addons.specs.getValue(id)
            val states = Addons.states(snapshot(spec))
            assertEquals(AddonState.ON, states[id])
            assertTrue(states.filterKeys { it != id }.values.all { it == AddonState.OFF })
            assertEquals(id != Addons.TELEGRAM, spec.needsDns)
            val fields = spec.mangle.map { it.fields.toMap() }
            val suffix = if (spec.needsDns) "address-list" else "address"
            val sources = fields.mapNotNull { it["src-$suffix"] }
            assertTrue(sources.isNotEmpty())
            assertEquals(sources, fields.mapNotNull { it["dst-$suffix"] })
        }
    }
}
