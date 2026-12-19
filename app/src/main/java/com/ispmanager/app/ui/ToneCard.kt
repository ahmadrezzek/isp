package com.ispmanager.app.ui

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ispmanager.app.R
import com.ispmanager.app.service.AlertTone
import kotlinx.coroutines.awaitCancellation

@Suppress("DEPRECATION")
@Composable
internal fun ToneCard(){
    val ctx=LocalContext.current
    val nm=remember(ctx){requireNotNull(ctx.getSystemService(NotificationManager::class.java))}
    var current by remember {mutableStateOf(AlertTone.channel(ctx))}
    var status by remember {mutableStateOf("")}
    var enabled by remember {mutableStateOf(nm.areNotificationsEnabled())}
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle){
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED){
            current=AlertTone.channel(ctx)
            enabled=nm.areNotificationsEnabled()
            awaitCancellation()
        }
    }
    fun settings(){
        runCatching{ctx.startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE,ctx.packageName).putExtra(Settings.EXTRA_CHANNEL_ID,current.id))}
            .recoverCatching{ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE,ctx.packageName))}
            .onFailure{status=phrase("تعذر فتح الإعدادات","Could not open settings")}
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){result->
        if(result.resultCode==Activity.RESULT_OK){
            val data=result.data
            if(data==null || !data.hasExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)){
                status=phrase("لم يرجع الهاتف نغمة. استخدم إعدادات الصوت.","No selection returned. Open sound settings.")
            } else runCatching {
                val uri=data.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
                current=AlertTone.select(ctx,uri)
                status=phrase("تم حفظ الاختيار على هذا الهاتف","Saved on this phone")
            }.onFailure{status=phrase("تعذر حفظ الاختيار. افتح إعدادات الصوت.","Could not save. Open sound settings.")}
        }
    }
    val sound=current.sound
    val title=remember(sound){sound?.let{runCatching{RingtoneManager.getRingtone(ctx,it)?.getTitle(ctx)}.getOrNull()}}
    SectionCard(phrase("نغمة الإشعارات","Notification sound")){
        Text(if(sound==null)phrase("صامت","Silent") else title ?: phrase("نغمة النظام","System tone"))
        if(!enabled || current.importance<NotificationManager.IMPORTANCE_DEFAULT)
            Text(phrase("فعّل الإشعارات واختر وضع التنبيه مع الصوت من إعدادات الهاتف.","Enable notifications and audible alerts in phone settings."))
        TextButton(onClick={
            status=""
            runCatching{
                picker.launch(Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
                    .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE,RingtoneManager.TYPE_NOTIFICATION)
                    .putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE,phrase("اختر نغمة الإشعارات","Choose notification sound"))
                    .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT,true)
                    .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT,true)
                    .putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,sound))
            }.onFailure{settings()}
        }){Text(phrase("اختيار النغمة","Choose tone"))}
        TextButton(onClick={
            if(!nm.areNotificationsEnabled() || current.importance==NotificationManager.IMPORTANCE_NONE)settings()
            else runCatching {
                nm.notify("tone-test",8108,Notification.Builder(ctx,current.id)
                    .setSmallIcon(R.drawable.ic_notify).setContentTitle("aram-tek")
                    .setContentText(phrase("اختبار نغمة الإشعارات","Notification sound test"))
                    .setTimeoutAfter(6000L).build())
                status=phrase("أُرسل الاختبار. تحقق من مستوى صوت الإشعارات ووضع عدم الإزعاج.","Test sent. Check notification volume and Do Not Disturb.")
            }.onFailure{status=phrase("تعذر إرسال الاختبار","Could not send test")}
        }){Text(phrase("إرسال إشعار تجريبي","Send test notification"))}
        TextButton(onClick={settings()}){Text(phrase("إعدادات الصوت في الهاتف","Phone sound settings"))}
        if(status.isNotEmpty())Text(status)
    }
}
