package com.ispmanager.app.service

import com.ispmanager.app.data.TrafficText

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView

internal class WanOverlay(private val context: Context) {
    private val main=Handler(Looper.getMainLooper())
    private val prefs=context.getSharedPreferences("wan_overlay",Context.MODE_PRIVATE)
    private val windows=context.getSystemService(WindowManager::class.java)
    private val params=WindowManager.LayoutParams(-2,-2,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT).apply {
        gravity=Gravity.TOP or Gravity.LEFT
        x=prefs.getInt("x",(context.resources.displayMetrics.widthPixels-280).coerceAtLeast(0))
        y=prefs.getInt("y",8)
    }
    private var view:TextView?=null
    private var closed=false
    private fun hide(){
        view?.let { runCatching { windows.removeViewImmediate(it) } }
        view=null
    }
    fun release(){ closed=true; main.removeCallbacksAndMessages(null); hide() }
    fun update(rate:Pair<Long,Long>?) {
        main.post {
            if(closed || rate==null || !prefs.getBoolean("show",false) || !Settings.canDrawOverlays(context) ||
                !context.getSystemService(PowerManager::class.java).isInteractive ||
                context.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked){
                hide()
                return@post
            }
            val label=view ?: TextView(context).apply {
                textDirection=android.view.View.TEXT_DIRECTION_FIRST_STRONG
                setPadding(14,5,14,5)
                var dx=0f
                var dy=0f
                setOnTouchListener { v,e ->
                    when(e.actionMasked){
                        MotionEvent.ACTION_DOWN -> { dx=e.rawX-params.x; dy=e.rawY-params.y }
                        MotionEvent.ACTION_MOVE -> {
                            val metrics=resources.displayMetrics
                            params.x=(e.rawX-dx).toInt().coerceIn(0,(metrics.widthPixels-v.width).coerceAtLeast(0))
                            params.y=(e.rawY-dy).toInt().coerceIn(0,(metrics.heightPixels-v.height).coerceAtLeast(0))
                            runCatching { windows.updateViewLayout(v,params) }
                        }
                        MotionEvent.ACTION_UP -> prefs.edit().putInt("x",params.x).putInt("y",params.y).apply()
                    }
                    true
                }
            }
            label.textSize=prefs.getInt("font",13).toFloat()
            label.setTextColor(prefs.getInt("color",Color.WHITE))
            label.background=android.graphics.drawable.GradientDrawable().apply {
                cornerRadius=18f
                setColor(Color.argb(prefs.getInt("opacity",160),12,20,32))
            }
            label.text=if(prefs.getBoolean("both",true)) TrafficText.rates(rate.first,rate.second) else TrafficText.speed(rate.first,false)
            if(view==null) runCatching { windows.addView(label,params); view=label }
        }
    }
}
