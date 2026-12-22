package com.ispmanager.app.data

import org.json.JSONObject

// The account name and group name are not permission checks. Unknown metadata
// (for example, a remote login) leaves authorization to the router.
internal fun missingSetupPolicies(user:String, users:List<JSONObject>, groups:List<JSONObject>):Set<String>? {
    val group=users.singleOrNull{it.optString("name")==user}?.optString("group")?.takeIf{it.isNotBlank()} ?: return null
    val policy=groups.singleOrNull{it.optString("name")==group}?.opt("policy") as? String ?: return null
    val granted=policy.split(',').map{it.trim()}.toSet()
    if("read" !in granted || "rest-api" !in granted)return null
    return setOf("read","write","policy","test","ftp","sensitive","rest-api")-granted
}

internal suspend fun RouterApi.checkSetupAccount(ar:Boolean) {
    val user=connection().username
    if(user==RouterSetup.APP_USER)throw SetupFailure(if(ar)"استخدم حساب إدارة مختلفاً عن حساب التطبيق ispapp." else "Use a management account other than ispapp.")
    val missing=try {
        val users=objects(call("GET","/user?.proplist=name,group"))
        val groups=objects(call("GET","/user/group?.proplist=name,policy"))
        missingSetupPolicies(user,users,groups)
    } catch(e:RouterUnreachable){throw e}
      catch(e:RouterException){if(e.code==401)throw e else null}
      catch(_:org.json.JSONException){null}
    if(!missing.isNullOrEmpty())throw SetupFailure((if(ar)"صلاحيات ناقصة في مجموعة حساب الإعداد: " else "Missing setup group permissions: ")+missing.joinToString(", "))
}

internal fun enrollmentFailure(stage:String,e:RouterException,ar:Boolean):String {
    val label=when(stage){
        "create" -> if(ar)"إنشاء سكربت الربط" else "Create enrollment script"
        "cleanup" -> if(ar)"تنظيف سكربت الربط المؤقت" else "Remove temporary enrollment script"
        else -> if(ar)"تشغيل سكربت الربط" else "Run enrollment script"
    }
    val issue=fetchIssue(e.code,e.message.orEmpty())
    val hint=when {
        e is RouterUnreachable -> fetchMessage(FetchIssue.LINK,0,ar)
        stage=="run" && e.message.orEmpty().contains("fetch",true) -> fetchMessage(issue,e.code,ar)
        issue==FetchIssue.RIGHTS -> if(ar)"رفض الراوتر العملية. راجع صلاحيات الحساب والسكربت." else "Router denied the operation. Check account and script permissions."
        else -> if(ar)"راجع سجل الراوتر في WinBox." else "Check the router log in WinBox."
    }
    return label+(if(e.code>0)" [${e.code}]" else "")+" · "+hint
}
