package com.ispmanager.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.security.SecureRandom

/** What was found on a receiver dish (or any airOS radio) without touching it. */
data class DishProbe(
    val firmware: String,
    val name: String,
    val ssid: String,
    /** "managed" is a station (a receiver); "master" is an access point. */
    val mode: String,
    val hasKey: Boolean
) {
    val isStation: Boolean get() = mode.isBlank() || mode.equals("managed", true) || mode.equals("sta", true)
}

class DishException(message: String) : Exception(message)

/** Reads and changes Ubiquiti airOS radios over SSH. Passwords and keys are never printed or logged. */
object DishSsh {
    private const val TAG_ROLLBACK = "/tmp/app-rollback.pid"

    /** Only plain characters, so the value can be placed inside a single-quoted sed command safely. */
    fun cleanValue(v: String, min: Int, max: Int): Boolean =
        v.length in min..max && v.all { it.code in 32..126 && it !in "'\"\\|&$`" }

    private suspend fun run(host: String, c: SshCreds, command: String, secrets: SectorSecrets? = null): String =
        withContext(Dispatchers.IO) { SectorSsh.exec(host, c, secrets, command, 6000) }

    suspend fun probe(host: String, c: SshCreds, secrets: SectorSecrets? = null): DishProbe {
        // The key itself is never read: sed blanks it before it leaves the radio.
        val out = run(
            host, c,
            "echo '##VER'; cat /etc/version 2>/dev/null; echo '##CFG'; " +
                "grep -E '^(wireless\\.1\\.ssid|resolv\\.host\\.1\\.name|radio\\.1\\.mode|wireless\\.1\\.mode|users\\.1\\.name)=|\\.psk=' /tmp/system.cfg " +
                "| sed 's/\\.psk=.*/.psk=SET/'",
            secrets
        )
        val ver = out.substringAfter("##VER", "").substringBefore("##CFG").trim().lineSequence().firstOrNull().orEmpty()
        val cfg = out.substringAfter("##CFG", "").lines().mapNotNull { l ->
            val i = l.indexOf('='); if (i > 0) l.substring(0, i).trim() to l.substring(i + 1).trim() else null
        }
        val map = cfg.toMap()
        if (ver.isBlank() && map.isEmpty()) throw DishException("This does not look like a Ubiquiti radio.")
        return DishProbe(
            firmware = ver,
            name = map["resolv.host.1.name"].orEmpty(),
            ssid = map["wireless.1.ssid"].orEmpty(),
            mode = map["radio.1.mode"] ?: map["wireless.1.mode"] ?: "",
            hasKey = cfg.any { it.first.endsWith(".psk") && it.second == "SET" }
        )
    }

    /** Waits until SSH answers again (a radio takes about a minute to restart). */
    suspend fun waitUntilReachable(host: String, c: SshCreds, seconds: Int, secrets: SectorSecrets? = null): DishProbe? {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < end) {
            try { return probe(host, c, secrets) } catch (e: Exception) { /* not back yet */ }
            delay(6000)
        }
        return null
    }

    /**
     * Writes the new name and key into the running configuration only and restarts the wireless.
     * A reboot is scheduled in 15 minutes: unless [confirmWireless] cancels it, the radio returns
     * to the configuration saved on its flash.
     */
    suspend fun stageWireless(host: String, c: SshCreds, ssid: String, key: String, secrets: SectorSecrets? = null) {
        require(cleanValue(ssid, 1, 32)) { "Invalid SSID" }
        require(cleanValue(key, 8, 63)) { "Invalid key" }
        val out = run(
            host, c,
            "grep -q '\\.psk=' /tmp/system.cfg || { echo NOKEY; exit 1; }; " +
                "grep -q '^wireless\\.1\\.ssid=' /tmp/system.cfg || { echo NOSSID; exit 1; }; " +
                "cp /tmp/system.cfg /tmp/system.cfg.app-bak; " +
                "nohup sh -c 'sleep 900; reboot' >/dev/null 2>&1 & echo \$! > $TAG_ROLLBACK; " +
                "sed -i 's|^wireless\\.1\\.ssid=.*|wireless.1.ssid=$ssid|' /tmp/system.cfg; " +
                "sed -i 's|^\\([A-Za-z0-9_.]*\\.psk\\)=.*|\\1=$key|' /tmp/system.cfg; " +
                "nohup /usr/etc/rc.d/rc.softrestart >/dev/null 2>&1 & echo STAGED",
            secrets
        )
        when {
            "NOKEY" in out -> throw DishException("This radio has no wireless key (open network?). Not changed.")
            "NOSSID" in out -> throw DishException("The configuration has no SSID line. Not changed.")
            "STAGED" !in out -> throw DishException("The radio did not confirm the change.")
        }
    }

    /** The radio answers on the new network: cancel the automatic reboot and save to flash. */
    suspend fun confirmWireless(host: String, c: SshCreds, ssid: String, secrets: SectorSecrets? = null) {
        val p = probe(host, c, secrets)
        if (p.ssid != ssid) throw DishException("The radio still shows the old name; not saved.")
        val out = run(
            host, c,
            "kill \$(cat $TAG_ROLLBACK 2>/dev/null) 2>/dev/null; cfgmtd -w -p /etc/ && echo SAVED",
            secrets
        )
        if ("SAVED" !in out) throw DishException("Could not save the configuration on the radio.")
    }

    private val salts = "./0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"

    private fun newSalt(): String {
        val r = SecureRandom()
        return (1..8).map { salts[r.nextInt(salts.length)] }.joinToString("")
    }

    /** Changes the radio's login password, saves it, restarts the radio and checks the new password works. */
    suspend fun changePassword(host: String, c: SshCreds, newPassword: String, secrets: SectorSecrets? = null) {
        require(cleanValue(newPassword, 6, 40)) { "Invalid password" }
        require(cleanValue(c.user, 1, 32)) { "Invalid user name" }
        val hash = Md5Crypt.hash(newPassword, newSalt())
        val out = run(
            host, c,
            "grep -q '^users\\.1\\.password=' /tmp/system.cfg || { echo NOUSER; exit 1; }; " +
                "[ \"\$(grep '^users\\.1\\.name=' /tmp/system.cfg | cut -d= -f2)\" = '${c.user}' ] || { echo OTHERUSER; exit 1; }; " +
                "cp /tmp/system.cfg /tmp/system.cfg.app-bak; " +
                "sed -i 's|^users\\.1\\.password=.*|users.1.password=$hash|' /tmp/system.cfg; " +
                "if cfgmtd -w -p /etc/; then echo SAVED; nohup sh -c 'sleep 2; reboot' >/dev/null 2>&1 & fi",
            secrets
        )
        when {
            "NOUSER" in out -> throw DishException("The radio has no user password entry. Not changed.")
            "OTHERUSER" in out -> throw DishException("This login is not the radio's main user. Not changed.")
            "SAVED" !in out -> throw DishException("The radio did not confirm the change.")
        }
        delay(15000)
        val back = waitUntilReachable(host, c.copy(password = newPassword), 150, secrets)
            ?: throw DishException("Saved, but the radio did not answer with the new password yet. Check it.")
        if (back.firmware.isBlank() && back.ssid.isBlank()) throw DishException("Unexpected answer after the change.")
    }

    fun generate(length: Int = 14): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        val r = SecureRandom()
        return (1..length).map { chars[r.nextInt(chars.length)] }.joinToString("")
    }
}
