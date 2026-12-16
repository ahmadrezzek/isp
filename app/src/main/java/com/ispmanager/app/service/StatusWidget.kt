package com.ispmanager.app.service

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.ispmanager.app.MainActivity
import com.ispmanager.app.R
import com.ispmanager.app.data.AppPrefs
import com.ispmanager.app.data.I18n
import com.ispmanager.app.data.WidgetState
import com.ispmanager.app.data.tr

/** Small home-screen widget: online subscribers and sectors that are down. */
class StatusWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        for (id in ids) manager.updateAppWidget(id, views(context))
    }

    companion object {
        fun views(context: Context): RemoteViews {
            I18n.current = AppPrefs(context).language
            val s = WidgetState(context)
            val signedIn=com.ispmanager.app.data.Session(context).token!=null
            val v = RemoteViews(context.packageName, R.layout.widget_status)
            v.setTextViewText(R.id.w_online, if(signedIn) s.online.toString() else "—")
            v.setTextViewText(R.id.w_label, if(signedIn) tr("online of %s", s.total) else "ARAM-TEK")
            v.setTextViewText(
                R.id.w_sectors,
                if (!signedIn) "" else if (s.sectorsDown > 0) tr("%s sector(s) down", s.sectorsDown) else tr("All sectors up")
            )
            v.setTextColor(R.id.w_sectors, if (s.sectorsDown > 0) 0xFFA3201A.toInt() else 0xFF0E6B3F.toInt())
            val pi = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            v.setOnClickPendingIntent(R.id.w_root, pi)
            return v
        }

        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, StatusWidget::class.java))
            if (ids.isNotEmpty()) for (id in ids) manager.updateAppWidget(id, views(context))
        }
    }
}
