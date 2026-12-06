package com.ispmanager.app.data

import com.jcraft.jsch.ChannelSftp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

/** Thrown only when no delivery mechanism (REST, nor SSH/SFTP if available) could write a given file. */
class HotspotPushException(message: String) : Exception(message)

/**
 * Pushes the three hotspot pages to a router's hotspot `html-directory`, over
 * RouterOS's REST file API first and the app's existing SSH/SFTP connection as
 * a fallback, keeping whatever was there before so it can be restored later.
 */
object HotspotPush {
    // REST is tried first, SSH/SFTP as fallback. This has not yet been confirmed against a real
    // router from this session (no device reachable here) — the plan's Task 3 Step 3 real-router
    // check is still owed; if REST turns out to fail specifically on the html-directory subpath,
    // swap the order below so SFTP is tried first.

    /**
     * [pages] keys are "login.html", "status.html", "logout.html". Returns, for each of those
     * same names, its previous contents (null if it did not exist before this push). A partial
     * success (some files written, one failed) still returns what did get backed up/written;
     * [HotspotPushException] is thrown only for the file where nothing worked, after the others
     * in [pages] have already been attempted.
     */
    suspend fun pushHotspotPages(
        api: RouterApi,
        conn: RouterConn,
        htmlDirectory: String,
        pages: Map<String, String>,
        sshCreds: SshCreds?
    ): Map<String, String?> = withContext(Dispatchers.IO) {
        val previous = mutableMapOf<String, String?>()
        var firstFailure: String? = null
        for ((name, contents) in pages) {
            val path = "$htmlDirectory/$name"
            previous[name] = api.readFile(path)
            var wrote = false
            try {
                api.writeFile(path, contents)
                wrote = true
            } catch (e: RouterException) {
                // Fall through to SSH/SFTP below.
            }
            if (!wrote && sshCreds != null) {
                try {
                    sftpWrite(conn.host, sshCreds, path, contents)
                    wrote = true
                } catch (e: Exception) {
                    // Both mechanisms failed for this file; recorded below.
                }
            }
            if (!wrote && firstFailure == null) {
                firstFailure = "Could not write $name to the router (tried REST${if (sshCreds != null) " and SSH" else ""})."
            }
        }
        if (firstFailure != null) throw HotspotPushException(firstFailure)
        previous
    }

    /** Writes [contents] to [path] on the router over SFTP, since a RouterOS SSH shell has no POSIX filesystem to pipe bytes into directly. */
    private fun sftpWrite(host: String, creds: SshCreds, path: String, contents: String) {
        val session = SectorSsh.openSession(host, creds, null)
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
