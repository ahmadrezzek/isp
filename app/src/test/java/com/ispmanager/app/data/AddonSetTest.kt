package com.ispmanager.app.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonSetTest {
    private fun spec(id: String) = Addons.specs.getValue(id)

    private fun row(rule: AddonRule, comment: String) = JSONObject().put("comment", comment).also { row ->
        rule.fields.forEach { (k, v) -> row.put(k, v) }
    }

    @Test fun whatsappAndPubgMatchPortsOnly() {
        for (id in listOf(Addons.WHATSAPP, Addons.PUBG)) {
            val s = spec(id)
            assertNull(s.dns)
            assertTrue(!s.needsDns)
            assertEquals(listOf("tcp", "udp"), s.mangle.map { it.fields.toMap().getValue("protocol") }.sorted())
        }
    }

    @Test fun rulesOfTheEarlierVersionAreStillRecognised() {
        for (id in listOf(Addons.WHATSAPP, Addons.PUBG)) {
            assertEquals(4, spec(id).retired.size)
            spec(id).retired.forEach {
                assertEquals(it.comment, RouterTags.known(row(it, RouterTags.rule(it.comment))))
            }
        }
    }

    @Test fun oldPortRulesAreReplacedNotCounted() {
        for (id in listOf(Addons.WHATSAPP, Addons.PUBG)) {
            val s = spec(id)
            s.retired.forEach {
                val old = row(it, RouterTags.rule(it.comment))
                assertTrue(RouterTags.retired(old, s))
                assertNull(RouterTags.current(old))
            }
            s.mangle.forEach {
                val now = row(it, RouterTags.rule(it.comment))
                assertTrue(!RouterTags.retired(now, s))
                assertEquals(it.comment, RouterTags.current(now))
            }
        }
    }

    @Test fun addressAddOnsAreOnOnlyWithAllTheirAddresses() {
        for (id in listOf(Addons.TELEGRAM, Addons.SHAMCASH)) {
            val s = spec(id)
            val a = requireNotNull(s.addresses)
            val q = requireNotNull(s.queue)
            fun snap(entries: Set<String>) = AddonSnapshot(
                emptyMap(), s.mangle.map { it.comment }.toSet(), emptySet(), mapOf(q.name to q.mark),
                emptySet(), emptyList(), addresses = mapOf(a.list to entries)
            )
            assertEquals(AddonState.ON, Addons.state(s, snap(a.entries.toSet())))
            assertEquals(AddonState.PARTIAL, Addons.state(s, snap(a.entries.drop(1).toSet())))
        }
    }

    @Test fun removalOwnsOnlyTheAppsOwnAddresses() {
        fun entry(comment: String, address: String) =
            JSONObject().put("list", Addons.SHAMCASH_LIST).put("address", address).put("comment", comment)
        val path = "/ip/firewall/address-list"
        assertTrue(RouterLifecycle.owned(path, entry("ARAM-TEK - ShamCash Speed Bypass", "shamcash.sy")))
        assertTrue(RouterLifecycle.owned(path, entry("SHAM-CASH", "api.shamcash.sy")))
        assertTrue(!RouterLifecycle.owned(path, entry("mine", "shamcash.sy")))
        assertTrue(!RouterLifecycle.owned(path, entry("SHAM-CASH", "example.com")))
    }

    @Test fun namesUsedOnTheRouter() {
        assertEquals("ARAM-TEK - FreeFire Speed Bypass", RouterTags.queue("FreeFire"))
        assertEquals("ARAM-TEK - Telegram Speed Bypass - download", RouterTags.rule("FREE: Telegram download"))
    }
}
