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
        SectionCard(phrase("سجل الدفعات غير متاح","Payment history unavailable")) {
            Text(phrase("تعذّرت مطابقة سجل الدفعات. اتصل بالخادم وحدّث البيانات قبل التحصيل.",
                "Connect to the server and refresh to load payments before collecting."),color=Ui.Warn)
            OutlinedButton(enabled=!busy,onClick={vm.refresh()}) { Text("Refresh") }
        }
        return
    }
    val sales by vm.sales.collectAsStateWithLifecycle()
    val result=remember(s,year,sales) { runCatching { s.serverPlan(sales.associateBy{it.id}) } }
    val plan=result.getOrNull()
    if(plan==null) {
        if(result.isFailure) Text(phrase("تعذّر التحقق من علامات الدفعات. راجع التعليق قبل الأرشفة.",
            "Check the payment markers before archiving."),color=Ui.Warn)
        else if (s.paymentBook!=null) Text(phrase("سجل الدفعات محفوظ على الخادم.","Payments saved on server."),color=Ui.Good)
        return
    }
    var preview by remember(router,s.id,plan.source,plan.record,plan.cleaned) { mutableStateOf(false) }
    var verified by remember(router,s.id,plan.source,plan.record,plan.cleaned) { mutableStateOf(false) }
    var confirm by remember(router,s.id,plan.source,plan.record,plan.cleaned) { mutableStateOf(false) }
    SectionCard(phrase("ترحيل الدفعات إلى الخادم","Migrate payments")) {
        val entries=plan.record.entries
        Text(phrase("يشمل جميع السنوات والإيصالات المتوفرة على هذا الهاتف.",
            "Includes all years and receipts available on this phone."),fontSize=13.sp,color=Ui.Muted)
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
            Text(phrase("نحفظ الحالات والأقساط والإيصالات المتاحة دون تسجيل مبيعات جديدة.",
                "Month status, installments and available receipts are imported. No cash sales are added."),fontSize=13.sp)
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
                        Text(phrase("تنظيف علامات الدفع لكل السنوات","Clean up all payment markers"),color=Ui.Warn)
                    }
                } else Text(phrase("تعذّر التحقق من طول التعليق. لن يتغيّر.",
                    "Comment length check failed. No change."),color=Ui.Warn)
            }
        }
    }
    if(confirm) ConfirmDialog(
        title=phrase("تنظيف تعليق المشترك","Clean up subscriber comment"),
        text=s.label+"\n"+phrase("حدّث جميع الهواتف أولًا. بعد التحقق ستُحذف علامات الدفع والأقساط ومرجع الأرشيف من كل السنوات مع إبقاء بيانات المشترك.",
            "Update all phones first. Remove verified billing markers for all years and the old archive reference. Keep subscriber details."),
        confirm=phrase("تحقق ونظّف","Verify and clean"),danger=true,
        onConfirm={if(!busy && verified) vm.archivePayments(s,plan,true){verified=false}},
        onDismiss={confirm=false})
}
