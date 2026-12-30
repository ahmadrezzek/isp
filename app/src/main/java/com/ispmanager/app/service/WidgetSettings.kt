package com.ispmanager.app.service

import android.os.Bundle
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.ispmanager.app.data.*
import kotlinx.coroutines.*

class WidgetSettings:ComponentActivity(){
    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        val id=intent.getIntExtra("id",-1)
        val session=Session(this)
        if(id<0 || !session.hasActiveLicence()){finish();return}
        val p=widgetPrefs()
        val store=ConnectionStore(this)
        val routers=store.loadAll().filter{session.permitsRouter(it) && it.useHttps && !it.certFingerprint.isNullOrBlank()}
        val current=routers.indexOfFirst{it.id==p.getString("router$id",store.loadActiveId())}
        val ar=AppPrefs(this).language==Lang.AR
        val box=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(40,90,40,60)}
        setContentView(ScrollView(this).apply{addView(box)})
        val info=TextView(this).apply{textSize=19f}
        box.addView(info)
        if(routers.isEmpty()){info.text=if(ar)"أضف راوتراً في التطبيق" else "Add a router in the app";return}
        if(intent.action=="refresh" && current>=0){
            val router=routers[current]
            info.text=router.name+" …"
            val account=accountFile("widget_v2")
            lifecycleScope.launch {
                val key=router.id
                if(!busy.add(account+key)){finish();return@launch}
                try {
                    withContext(Dispatchers.IO){
                        val plan=MonitoringPlan.capture(applicationContext,session,store,router,false)
                        val api=plan.open(5,3)
                        val entries=api.secretComments()
                        val active=optionalMonitoringRead{api.activeNames()}
                        val watch=optionalMonitoringRead{api.watchLists()}?.first
                        val down=watch?.let{sectors->sectors.count{it.isDown}.takeIf{sectors.all{it.isUp || it.isDown || it.status.equals("disabled",true)}}}
                        val setting=AppPrefs(applicationContext).wanPortFor(key,store.loadAll().map{it.id})
                        val speed=optionalMonitoringRead{
                            val port=setting.ifBlank{api.defaultRouteInterface().orEmpty()}
                            if(port.isBlank())emptyMap() else api.trafficNow(listOf(port))
                        }?.values?.singleOrNull()
                        ensureActive()
                        if(!plan.current() || account!=accountFile("widget_v2"))throw CancellationException("Widget route changed")
                        val (online,offline)=widgetTotals(entries.map{it.first}.toSet(),active.orEmpty(),active!=null,entries.filter{it.third}.map{it.first}.toSet())
                        StatusWidget.publish(applicationContext,key,online,entries.size,offline,down,speed,
                            scope=account,current=plan::current)
                    }
                    finish()
                }catch(e:CancellationException){
                    ensureActive()
                    if(account==accountFile("widget_v2"))info.text=if(ar)"تغير مسار الاتصال. أعد التحديث." else "Connection changed. Refresh again."
                    else finish()
                }
                catch(e:Exception){
                    if(account==accountFile("widget_v2") && store.loadAll().singleOrNull{it.id==key}==router){
                        StatusWidget.unavailable(applicationContext,key,account,e is RouterUnreachable)
                        info.text=if(ar)"تعذر التحديث. افحص الاتصال من التطبيق." else "Refresh failed. Check the connection in the app."
                    }else finish()
                }finally{busy.remove(account+key)}
            }
            return
        }
        info.text=if(ar)"اختر الراوتر ثم حدّد العناصر بترتيب الأولوية" else "Choose router and check fields in priority order"
        val spinner=Spinner(this)
        spinner.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,routers.map{it.name})
        spinner.setSelection(current.coerceAtLeast(0))
        box.addView(spinner)
        val order=widgetPages(p.getString("order$id","").orEmpty(),240).flatten().toMutableList()
        val options=labels(ar).map{CheckBox(this).also{box.addView(it)}}
        fun number(){options.forEachIndexed{i,b->b.text=(if(i in order)""+(order.indexOf(i)+1)+" · " else "")+labels(ar)[i]}}
        number()
        options.forEachIndexed{i,b->
            b.isChecked=i in order
            b.setOnCheckedChangeListener{_,on->if(on)order.add(i) else order.remove(i);number()}
        }
        box.addView(Button(this).apply{
            text=if(ar)"حفظ" else "Save"
            setOnClickListener{
                if(order.isNotEmpty() && session.hasActiveLicence() &&
                    routers.getOrNull(spinner.selectedItemPosition)?.let{session.permitsRouter(it) && it in store.loadAll()}==true){
                    p.edit().putString("router$id",routers[spinner.selectedItemPosition].id)
                        .putString("order$id",order.joinToString(",")).putInt("page$id",0).apply()
                    StatusWidget.refresh(applicationContext)
                    finish()
                }
            }
        })
    }
    companion object {private val busy=mutableSetOf<String>()}
}
