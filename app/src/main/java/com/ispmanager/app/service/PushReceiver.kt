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
import com.ispmanager.app.data.PushIdentity
import java.util.UUID

class PushReceiver:FirebaseMessagingService(){
    companion object {
        fun prefs(ctx:Context)=ctx.getSharedPreferences("aram_fcm",Context.MODE_PRIVATE)
        fun allowed(ctx:Context)=prefs(ctx).getBoolean("enabled",true) &&
            NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        internal data class Registration(val login:String,val account:Long,val binding:String,val revision:Long,val enabled:Boolean)
        internal fun reserve(ctx:Context,expectedLogin:String,enabled:Boolean):Registration?=synchronized(Session::class.java){
            val session=Session(ctx)
            val account=session.accountId
            if(!BuildConfig.HAS_FIREBASE||account<=0||session.token!=expectedLogin||allowed(ctx)!=enabled)return@synchronized null
            val p=prefs(ctx)
            val identity=PushIdentity.sessionKey(account,expectedLogin)
            val same=p.getString("session",null)==identity && p.getBoolean("binding-enabled",false)==enabled
            val binding=if(same)p.getString("binding",null)?:UUID.randomUUID().toString() else UUID.randomUUID().toString()
            val revision=PushIdentity.nextRevision(p.getLong("revision",0L),System.currentTimeMillis())
            val edit=p.edit().putString("session",identity).putString("binding",binding)
                .putBoolean("binding-enabled",enabled).putLong("revision",revision)
            if(!same)edit.remove("seen")
            check(edit.commit()){"Push identity not saved"}
            Registration(expectedLogin,account,binding,revision,enabled)
        }
        internal fun current(ctx:Context,r:Registration):Boolean=synchronized(Session::class.java){
            val session=Session(ctx)
            val p=prefs(ctx)
            session.accountId==r.account && session.token==r.login && allowed(ctx)==r.enabled &&
                p.getString("session",null)==PushIdentity.sessionKey(r.account,r.login) &&
                p.getString("binding",null)==r.binding && p.getLong("revision",0L)==r.revision
        }
        fun reset(ctx:Context)=synchronized(Session::class.java){
            if(!BuildConfig.HAS_FIREBASE)return@synchronized
            prefs(ctx).edit().remove("binding").remove("session").remove("binding-enabled").remove("seen").commit()
            runCatching{
                val nm=ctx.getSystemService(NotificationManager::class.java)
                nm.activeNotifications.filter{it.tag=="aram_push"}.forEach{nm.cancel(it.tag,it.id)}
            }
            Unit
        }
    }

    override fun onNewToken(token:String){
        if(!BuildConfig.HAS_FIREBASE||!allowed(this))return
        runCatching{
            val login=Session(this).token?:return
            val registration=reserve(this,login,true)?:return
            val latest=com.google.android.gms.tasks.Tasks.await(com.google.firebase.messaging.FirebaseMessaging.getInstance().token,20,java.util.concurrent.TimeUnit.SECONDS)
            if(current(this,registration))ServerApi.pushDevice(login,latest,registration.binding,registration.revision)
        }
    }

    override fun onMessageReceived(message:RemoteMessage)=synchronized(Session::class.java){
        if(!BuildConfig.HAS_FIREBASE||!allowed(this))return@synchronized
        val session=Session(this)
        val login=session.token?:return@synchronized
        if(session.accountId<=0)return@synchronized
        val p=prefs(this)
        if(p.getString("session",null)!=PushIdentity.sessionKey(session.accountId,login)||
            !p.getBoolean("binding-enabled",false))return@synchronized
        val data=message.data
        val key=data["binding"]?:return@synchronized
        if(key!=p.getString("binding",null))return@synchronized
        val event=data["event"]?:return@synchronized
        val text=data["text"]?:return@synchronized
        val kind=data["kind"]?:return@synchronized
        val seen=p.getString("seen","").orEmpty().split(',').filter{it.isNotBlank()}
        if(!PushIdentity.accepts(event,data["expires"],System.currentTimeMillis(),seen) || text.length>1500)return@synchronized
        val title=when(kind){
            "support"->"الدعم الفني"
            "router","watch"->"تنبيه الشبكة"
            "licence"->"تجديد الترخيص"
            "update"->"تحديث التطبيق"
            "direct"->"رسالة من الإدارة"
            else->"إعلان"
        }
        val nm=getSystemService(NotificationManager::class.java)
        MonitorService.createChannels(this)
        val intent=Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if(kind=="support")intent.action="com.ispmanager.app.SUPPORT"
        val target=if(kind=="update") Intent(Intent.ACTION_VIEW,android.net.Uri.parse("https://aramtek.tech/")) else intent
        val id=event.hashCode()
        val pending=PendingIntent.getActivity(this,id,target,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice=Notification.Builder(this,AlertTone.id(this)).setSmallIcon(R.drawable.ic_notify)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setContentTitle("aram-tek · "+title)
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(pending).setAutoCancel(true).setOnlyAlertOnce(true).build()
        if(p.edit().putString("seen",PushIdentity.remember(event,seen).joinToString(",")).commit())
            runCatching{nm.notify("aram_push",id,notice)}
        Unit
    }
}
