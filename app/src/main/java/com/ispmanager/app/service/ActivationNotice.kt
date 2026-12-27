package com.ispmanager.app.service

import android.app.*
import android.app.job.*
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.ispmanager.app.MainActivity
import com.ispmanager.app.R
import com.ispmanager.app.data.*
import com.ispmanager.app.ui.phrase
import kotlinx.coroutines.*

/** Optional, status-only check. A background task must never establish a session. */
class ActivationNotice : JobService() {
    companion object {
        private const val ID=7817
        private const val CHANNEL="account_approval"
        private fun jobs(ctx:Context)=ctx.getSystemService(JobScheduler::class.java)
        fun stop(ctx:Context) {
            jobs(ctx).cancel(ID)
            ctx.getSystemService(NotificationManager::class.java).cancel(ID)
        }
        fun cancelRequest(ticket:String,id:String) {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { ServerApi.activation(ticket,id,cancel=true) }
            }
        }
        @Composable
        fun Offer() {
            val ctx=LocalContext.current
            var scheduled by remember { mutableStateOf(jobs(ctx).getPendingJob(ID)!=null) }
            var unavailable by remember { mutableStateOf(false) }
            fun enable() {
                unavailable=false
                val info=JobInfo.Builder(ID,ComponentName(ctx,ActivationNotice::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(15*60*1000L).setPersisted(true).build()
                scheduled=jobs(ctx).schedule(info)==JobScheduler.RESULT_SUCCESS
            }
            val ask=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                unavailable=!granted
                if(granted)enable()
            }
            TextButton(onClick={
                if(scheduled) { stop(ctx); scheduled=false }
                else if(Build.VERSION.SDK_INT>=33 &&
                    ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    try {
                        ask.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    } catch (_:IllegalArgumentException) {
                        unavailable=true
                    }
                }
                else enable()
            }) {
                Text(if(scheduled) phrase("إلغاء تنبيه التفعيل","Cancel activation alert")
                    else phrase("نبّهني عند التفعيل","Notify me when approved"))
            }
            if(unavailable && !scheduled) Text(phrase("لم تُفعّل التنبيهات. اسمح بالإشعارات من إعدادات التطبيق ثم أعد المحاولة.","Alerts are off. Allow notifications in app settings and try again."))
        }
    }

    private var task:Job?=null
    override fun onStartJob(params:JobParameters):Boolean {
        task=CoroutineScope(Dispatchers.Main).launch {
            val done=withContext(Dispatchers.IO) {
                try {
                    val s=Session(applicationContext)
                    val ticket=s.waitingTicket ?: return@withContext true
                    ServerApi.identify(applicationContext)
                    val reply=ServerApi.activation(ticket,s.clientId,statusOnly=true)
                    ensureActive()
                    if(reply.optBoolean("pending",true)) return@withContext false
                    if(Session(applicationContext).waitingTicket==ticket) notifyApproval()
                    true
                } catch(e:ServerException) { e.code==401 }
                catch(e:CancellationException) { throw e }
                catch(_:Exception) { false }
            }
            jobFinished(params,false)
            if(done) jobs(this@ActivationNotice).cancel(ID)
        }
        return true
    }
    private fun notifyApproval() {
        val nm=getSystemService(NotificationManager::class.java)
        if(!nm.areNotificationsEnabled())return
        nm.createNotificationChannel(NotificationChannel(CHANNEL,"ARAM-TEK",NotificationManager.IMPORTANCE_DEFAULT))
        val open=PendingIntent.getActivity(this,ID,Intent(this,MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE)
        nm.notify(ID,Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("ARAM-TEK").setContentText(phrase("تم تفعيل حسابك. افتح التطبيق للمتابعة.","Account activated. Open the app to continue."))
            .setContentIntent(open).setAutoCancel(true).build())
    }
    override fun onStopJob(params:JobParameters):Boolean {
        task?.cancel()
        return false
    }
}
