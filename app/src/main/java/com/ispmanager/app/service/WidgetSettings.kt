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
        val routers=store.loadAll()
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
                    val mode=getSharedPreferences("connection-mode",0).getInt("mode",0)
                    val pin=router.certFingerprint.orEmpty()
                    require(router.useHttps && pin.isNotBlank() && session.permitsRouter(router))
                    val serial=session.knownBoard(pin)
                    require(!serial.isNullOrBlank())
                    val targets=mutableListOf<RouterConn>()
                    if(mode!=2 && router.host.isNotBlank() && router.host!=router.tunnelHost)targets.add(router)
                    if(mode!=1 && !router.tunnelHost.isNullOrBlank() && withContext(Dispatchers.IO){PhoneVpn.isUp(applicationContext)})
                        targets.add(router.copy(host=router.tunnelHost.orEmpty()))
                    var verified:RouterApi?=null
                    for(target in targets){
                        val candidate=RouterApi(target,5,2)
                        try {
                            require(serial.equals(candidate.identity().serial,true))
                            verified=candidate
                            break
                        } catch(_:RouterUnreachable){continue}
                    }
                    val api=requireNotNull(verified)
                    val secrets=api.listSecrets()
                    val online=api.listActive().map{it.optString("name")}.toSet()
                    val down=try{api.watchLists().first.count{it.isDown}}catch(_:RouterException){null}
                    val speed=try{
                        val port=AppPrefs(applicationContext).wanPort.takeIf{it.isNotBlank() && store.loadActiveId()==key}
                            ?: api.defaultRouteInterface()
                        port?.let{api.trafficNow(listOf(it))[it]}
                    }catch(_:RouterException){null}
                    ensureActive()
                    if(account==accountFile("widget_v2") && session.hasActiveLicence() && router in store.loadAll()){
                        StatusWidget.publish(applicationContext,key,secrets.count{it.optString("name") in online},secrets.size,
                            secrets.count{!it.optBoolean("disabled") && it.optString("name") !in online},down,speed)
                    }
                    finish()
                }catch(e:CancellationException){throw e}
                catch(_:Exception){
                    p.edit().putBoolean("failed$key",true).apply()
                    StatusWidget.refresh(applicationContext)
                    info.text=if(ar)"تعذر التحديث. افحص الاتصال من التطبيق." else "Refresh failed. Check the connection in the app."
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
                if(order.isNotEmpty()){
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
