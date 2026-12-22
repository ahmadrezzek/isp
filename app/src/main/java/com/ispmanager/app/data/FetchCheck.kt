package com.ispmanager.app.data

import kotlinx.coroutines.delay

internal enum class FetchIssue { LOGIN, MODE, RIGHTS, DNS, TLS, TIMEOUT, NETWORK, UNKNOWN }

internal fun fetchIssue(code:Int,detail:String):FetchIssue {
    val msg=detail.lowercase()
    fun has(vararg terms:String)=terms.any { msg.contains(it) }
    return when {
        code==401 -> FetchIssue.LOGIN
        has("device-mode","device mode") -> FetchIssue.MODE
        code==403 || has("not enough permissions","not permitted","permission denied","not allowed by policy") -> FetchIssue.RIGHTS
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
        FetchIssue.LOGIN -> lang("رفض الراوتر تسجيل الدخول. تحقق من حساب الإعداد.","Router login rejected. Check the setup account.")
        FetchIssue.MODE -> lang("وضع الجهاز في RouterOS يمنع Fetch. يلزم مراجعة Device Mode على الراوتر.","RouterOS device mode blocks Fetch. Review Device Mode on the router.")
        FetchIssue.RIGHTS -> lang("رفض الراوتر طلب Fetch. راجع صلاحيات حساب الإعداد وسياسة الجهاز.","Fetch denied. Check the setup account and device policy.")
        FetchIssue.DNS -> lang("تعذّر على الراوتر حل اسم aramtek.tech. تحقق من DNS.","Router could not resolve aramtek.tech. Check DNS.")
        FetchIssue.TLS -> lang("فشل التحقق من HTTPS. راجع ساعة الراوتر وسلسلة الشهادات.","HTTPS verification failed. Check router time and certificate chain.")
        FetchIssue.TIMEOUT -> lang("انتهت مهلة فحص الاتصال بالخادم. تحقق من الإنترنت على الراوتر.","Health check timed out. Check router connectivity.")
        FetchIssue.NETWORK -> lang("تعذّر الاتصال بالخادم من الراوتر. راجع المسار ومنفذ HTTPS.","Router cannot reach server. Check route and HTTPS port.")
        FetchIssue.UNKNOWN -> lang("لم يكتمل فحص HTTPS من الراوتر. السبب غير محدد.","Router HTTPS check failed. Cause unknown.")
    }
    return "Fetch"+(if(code>0)" ($code)" else "")+" · "+hint
}

// Only retry the read-only HTTPS health request. Never retry enrollment or a certificate write.
internal suspend fun checkedFetch(ar:Boolean, modeDisabled:suspend ()->Boolean,
    pause:suspend ()->Unit={delay(1200)}, request:suspend ()->Unit) {
    repeat(2){ attempt ->
        try { request();return } catch(e:RouterException){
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
