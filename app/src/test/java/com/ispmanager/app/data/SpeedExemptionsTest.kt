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
            assertEquals(if (id == Addons.PUBG) 6 else 4, spec.mangle.size)
            assertEquals(spec.mangle.size, spec.mangle.map { it.comment }.distinct().size)
            assertEquals(setOf("tcp", "udp"), spec.mangle.map { it.fields.toMap()["protocol"] }.toSet())
            for (rule in spec.mangle) {
                val fields = rule.fields.toMap()
                assertFalse("port" in fields)
                val numbers = listOf("src-port", "dst-port").sumOf { key ->
                    fields.getValue(key).split(',', '-').size
                }
                assertTrue(numbers <= 15)
                for (key in listOf("src-port", "dst-port")) {
                    for (token in fields.getValue(key).split(',')) {
                        val range = token.substringBefore('-').toInt()..token.substringAfter('-').toInt()
                        assertFalse(80 in range || 443 in range)
                    }
                }
                assertFalse(rule.fields.any { it.first.contains("address") })
            }
            val old = Addons.legacyRules.getValue(id).map { it.comment }.toSet()
            for (comment in old) {
                assertEquals(AddonState.PARTIAL, Addons.state(spec, snapshot(spec, setOf(comment))))
            }
            assertEquals(AddonState.ON, Addons.state(spec, snapshot(spec)))
        }
    }

    @Test fun pubgUdpCoverageInBothDirections() {
        val rules = Addons.specs.getValue(Addons.PUBG).mangle.filter { it.fields.toMap()["protocol"] == "udp" }
        val expected = "10000-10100,10491,10612,11140,11455,12235,13748,13894,13972,17000,17500,20000-20002"
        for ((direction, key) in listOf("upload" to "dst-port", "download" to "src-port")) {
            val actual = rules.filter { it.comment.endsWith(direction) }
                .joinToString(",") { it.fields.toMap().getValue(key) }
            assertEquals(expected, actual)
        }
    }

    @Test fun shamCashNeedsAllSevenHosts() {
        val spec = Addons.specs.getValue(Addons.SHAM_CASH)
        assertTrue(spec.needsDns)
        val hosts = requireNotNull(spec.dns)
        assertEquals(7, hosts.domains.toSet().size)
        val full = snapshot(spec)
        for (missing in hosts.domains) {
            val partial = AddonSnapshot(mapOf(hosts.list to (hosts.domains.toSet() - missing)),
                full.mangleComments, emptySet(), full.queues, emptySet(), emptyList())
            assertEquals(AddonState.PARTIAL, Addons.state(spec, partial))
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
            val suffix = if (id != Addons.TELEGRAM) "address-list" else "address"
            val sources = fields.mapNotNull { it["src-$suffix"] }
            assertTrue(sources.isNotEmpty())
            assertEquals(sources, fields.mapNotNull { it["dst-$suffix"] })
        }
    }
}
