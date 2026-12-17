package com.ispmanager.app.service

import android.app.*
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.ispmanager.app.BuildConfig
import com.ispmanager.app.MainActivity
import com.ispmanager.app.R
import com.ispmanager.app.data.ServerApi
import com.ispmanager.app.data.Session
import java.util.UUID

class PushReceiver:FirebaseMessagingService(){
    companion object {
        private const val channel="aram_push"
        fun prefs(ctx:Context)=ctx.getSharedPreferences("aram_fcm",Context.MODE_PRIVATE)
        fun allowed(ctx:Context)=prefs(ctx).getBoolean("enabled",true) &&
            NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        @Synchronized fun binding(ctx:Context):String{
            val p=prefs(ctx)
            return p.getString("binding",null)?:UUID.randomUUID().toString().also{p.edit().putString("binding",it).apply()}
        }
        @Synchronized fun reset(ctx:Context){
            if(!BuildConfig.HAS_FIREBASE)return
            prefs(ctx).edit().remove("binding").apply()
            val nm=ctx.getSystemService(NotificationManager::class.java)
            nm.activeNotifications.filter{it.tag=="aram_push"}.forEach{nm.cancel(it.tag,it.id)}
        }
    }

    override fun onNewToken(token:String){
        if(!BuildConfig.HAS_FIREBASE||!allowed(this))return
        val login=Session(this).token?:return
        runCatching{ServerApi.pushDevice(login,token,binding(this))}
    }

    override fun onMessageReceived(message:RemoteMessage){
        if(!BuildConfig.HAS_FIREBASE||!allowed(this)||Session(this).token==null)return
        val data=message.data
        val key=data["binding"]?:return
        if(key!=prefs(this).getString("binding",null))return
        val event=data["event"]?:return
        val text=data["text"]?:return
        val kind=data["kind"]?:return
        val title=when(kind){
            "support"->"الدعم الفني"
            "router","watch"->"تنبيه الشبكة"
            "licence"->"تجديد الترخيص"
            "update"->"تحديث التطبيق"
            "direct"->"رسالة من الإدارة"
            else->"إعلان"
        }
        val nm=getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(channel,"aram-tek",NotificationManager.IMPORTANCE_HIGH))
        val intent=Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if(kind=="support")intent.action="com.ispmanager.app.SUPPORT"
        val target=if(kind=="update") Intent(Intent.ACTION_VIEW,android.net.Uri.parse("https://aramtek.tech/")) else intent
        val id=event.hashCode()
        val pending=PendingIntent.getActivity(this,id,target,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice=Notification.Builder(this,channel).setSmallIcon(R.drawable.ic_notify)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setContentTitle("aram-tek · "+title)
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(pending).setAutoCancel(true).setOnlyAlertOnce(true).build()
        if(key==prefs(this).getString("binding",null))runCatching{nm.notify("aram_push",id,notice)}
    }
}
