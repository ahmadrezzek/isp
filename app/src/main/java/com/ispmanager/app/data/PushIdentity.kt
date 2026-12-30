package com.ispmanager.app.data

import java.security.MessageDigest

internal object PushIdentity {
    fun sessionKey(account:Long,token:String):String {
        require(account>0 && token.isNotBlank())
        return MessageDigest.getInstance("SHA-256").digest("$account:$token".toByteArray(Charsets.UTF_8))
            .joinToString(""){"%02x".format(it.toInt() and 255)}
    }
    fun nextRevision(previous:Long,now:Long):Long {
        require(previous in 0..9007199254740990L)
        return maxOf(previous+1,now.coerceIn(1L,9007199254740991L))
    }
    fun accepts(event:String,expires:String?,now:Long,seen:List<String>):Boolean =
        event.matches(Regex("[a-f0-9]{64}")) &&
            (expires?.toLongOrNull()?.let{it>now}==true) && event !in seen

    fun remember(event:String,seen:List<String>)=(listOf(event)+seen).distinct().take(256)
}
