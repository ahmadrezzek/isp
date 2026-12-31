package com.ispmanager.app.data

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import com.jcraft.jsch.Session
import java.security.MessageDigest
import java.util.Base64

internal fun sshSha256(key:ByteArray):String="SHA256:"+Base64.getEncoder().withoutPadding()
    .encodeToString(MessageDigest.getInstance("SHA-256").digest(key))

// Only SHA-256 pins are accepted. Older MD5 display fingerprints require explicit re-verification.
internal fun canonicalSshPin(pin:String?):String? {
    val raw=pin?.removePrefix("SHA256:")?.trimEnd('=') ?: return null
    if(!raw.matches(Regex("[A-Za-z0-9+/]{43}")))return null
    return runCatching { if(Base64.getDecoder().decode(raw).size==32)"SHA256:$raw" else null }.getOrNull()
}

/** JSch calls check during key exchange, BEFORE password or keyboard-interactive authentication. */
internal class StrictSshRepository(
    expected: String?,
    private val checkRoute: () -> Unit = {},
    rememberFirst: ((String) -> Boolean)? = null
) : HostKeyRepository {
    // A stored, even outdated, identity is never eligible for first-use enrollment.
    private val enroll = rememberFirst.takeIf { expected == null }
    var pin = canonicalSshPin(expected)
        private set
    @Volatile var seen:String?=null
        private set
    override fun check(host:String,key:ByteArray):Int {
        checkRoute()
        val fp = sshSha256(key)
        seen = fp
        if (pin == null && enroll?.invoke(fp) == true) pin = fp
        return if(fp==pin)HostKeyRepository.OK else if(pin==null)HostKeyRepository.NOT_INCLUDED else HostKeyRepository.CHANGED
    }
    override fun add(k:HostKey,u:UserInfo?) {}
    override fun remove(h:String,t:String?) {}
    override fun remove(h:String,t:String?,k:ByteArray?) {}
    override fun getKnownHostsRepositoryID()="ARAM-TEK"
    override fun getHostKey()=emptyArray<HostKey>()
    override fun getHostKey(h:String?,t:String?)=emptyArray<HostKey>()
}

/** A decision applies to one address, port and trust scope only. */
internal data class SshApproval(val host:String,val port:Int,val fingerprint:String?,val previous:String?,val legacy:Boolean=false, val dishOnly:Boolean=false)
/** New identities and legacy requests can be reviewed together. A changed fingerprint never is. */
internal fun batchApprovals(all:List<SshApproval>)=all.filter{it.previous==null}

internal class SshApprovalRequired(val approval:SshApproval):Exception(
    if(approval.legacy)tr("Review legacy SSH compatibility before retrying.") else tr("Verify the SSH host fingerprint before retrying."))

/** Explicit modern algorithms for setup and device access; old protocols are opt-in only. */
internal fun modernSsh(session:Session) {
    session.setConfig("server_host_key","ssh-ed25519,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256")
    session.setConfig("kex","curve25519-sha256,curve25519-sha256@libssh.org,ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group14-sha256,diffie-hellman-group16-sha512,diffie-hellman-group-exchange-sha256")
    for(direction in listOf("c2s","s2c")){
        session.setConfig("cipher.$direction","aes128-ctr,aes256-ctr,aes128-gcm@openssh.com,aes256-gcm@openssh.com")
        session.setConfig("mac.$direction","hmac-sha2-256,hmac-sha2-512,hmac-sha2-256-etm@openssh.com,hmac-sha2-512-etm@openssh.com")
    }
}
