package com.ispmanager.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.*

@Composable
internal fun PricingSettings(vm: AppViewModel) {
    val current by vm.exchange.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf(false) }
    val title = phrase("العملات وسعر الصرف","Currencies and exchange rate")
    SectionCard(title) {
        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(phrase("العملة الأساسية · الدولار الأمريكي ($)","Base currency · US dollar ($)"),fontWeight=FontWeight.SemiBold)
                Text(current?.display(1.0) ?: phrase("الدولار فقط","USD only"), color = Ui.Primary)
                Text(phrase("إعداد واحد لكل راوترات الحساب","Shared across all routers on this account"),color=Ui.Muted,fontSize=12.sp)
            }
            TextButton(onClick={editing=true}) { Text(if(current == null) phrase("إعداد","Set up") else tr("Edit")) }
        }
    }
    if (!editing) return
    val original = remember { current }
    var code by remember { mutableStateOf(original?.unit.orEmpty()) }
    var rate by remember { mutableStateOf(original?.rate?.toPlainString().orEmpty()) }
    val choices = listOf("ل.س" to phrase("ليرة سورية","Syrian pound"),"TRY" to phrase("ليرة تركية","Turkish lira"),
        "IQD" to phrase("دينار عراقي","Iraqi dinar"),"EUR" to phrase("يورو","Euro"),"SAR" to phrase("ريال سعودي","Saudi riyal"))
    val draft = Exchange.parse(code,rate)
    val stale = original != current
    fun save(value: Exchange?) { if (vm.exchange.value == original && vm.saveExchange(value)) editing=false }
    AlertDialog(onDismissRequest={editing=false}, title={Text(title)}, text={
        DialogBody(verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text(phrase("أدخل الأسعار بالدولار. تُحسب العملة الثانية تلقائيًا.","Enter prices in USD. The secondary amount is calculated automatically."),color=Ui.Muted)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                choices.forEach { (symbol,name) ->
                    FilterPill(name, code == symbol) { if (code != symbol) { code=symbol; rate="" } }
                }
            }
            Field(code,{ if(it!=code){code=it.take(16);rate=""} },phrase("رمز العملة الثانوية","Secondary currency"),hint=phrase("اختر من القائمة أو اكتب رمزًا آخر","Choose a currency above or enter another symbol"))
            Field(rate,{rate=it},phrase("قيمة دولار واحد بالعملة الثانوية","Secondary units per US dollar"),KeyboardType.Decimal)
            if (stale) Text(phrase("تغيّر إعداد الحساب. أغلق النافذة وأعد فتحها.","Account settings changed. Reopen this window."),color=Ui.Bad)
            else if (draft != null) {
                Text(draft.display(1.0),fontWeight=FontWeight.Bold,color=Ui.Primary)
                Text(phrase("مثال لاشتراك","Example plan") + "  " + draft.display(10.0),color=Ui.Muted)
            } else if (rate.isNotBlank()) Text(phrase("اختر عملة غير الدولار وأدخل سعرًا موجبًا حتى ٦ منازل عشرية.","Choose a non-USD currency and enter a positive rate with up to 6 decimal places."),color=Ui.Bad)
            if (original != null) OutlinedButton(enabled=!stale,onClick={save(null)}) { Text(phrase("استخدام الدولار فقط","Use USD only")) }
        }
    }, confirmButton={Button(enabled=!stale && draft != null && draft != current,onClick={save(draft)}){Text("Save")}},
        dismissButton={TextButton(onClick={editing=false}){Text("Cancel")}})
}

/** Keep the exact displayed balance, rate and subscriber snapshot until confirmation. */
@Composable
internal fun CollectDialog(vm: AppViewModel, subscriber: Subscriber, year: Int, month: Int,
    dismiss: () -> Unit, receipt: () -> Unit) {
    val live by vm.exchange.collectAsStateWithLifecycle()
    val router by vm.activeId.collectAsStateWithLifecycle()
    val owner = remember { router }
    val fx = remember { live }
    val busy by vm.loading.collectAsStateWithLifecycle()
    val partial = subscriber.partial(year,month)
    val remaining = partial?.remaining ?: subscriber.info.net
    val base = if (partial!=null) "$" else subscriber.info.currency
    var unit by remember { mutableStateOf(base) }
    val total = remaining?.let { if(unit == base || fx == null) CommentCodec.fmtFee(it) else fx.local(it).toPlainString() }
    var amount by remember(unit) { mutableStateOf(total.orEmpty()) }
    val input = if (remaining != null && base == "$") plainAmount(amount)?.let { CollectionInput(remaining,it,unit,fx) } else null
    val part = input?.part(java.time.LocalDate.now().toString())
    val left = if (remaining != null && part != null) runCatching { balance(remaining,part.credit) }.getOrNull() else null
    val stale = router != owner || fx != live
    val ready = !busy && !stale && remaining != null && (base != "$" || left != null)
    AlertDialog(onDismissRequest=dismiss, title={Text(phrase("تحصيل الاشتراك","Collect payment"))},text={
        DialogBody(verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text(subscriber.label + " · " + month + "/" + year,fontWeight=FontWeight.Bold)
            val selected = java.time.YearMonth.of(year,month)
            val current = java.time.YearMonth.now()
            if (selected < current && partial == null) {
                Text(phrase("راجع قيمة الاشتراك. هذا الشهر محسوب بالسعر الحالي بعد الخصم.",
                    "Check the amount. This past month uses the current discounted price."),color=Ui.Warn)
                if (selected < subscriber.info.firstBillingMonth(current))
                    Text(phrase("هذا الشهر قبل بداية السجل. سيُسجّل وحده دون إضافة ديون للأشهر الفاصلة.",
                        "Before the recorded start. This payment will not create debts for intervening months."), color=Ui.Warn)
            }
            partial?.let { Text(phrase("المدفوع سابقًا","Already paid") + "  " + priced(it.credited,"$")) }
            if (remaining == null) Text(phrase("أضف سعر الاشتراك أولًا.","Set a subscription price first."),color=Ui.Warn)
            else {
                Text(phrase("المبلغ المطلوب","Amount due"),color=Ui.Muted)
                Text(fx.display(remaining,base),fontWeight=FontWeight.Bold,color=Ui.Primary,fontSize=19.sp)
                if (base == "$") {
                    if (fx != null && remaining > 0.0) {
                        Text(phrase("عملة الدفع","Payment currency"))
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            listOf("$",fx.unit).forEach { c -> FilterPill(c,unit==c){unit=c} }
                        }
                    }
                    Field(amount,{amount=it},phrase("المبلغ المستلم","Amount received")+" ("+unit+")",KeyboardType.Decimal)
                    if (left == null) Text(phrase("راجع المبلغ. لا يمكن تجاوز الرصيد.","Check the amount. It cannot exceed the balance."),color=Ui.Bad)
                    else Text(phrase("المتبقي","Balance") + "  " + fx.display(left),color=if(left>0)Ui.Warn else Ui.Good)
                } else Text(phrase("اشتراك سابق يُحصّل بعملته الأصلية.","This older subscription uses its original currency."),color=Ui.Muted)
            }
            if (stale) Text(phrase("تغيّر الراوتر أو سعر الصرف. أعد فتح الدفع.","Router or exchange rate changed. Reopen payment."),color=Ui.Bad)
        }
    },confirmButton={Button(enabled=ready,onClick={
        if (owner == vm.activeId.value && live == fx) {
            dismiss()
            vm.setPaid(subscriber,year,month,true,input,receipt)
        }
    }){Text(if (left != null && left > 0) phrase("تسجيل دفعة جزئية","Record partial payment") else phrase("تأكيد الدفع","Confirm payment"))}},
    dismissButton={TextButton(onClick=dismiss){Text("Cancel")}})
}
