package com.ispmanager.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.net.Uri
import java.security.MessageDigest

internal object AlertTone {
    private fun prefs(c:Context)=c.getSharedPreferences("aram_alert_sound",Context.MODE_PRIVATE)
    fun id(c:Context)=prefs(c).getString("active",null) ?: MonitorService.CHANNEL_ALERTS
    private fun manager(c:Context)=requireNotNull(c.getSystemService(NotificationManager::class.java))
    fun channel(c:Context):NotificationChannel {
        val nm=manager(c)
        val current=id(c)
        nm.getNotificationChannel(current)?.let{return it}
        val n=NotificationChannel(current,"ARAM-TEK",NotificationManager.IMPORTANCE_HIGH)
        if(current!=MonitorService.CHANNEL_ALERTS){
            val sound=prefs(c).getString("uri",null)?.takeIf{it.isNotEmpty()}?.let{Uri.parse(it)}
            n.setSound(sound,attributes())
        }
        nm.createNotificationChannel(n)
        return requireNotNull(nm.getNotificationChannel(current))
    }
    private fun attributes()=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    fun select(c:Context,sound:Uri?):NotificationChannel {
        val nm=manager(c)
        val old=channel(c)
        check(old.importance!=NotificationManager.IMPORTANCE_NONE)
        if(sound==old.sound)return old
        val value=sound?.toString().orEmpty()
        val hash=MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).take(12).joinToString(""){"%02x".format(it)}
        val next="aram_sound_"+hash
        val newChannel=NotificationChannel(next,"ARAM-TEK",old.importance)
        newChannel.setSound(sound,attributes())
        newChannel.enableVibration(old.shouldVibrate())
        newChannel.enableLights(old.shouldShowLights())
        newChannel.setShowBadge(old.canShowBadge())
        nm.createNotificationChannel(newChannel)
        val actual=requireNotNull(nm.getNotificationChannel(next))
        check(actual.importance!=NotificationManager.IMPORTANCE_NONE && actual.sound==sound)
        check(prefs(c).edit().putString("active",next).putString("uri",value).commit())
        return actual
    }
}
