package com.ispmanager.app.service

import android.app.PendingIntent
import android.appwidget.*
import android.content.*
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import com.ispmanager.app.MainActivity
import com.ispmanager.app.R
import com.ispmanager.app.data.*
import java.util.*

internal fun Context.widgetPrefs()=getSharedPreferences(accountFile("widget_v2"),0)
internal fun labels(ar:Boolean)=if(ar) listOf("متصل","الإجمالي","غير متصل","سكترات متوقفة","تنزيل","رفع")
    else listOf("Online","Total","Offline","Sectors down","Download","Upload")

class StatusWidget:AppWidgetProvider(){
    override fun onUpdate(context:Context,manager:AppWidgetManager,ids:IntArray){
        ids.forEach{draw(context,manager,it)}
    }
    override fun onAppWidgetOptionsChanged(context:Context,manager:AppWidgetManager,id:Int,options:Bundle){
        draw(context,manager,id)
    }
    override fun onReceive(context:Context,intent:Intent){
        if(intent.action!="aram.page"){super.onReceive(context,intent);return}
        val id=intent.getIntExtra("id",-1)
        val p=context.widgetPrefs()
        p.edit().putInt("page$id",p.getInt("page$id",0)+1).apply()
        draw(context,AppWidgetManager.getInstance(context),id)
    }
    override fun onDeleted(context:Context,ids:IntArray){
        val edit=context.widgetPrefs().edit()
        ids.forEach{edit.remove("page$it").remove("order$it").remove("router$it")}
        edit.apply()
    }
    companion object {
        fun publish(ctx:Context,key:String,online:Int?,total:Int,offline:Int?,down:Int?,speed:Pair<Long,Long>?,monitor:Boolean=false) {
            val prefs=ctx.widgetPrefs()
            val now=System.currentTimeMillis()
            val edit=prefs.edit()
            val old=prefs.getString("values$key","").orEmpty().split(",")
            val recent=monitor && speed==null && now-prefs.getLong("speed$key",0L) in 0L..30000L
            if(speed!=null)edit.putLong("speed$key",now)
            else if(!recent)edit.putLong("speed$key",0L)
            val rx=if(recent)old.getOrNull(4)?.toLongOrNull() else speed?.first
            val tx=if(recent)old.getOrNull(5)?.toLongOrNull() else speed?.second
            edit.putString("values$key",listOf(online,total,offline,down,rx,tx).joinToString(","))
                .putLong("time$key",System.currentTimeMillis()).putBoolean("failed$key",false).apply()
            refresh(ctx)
        }
        fun refresh(context:Context){
            val m=AppWidgetManager.getInstance(context)
            m.getAppWidgetIds(ComponentName(context,StatusWidget::class.java)).forEach{draw(context,m,it)}
        }
        private fun draw(ctx:Context,m:AppWidgetManager,id:Int){
            val v=RemoteViews(ctx.packageName,R.layout.widget_status)
            val p=ctx.widgetPrefs()
            val router=runCatching {
                if(Session(ctx).token==null) null else {
                    val store=ConnectionStore(ctx)
                    val key=p.getString("router$id",store.loadActiveId())
                    store.loadAll().firstOrNull{it.id==key}
                }
            }.getOrNull()
            val key=router?.id
            val ar=AppPrefs(ctx).language==Lang.AR
            val height=m.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT,96)
            val pages=widgetPages(p.getString("order$id","").orEmpty(),height)
            val index=p.getInt("page$id",0).mod(pages.size)
            val values=if(key==null)emptyList() else p.getString("values$key","").orEmpty().split(",")
            val t=p.getLong("time$key",0)
            val time=if(key==null || t==0L)"—" else android.text.format.DateFormat.format("HH:mm",t).toString()
            val failed=key!=null && (p.getBoolean("failed$key",false) || (values.getOrNull(3)?.toIntOrNull()?:0)>0)
            val dark=(ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES
            val bg=if(failed){if(dark)0xff581c22 else 0xffffe3e3} else if(dark)0xff142335 else 0xffedf5ff
            val fg=if(dark)0xffffffff.toInt() else 0xff142335.toInt()
            v.setInt(R.id.w_root,"setBackgroundColor",bg.toInt())
            v.setTextViewText(R.id.w_title,(router?.name?:"ARAM-TEK")+" · "+time+if(t>0 && System.currentTimeMillis()-t>3600000)" !" else "")
            val rows=listOf(R.id.w_row0,R.id.w_row1,R.id.w_row2,R.id.w_row3,R.id.w_row4,R.id.w_row5)
            rows.forEachIndexed{i,r->
                val field=pages[index].getOrNull(i)
                v.setViewVisibility(r,if(field==null)View.GONE else View.VISIBLE)
                if(field!=null){
                    val freshSpeed=System.currentTimeMillis()-p.getLong("speed$key",0L) in 0L..30000L
                    val n=values.getOrNull(field)?.toLongOrNull()?.takeIf{field<4 || freshSpeed}
                    val value=if(n==null)"—" else if(field<4)n.toString() else String.format(Locale.US,"%.2f Mbps",n/1e6)
                    v.setTextViewText(r,labels(ar)[field]+"  "+value)
                }
            }
            (rows+listOf(R.id.w_title,R.id.w_next,R.id.w_refresh,R.id.w_settings)).forEach{v.setTextColor(it,fg)}
            val flags=PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            v.setOnClickPendingIntent(R.id.w_root,PendingIntent.getActivity(ctx,id,Intent(ctx,MainActivity::class.java),flags))
            v.setViewVisibility(R.id.w_next,if(pages.size>1)View.VISIBLE else View.GONE)
            v.setTextViewText(R.id.w_next,""+(index+1)+"/"+pages.size+" ›")
            v.setOnClickPendingIntent(R.id.w_next,PendingIntent.getBroadcast(ctx,id,Intent(ctx,StatusWidget::class.java).setAction("aram.page").putExtra("id",id),flags))
            for((view,action) in listOf(R.id.w_settings to "settings",R.id.w_refresh to "refresh")){
                v.setOnClickPendingIntent(view,PendingIntent.getActivity(ctx,id,Intent(ctx,WidgetSettings::class.java).setAction(action).putExtra("id",id),flags))
            }
            m.updateAppWidget(id,v)
        }
    }
}
