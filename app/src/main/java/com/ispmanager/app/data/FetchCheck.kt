package com.ispmanager.app.data

import kotlinx.coroutines.delay

internal enum class FetchIssue { LINK, LOGIN, MODE, RIGHTS, DNS, TLS, TIMEOUT, NETWORK, UNKNOWN }

internal fun fetchIssue(code:Int,detail:String):FetchIssue {
    val msg=detail.lowercase()
    fun has(vararg terms:String)=terms.any { msg.contains(it) }
    return when {
        code==401 -> FetchIssue.LOGIN
        has("device-mode","device mode") -> FetchIssue.MODE
        code==403 || has("not enough permission","insufficient permission","not enough rights","not permitted","permission denied","not allowed by policy","does not have enough permissions","not enough policies","insufficient rights","not allowed to run fetch") -> FetchIssue.RIGHTS
        has("dns","resolve host","resolving hostname","could not resolve","name resolution") -> FetchIssue.DNS
        has("certificate","ssl handshake","tls handshake") -> FetchIssue.TLS
        has("timeout","timed out") -> FetchIssue.TIMEOUT
        has("no route","network unreachable","connection refused","host unreachable") -> FetchIssue.NETWORK
        else -> FetchIssue.UNKNOWN
    }
}

internal fun fetchMessage(issue:FetchIssue,code:Int,ar:Boolean):String {
    fun lang(a:String,b:String)=if(ar)a else b
    val hint=when(issue){
        FetchIssue.LINK -> lang("انقطع الاتصال بالراوتر أثناء الفحص. تحقق من اتصال الهاتف بالراوتر ثم أعد المحاولة.","Lost contact with the router during setup. Check the phone connection to the router and retry.")
        FetchIssue.LOGIN -> lang("رفض الراوتر تسجيل الدخول. تحقق من حساب الإعداد.","Router login rejected. Check the setup account.")
        FetchIssue.MODE -> lang("وضع الجهاز في RouterOS يمنع Fetch. يلزم مراجعة Device Mode على الراوتر.","RouterOS device mode blocks Fetch. Review Device Mode on the router.")
        FetchIssue.RIGHTS -> lang("رفض الراوتر طلب Fetch. راجع صلاحيات حساب الإعداد وسياسة الجهاز.","Fetch denied. Check the setup account and device policy.")
        FetchIssue.DNS -> lang("تعذّر على الراوتر حل اسم aramtek.tech. تحقق من DNS.","Router could not resolve aramtek.tech. Check DNS.")
        FetchIssue.TLS -> lang("فشل التحقق من HTTPS. راجع ساعة الراوتر وسلسلة الشهادات.","HTTPS verification failed. Check router time and certificate chain.")
        FetchIssue.TIMEOUT -> lang("انتهت مهلة فحص الاتصال بالخادم. تحقق من الإنترنت على الراوتر.","Health check timed out. Check router connectivity.")
        FetchIssue.NETWORK -> lang("تعذّر الاتصال بالخادم من الراوتر. راجع المسار ومنفذ HTTPS.","Router cannot reach server. Check route and HTTPS port.")
        FetchIssue.UNKNOWN -> lang("لم يكتمل فحص HTTPS من الراوتر. السبب غير محدد.","Router HTTPS check failed. Cause unknown.")
    }
    if(issue==FetchIssue.LINK)return hint
    return "Fetch"+(if(code>0)" ($code)" else "")+" · "+hint
}

// Only retry the read-only HTTPS health request. Never retry enrollment or a certificate write.
internal suspend fun checkedFetch(ar:Boolean, modeDisabled:suspend ()->Boolean,
    pause:suspend ()->Unit={delay(1200)}, request:suspend ()->Unit) {
    repeat(2){ attempt ->
        try { request();return } catch(e:RouterException){
            if(e is RouterUnreachable)throw SetupFailure(fetchMessage(FetchIssue.LINK,0,ar))
            val detail=e.message.orEmpty()
            val issue=fetchIssue(e.code,detail)
            if(issue==FetchIssue.TLS && RootTrust.missing(detail))throw e
            if(attempt==0 && issue in setOf(FetchIssue.DNS,FetchIssue.TIMEOUT)){
                pause()
            } else {
                val blocked=issue in setOf(FetchIssue.UNKNOWN,FetchIssue.RIGHTS) && modeDisabled()
                throw SetupFailure(fetchMessage(if(blocked)FetchIssue.MODE else issue,e.code,ar))
            }
        }
    }
}

// RouterOS may represent a singleton as one object or a one-row array.
internal fun fetchDisabled(raw:String):Boolean {
    val value=raw.trim()
    val mode=if(value.startsWith("[")){
        val rows=org.json.JSONArray(value)
        if(rows.length()!=1)return false
        rows.optJSONObject(0) ?: return false
    } else org.json.JSONObject(value)
    return mode.optString("fetch").trim().lowercase() in setOf("false","no","0")
}
