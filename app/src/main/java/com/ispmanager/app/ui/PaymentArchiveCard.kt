package com.ispmanager.app.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.*

@Composable
internal fun PaymentArchiveCard(vm:AppViewModel,s:Subscriber,year:Int) {
    val router by vm.activeId.collectAsStateWithLifecycle()
    val busy by vm.loading.collectAsStateWithLifecycle()
    if(s.historyMissing) {
        SectionCard(phrase("أرشيف الدفعات غير متاح","Payment archive unavailable")) {
            Text(phrase("تعذّر تحميل سجل السنوات السابقة. أعد الاتصال بالخادم وحدّث البيانات قبل التحصيل.",
                "Connect to the server and refresh to load prior years before collecting."),color=Ui.Warn)
            OutlinedButton(enabled=!busy,onClick={vm.refresh()}) { Text("Refresh") }
        }
        return
    }
    val result=remember(s,year) { runCatching { s.archivePlan(year) } }
    val plan=result.getOrNull()
    if(plan==null) {
        if(result.isFailure) Text(phrase("تعذّر التحقق من علامات الدفعات. راجع التعليق قبل الأرشفة.",
            "Check the payment markers before archiving."),color=Ui.Warn)
        else if (s.archivedComment!=null) Text(phrase("سجل السنوات السابقة مرتبط بالأرشيف.","Earlier years linked to archive."),color=Ui.Good)
        return
    }
    var preview by remember(router,s.id,plan) { mutableStateOf(false) }
    var verified by remember(router,s.id,plan) { mutableStateOf(false) }
    var confirm by remember(router,s.id,plan) { mutableStateOf(false) }
    SectionCard(phrase("أرشفة دفعات السنوات السابقة","Archive previous years")) {
        val entries=plan.record.entries
        Text(phrase("من تعليق المشترك إلى حسابك على الخادم. تبقى السنة الحالية كما هي.",
            "From the subscriber comment to your account. The current year stays on the router."),fontSize=13.sp,color=Ui.Muted)
        TextButton(onClick={preview=!preview}) { Text(if(preview) phrase("إخفاء المعاينة","Hide preview")
            else phrase("معاينة السجل","Preview history")+" · "+entries.size) }
        if(preview) {
            entries.forEach { (period,value) ->
                val state=when(value) {
                    "P" -> phrase("مدفوع","Paid")
                    "U" -> phrase("غير مدفوع","Unpaid")
                    else -> phrase("جزئي","Partial")+" · $"+value.substringAfter('/')+" / $"+value.substringBefore('/')
                }
                KeyValue(period.toString(),state)
            }
            Text(phrase("تُحفظ حالات الأشهر وأرقام الأقساط فقط. لا تُضاف مبيعات جديدة.",
                "Only monthly status and installment amounts are imported. No cash sales are added."),fontSize=13.sp)
            if(!verified) {
                OutlinedButton(enabled=!busy,modifier=Modifier.fillMaxWidth(),
                    onClick={vm.archivePayments(s,plan,false){ verified=true }}) {
                    Text(phrase("استيراد إلى الخادم والتحقق","Import to server and verify"))
                }
            } else {
                Text(phrase("تم التحقق من النسخة على الخادم. التعليق لم يتغيّر.","Server copy verified. Comment unchanged."),
                    fontWeight=FontWeight.Bold,color=Ui.Good)
                Text(phrase("التعليق بعد التنظيف","Comment after cleanup"),fontSize=13.sp)
                Text(plan.cleaned,fontSize=12.sp,color=Ui.Muted)
                if(commentFits(plan.cleaned,s.rawComment)) {
                    OutlinedButton(enabled=!busy,onClick={confirm=true},modifier=Modifier.fillMaxWidth()) {
                        Text(phrase("تنظيف علامات السنوات السابقة","Clean up prior-year markers"),color=Ui.Warn)
                    }
                } else Text(phrase("لا توجد مساحة لمرجع الأرشيف. لن يُعدّل التعليق.",
                    "No room for the archive reference. Comment unchanged."),color=Ui.Warn)
            }
        }
    }
    if(confirm) ConfirmDialog(
        title=phrase("تنظيف تعليق المشترك","Clean up subscriber comment"),
        text=s.label+"\n"+phrase("ستُستبدل علامات السداد والديون والأقساط للسنوات السابقة بمرجع الأرشيف. حدّث كل الهواتف أولًا لأن الإصدارات القديمة لا تقرأ الأرشيف.",
            "Replace previous paid, unpaid and partial markers with an archive reference. Update all phones first. Older versions cannot read the archive."),
        confirm=phrase("تحقق ونظّف","Verify and clean"),danger=true,
        onConfirm={if(!busy && verified) vm.archivePayments(s,plan,true){verified=false}},
        onDismiss={confirm=false})
}
