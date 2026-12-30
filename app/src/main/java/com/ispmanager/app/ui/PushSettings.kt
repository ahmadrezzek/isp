package com.ispmanager.app.ui

import android.Manifest
import android.app.Activity
import android.os.Build
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.tasks.Tasks
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.google.firebase.messaging.FirebaseMessaging
import com.ispmanager.app.data.ServerApi
import com.ispmanager.app.data.Session
import com.ispmanager.app.service.PushReceiver
import kotlinx.coroutines.*
import java.util.concurrent.TimeUnit

private val refreshPush=mutableIntStateOf(0)

@Composable
internal fun PushRegistration(login:String){
    val ctx=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(login,refreshPush.intValue){
        val p=PushReceiver.prefs(ctx)
        if(Build.VERSION.SDK_INT>=33 && !p.getBoolean("asked",false) && !PushReceiver.allowed(ctx)){
            p.edit().putBoolean("asked",true).apply()
            (ctx as? Activity)?.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),4913)
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED){
            while(isActive){
                val ok=withContext(Dispatchers.IO){
                    runCatching{
                        val enabled=PushReceiver.allowed(ctx)
                        val reservation=PushReceiver.reserve(ctx,login,enabled)?:error("Push session changed")
                        val fcm=FirebaseMessaging.getInstance()
                        fcm.isAutoInitEnabled=enabled
                        val token=if(enabled) Tasks.await(fcm.token,20,TimeUnit.SECONDS) else null
                        check(PushReceiver.current(ctx,reservation)){"Push registration changed"}
                        ServerApi.pushDevice(login,token,reservation.binding,reservation.revision)
                    }.isSuccess
                }
                delay(if(ok)3600000L else 60000L)
            }
        }
    }
}

@Composable
internal fun PushSettings(){
    val ctx=LocalContext.current
    val prefs=PushReceiver.prefs(ctx)
    var enabled by remember {mutableStateOf(prefs.getBoolean("enabled",true))}
    var reports by remember {mutableStateOf(prefs.getBoolean("crash",false))}
    SectionCard("Firebase"){
        Row(Modifier.fillMaxWidth()){
            Text(phrase("إشعارات الخادم والدعم","Server and support notifications"),modifier=Modifier.weight(1f))
            Switch(checked=enabled,onCheckedChange={
                enabled=it
                prefs.edit().putBoolean("enabled",it).apply()
                if(!it)PushReceiver.reset(ctx)
                refreshPush.intValue++
            })
        }
        TextButton(onClick={ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,ctx.packageName))}){
            Text(phrase("إذن الإشعارات في الهاتف","Phone notification settings"))
        }
        Row(Modifier.fillMaxWidth()){
            Text(phrase("إرسال تقارير أعطال التطبيق إلى Crashlytics","Share app crash reports with Crashlytics"),modifier=Modifier.weight(1f))
            Switch(checked=reports,onCheckedChange={
                reports=it
                prefs.edit().putBoolean("crash",it).apply()
                val crash=FirebaseCrashlytics.getInstance()
                crash.setCrashlyticsCollectionEnabled(it)
                if(!it)crash.deleteUnsentReports()
            })
        }
        Text(phrase("قد تتضمن التقارير تفاصيل تقنية عن الجهاز والخطأ. يسري تعطيلها عند إعادة تشغيل التطبيق.","Reports may include device and error details. Disabling takes effect on restart."))
    }
}
