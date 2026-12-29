package com.ispmanager.app.data

import com.jcraft.jsch.ChannelSftp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import kotlin.random.Random

/** Thrown only when no delivery mechanism (REST, nor SSH/SFTP if available) could write a given file, or a restore finds nothing for the given [HotspotPushResult.backupId]. */
class HotspotPushException(message: String) : Exception(message)

/** The three standard hotspot page names this app manages. */
val HOTSPOT_PAGE_NAMES = listOf("login.html", "status.html", "logout.html")

/**
 * The result of one [HotspotPush.pushHotspotPages] call: what each page's contents were right
 * before this push (null if it did not exist yet), and the id under which those old contents
 * were durably saved as `.bak` files on the router itself — null when there was nothing to
 * back up at all (every page was previously empty, e.g. a hotspot that was never customized).
 */
data class HotspotPushResult(val previous: Map<String, String?>, val backupId: String?)

/**
 * Pushes the three hotspot pages to a router's hotspot `html-directory`, over
 * RouterOS's REST file API first and the app's existing SSH/SFTP connection as
 * a fallback, keeping whatever was there before as a backup file on the router
 * itself (not just in the app), so it survives even if the app is reinstalled
 * before anyone restores it.
 */
object HotspotPush {
    // REST is tried first, SSH/SFTP as fallback. This has not yet been confirmed against a real
    // router from this session (no device reachable here) — the plan's Task 3 Step 3 real-router
    // check is still owed; if REST turns out to fail specifically on the html-directory subpath,
    // swap the order below so SFTP is tried first.

    /**
     * [pages] keys are from [HOTSPOT_PAGE_NAMES]. For every one of those names that already had
     * contents, writes the old contents to `"$htmlDirectory/$name.$backupId.bak"` before
     * overwriting the live file, so [restoreHotspotPages] can bring it back later even from a
     * different app install. A partial success (some files written, one failed) still returns
     * what did get backed up/written; [HotspotPushException] is thrown only for the file where
     * nothing worked, after the others in [pages] have already been attempted.
     */
    suspend fun pushHotspotPages(
        api: RouterApi,
        conn: RouterConn,
        htmlDirectory: String,
        pages: Map<String, String>,
        sshCreds: SshCreds?,
        sshSecrets:SectorSecrets?=null
    ): HotspotPushResult = withContext(Dispatchers.IO) {
        val previous = mutableMapOf<String, String?>()
        val backupId = newBackupId()
        var anyBackedUp = false
        var firstFailure: String? = null
        for ((name, contents) in pages) {
            val path = "$htmlDirectory/$name"
            val old = api.readFile(path)
            previous[name] = old
            if (old != null) {
                // A page that already has contents must not be overwritten unless its backup
                // actually landed on the router first — the confirm dialog promises the old
                // page "will be kept as a backup, not deleted", so a failed backup write is this
                // file's failure too, and the live file is left untouched rather than clobbered.
                if (!writeWithFallback(api, conn, sshCreds,sshSecrets, "$path.$backupId.bak", old)) {
                    if (firstFailure == null) {
                        firstFailure = "Could not back up the existing $name before replacing it (tried REST${if (sshCreds != null) " and SSH" else ""})."
                    }
                    continue
                }
                anyBackedUp = true
            }
            val wrote = writeWithFallback(api, conn, sshCreds,sshSecrets, path, contents)
            if (!wrote && firstFailure == null) {
                firstFailure = "Could not write $name to the router (tried REST${if (sshCreds != null) " and SSH" else ""})."
            }
        }
        if (firstFailure != null) throw HotspotPushException(firstFailure)
        HotspotPushResult(previous, if (anyBackedUp) backupId else null)
    }

    /**
     * Restores the hotspot pages backed up under [backupId] by a previous [pushHotspotPages]
     * call, writing each `.bak` file that still exists back to its live name. Returns the set of
     * page names actually restored (a name is skipped, not failed, if its backup is missing —
     * e.g. it had no previous contents at push time). Throws [HotspotPushException] only when
     * none of the three names has a backup under this id at all.
     */
    suspend fun restoreHotspotPages(
        api: RouterApi,
        conn: RouterConn,
        htmlDirectory: String,
        backupId: String,
        sshCreds: SshCreds?,
        sshSecrets:SectorSecrets?=null
    ): Set<String> = withContext(Dispatchers.IO) {
        val restored = mutableSetOf<String>()
        var anyBackupFound = false
        for (name in HOTSPOT_PAGE_NAMES) {
            val backupPath = "$htmlDirectory/$name.$backupId.bak"
            val contents = api.readFile(backupPath) ?: continue
            anyBackupFound = true
            if (writeWithFallback(api, conn, sshCreds,sshSecrets, "$htmlDirectory/$name", contents)) restored.add(name)
        }
        if (!anyBackupFound) throw HotspotPushException("No backup found for this id.")
        if (restored.isEmpty()) throw HotspotPushException("A backup was found but could not be written back to the router (tried REST${if (sshCreds != null) " and SSH" else ""}).")
        restored
    }

    private fun newBackupId(): String {
        val chars = "0123456789abcdefghijklmnopqrstuvwxyz"
        return (1..10).map { chars[Random.nextInt(chars.length)] }.joinToString("")
    }

    /** Writes [contents] to [path] via REST, falling back to SSH/SFTP if REST fails and [sshCreds] is available. Returns whether either mechanism succeeded. */
    private suspend fun writeWithFallback(api: RouterApi, conn: RouterConn, sshCreds: SshCreds?,sshSecrets:SectorSecrets?, path: String, contents: String): Boolean {
        try {
            api.writeFile(path, contents)
            return true
        } catch(e:VerifyHttps){throw e}
        catch(e:RouterTlsFailure){throw e}
        catch (e: RouterException) {
            // Fall through to SSH/SFTP below.
        }
        if (sshCreds != null && sshSecrets!=null) {
            try {
                api.ensureCurrentRoute()
                sftpWrite(api.connection().host, sshCreds,sshSecrets,path, contents)
                return true
            } catch(e:SshApprovalRequired){throw e}
            catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch (e: Exception) {
                // Both mechanisms failed for this file.
            }
        }
        return false
    }

    /** Writes [contents] to [path] on the router over SFTP, since a RouterOS SSH shell has no POSIX filesystem to pipe bytes into directly. */
    private fun sftpWrite(host: String, creds: SshCreds,secrets:SectorSecrets, path: String, contents: String) {
        val session = SectorSsh.openSession(host, creds, secrets)
        try {
            val channel = session.openChannel("sftp") as ChannelSftp
            channel.connect(5000)
            try {
                channel.put(ByteArrayInputStream(contents.toByteArray(Charsets.UTF_8)), path)
            } finally {
                channel.disconnect()
            }
        } finally {
            session.disconnect()
        }
    }
}
