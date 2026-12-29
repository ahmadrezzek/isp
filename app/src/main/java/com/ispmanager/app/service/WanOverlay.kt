package com.ispmanager.app.service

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
import android.view.WindowInsets
import android.widget.TextView

internal class WanOverlay(private val context: Context) {
    private val main=Handler(Looper.getMainLooper())
    private val prefs=context.getSharedPreferences("wan_overlay",Context.MODE_PRIVATE)
    private val windows=context.getSystemService(WindowManager::class.java)
    private fun dp(n:Int)=(n*context.resources.displayMetrics.density+0.5f).toInt()
    private val params=WindowManager.LayoutParams(-2,-2,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT).apply {
        gravity=Gravity.TOP or Gravity.RIGHT
        setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        x=prefs.getInt("right_offset_v2",dp(6))
        y=prefs.getInt("top_offset_v2",dp(2))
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
            if(closed || rate==null || !Settings.canDrawOverlays(context) ||
                !context.getSystemService(PowerManager::class.java).isInteractive ||
                context.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked){
                hide()
                return@post
            }
            val label=view ?: TextView(context).apply {
                textDirection=android.view.View.TEXT_DIRECTION_LTR
                setSingleLine(true)
                setPadding(dp(4),dp(1),dp(4),dp(1))
                var dx=0f
                var dy=0f
                setOnTouchListener { v,e ->
                    when(e.actionMasked){
                        MotionEvent.ACTION_DOWN -> { dx=e.rawX+params.x; dy=e.rawY-params.y }
                        MotionEvent.ACTION_MOVE -> {
                            val metrics=resources.displayMetrics
                            params.x=(dx-e.rawX).toInt().coerceIn(0,(metrics.widthPixels-v.width).coerceAtLeast(0))
                            params.y=(e.rawY-dy).toInt().coerceIn(0,(metrics.heightPixels-v.height).coerceAtLeast(0))
                            runCatching { windows.updateViewLayout(v,params) }
                        }
                        MotionEvent.ACTION_UP -> prefs.edit().putInt("right_offset_v2",params.x).putInt("top_offset_v2",params.y).apply()
                    }
                    true
                }
            }
            label.textSize=prefs.getInt("font",11).toFloat()
            label.setTextColor(prefs.getInt("color",Color.WHITE))
            label.background=android.graphics.drawable.GradientDrawable().apply {
                cornerRadius=dp(5).toFloat()
                setColor(Color.argb(prefs.getInt("opacity",160),12,20,32))
            }
            label.text=if(prefs.getBoolean("both",true)) "↓ ${wanRate(rate.first)}  ↑ ${wanRate(rate.second)}" else "↓ ${wanRate(rate.first)}"
            if(view==null) runCatching { windows.addView(label,params); view=label }
        }
    }
}
