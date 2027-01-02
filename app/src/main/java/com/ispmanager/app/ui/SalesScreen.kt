package com.ispmanager.app.ui

import com.ispmanager.app.data.annualCash
import com.ispmanager.app.data.dues
import com.ispmanager.app.data.balanceText
import com.ispmanager.app.data.cashRows
import com.ispmanager.app.data.cashTotals
import com.ispmanager.app.data.decimalMoney

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.CommentCodec
import com.ispmanager.app.data.SaleEntry
import com.ispmanager.app.data.tr
import java.math.BigDecimal

/** Daily and monthly sales, hotspot cards and broadband payments apart. */
@Composable
fun SalesScreen(vm: AppViewModel, onBack: (() -> Unit)? = null, embedded: Boolean = false, only: String? = null) {
    val sales by vm.sales.collectAsStateWithLifecycle()
    val subscribers by vm.subscribers.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val pending by vm.pendingBilling.collectAsStateWithLifecycle()
    val ledgerIssue by vm.salesLedgerIssue.collectAsStateWithLifecycle()
    val lang by vm.language.collectAsStateWithLifecycle()
    val ar=lang==com.ispmanager.app.data.Lang.AR
    var tab by remember { mutableStateOf(0) }
    
    // Reading the cards records the ones used since the last visit.
    LaunchedEffect(only) { vm.refreshSales(only) }

    val today = billingToday()
    val router by vm.activeId.collectAsStateWithLifecycle()
    var year by remember(router,today.year) { mutableStateOf(today.year) }
    var combined by remember(router,only) { mutableStateOf(only == null) }
    val buckets = remember(sales,tab,only) {
        if (tab==2) return@remember emptyList()
        sales.filter { only == null || it.kind == only }.cashRows()
            .groupBy { if (tab == 0) it.date else it.date.take(7) }
            .toList().sortedByDescending { it.first }
    }

    Column(Modifier.fillMaxSize()) {
        if (!embedded) Bar("Sales", onBack = onBack)
        SegmentTabs(listOf(tr("Daily"), tr("Monthly"),phrase("سنوي","Annual")), tab, emptyMap()) { tab = it }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(phrase("تُعرض الدفعات يوم قبضها بعملتها الفعلية، والبطاقات يوم أول استخدام.","Payments appear in the currency and on the date received. Cards count on first use."), color = Ui.Muted, fontSize = 12.sp)
                    if(only!=SaleEntry.HOTSPOT && subscribers.any { it.historyMissing })
                        Text(phrase("تعذّر تأكيد بعض الدفعات من الخادم. تظهر آخر مبيعات محفوظة على الهاتف.",
                            "Some server records are unavailable. Showing the last sales saved on this phone."),color=Ui.Warn)
                    if(ledgerIssue)Text(if(ar)"تعذر قراءة دفتر التحصيل. الأرقام المعروضة قد تكون ناقصة؛ لم يتم حذف البيانات." else "Sales ledger could not be read. Displayed totals may be incomplete; data has not been deleted.",color=Ui.Bad)
                    pending?.let { name ->
                        Text(if(ar)"دفعة معلقة: $name. راجع حالة الراوتر قبل متابعة الدفعات." else "Pending payment: $name. Review the router state before continuing.",color=Ui.Bad)
                        Text(if(ar)"مراجعة العمليات القديمة تقرأ الراوتر فقط: تؤكد النتيجة المطابقة أو تلغي الطلب إذا بقيت الحالة الأصلية." else "Review only reads the router: it confirms a matching result or clears the request if the original state remains.",color=Ui.Muted,fontSize=12.sp)
                        OutlinedButton(onClick={vm.reviewPendingPayment()},enabled=!loading,modifier=Modifier.fillMaxWidth()){
                            Text(if(ar)"مراجعة الدفعة المعلقة" else "Review pending payment")
                        }
                    }
                    OutlinedButton(onClick = { vm.refreshSales(only) }, enabled = !loading, modifier = Modifier.fillMaxWidth()) { Text("Refresh") }
                }
            }
            if (tab==2) {
                item {
                    val customers by vm.subscribers.collectAsStateWithLifecycle()
                    val scope = if (combined) null else only
                    val annual = remember(sales,scope,year) {
                        sales.filter { scope == null || it.kind == scope }.cashRows().annualCash(year)
                    }
                    SectionCard(phrase("التقرير المالي السنوي","Annual financial report")) {
                        BillingYearPicker(year,today.year) { year=it }
                        if (only!=null) SegmentTabs(listOf(
                            tr(if (only==SaleEntry.HOTSPOT) "Hotspot" else "Broadband"),
                            phrase("الكل","All")
                        ),if(combined)1 else 0) { combined=it==1 }
                        Text(phrase("إجمالي المقبوضات حسب تاريخ القبض","Cash by date received"),
                            color=Ui.Muted,fontSize=13.sp)
                        Text(annual.rows.cashTotals(),fontWeight=FontWeight.Bold,fontSize=20.sp,color=Ui.Primary)
                        if (annual.rows.any { it.usd != null } && annual.rows.any { it.currency != "$" }) {
                            Text(phrase("ما يعادل بالدولار حسب الدفعات المسجلة","Recorded USD equivalent")+
                                " · "+decimalMoney(annual.usd,"$"),fontWeight=FontWeight.Bold)
                        }
                        if (annual.withoutRate>0)
                            Text(phrase("دفعات بلا سعر صرف، مستثناة من المعادل بالدولار","Payments without a rate, excluded from USD")+
                                " · "+annual.withoutRate,color=Ui.Warn,fontSize=12.sp)
                        annual.rows.groupBy { it.kind }.forEach { (kind,rows) ->
                            val title = tr(if (kind==SaleEntry.HOTSPOT) "Hotspot" else "Broadband")
                            Text(title+" ("+rows.size+") · "+rows.cashTotals(),fontSize=14.sp)
                        }
                        if (annual.rows.isEmpty()) Text(phrase("لا توجد مقبوضات مسجّلة لهذه السنة.","No recorded receipts this year."),color=Ui.Muted)
                        if (scope!=SaleEntry.HOTSPOT) {
                            if(customers.any { it.historyMissing }) Text(phrase("الأرصدة غير مكتملة. حدّث الأرشيف.",
                                "Open balances incomplete. Refresh archive."),color=Ui.Warn,fontSize=12.sp)
                            val open = remember(customers,today,year) {
                                customers.filterNot { it.disabled }.flatMap { it.dues(today).outstanding }
                                    .filter { it.period.year == year }
                            }
                            Text(phrase("متبقي اشتراكات السنة للنشطين حتى اليوم","Still open for active subscribers for this year")+
                                " · "+open.balanceText(unknown=phrase("سعر غير محدد","No price")),color=Ui.Warn,fontWeight=FontWeight.Bold)
                            Text(phrase("المتبقي حسب شهر الاشتراك. الأشهر بلا دفعات تُقدّر بالسعر الحالي بعد الخصم.",
                                "Open balances follow the subscription month. Months without payments use current discounted rates."),color=Ui.Muted,fontSize=12.sp)
                        }
                    }
                    SectionCard(phrase("المقبوضات الشهرية","Monthly receipts")) {
                        for (month in 1..(if(year==today.year) today.monthValue else 12)) {
                            val title=java.time.Month.of(month).getDisplayName(java.time.format.TextStyle.FULL,java.util.Locale.ENGLISH)
                            KeyValue(tr(title),annual.byMonth[month].orEmpty().cashTotals())
                        }
                    }
                }
            } else if (buckets.isEmpty()) item { Text("No sales recorded yet.", color = Ui.Muted, modifier = Modifier.padding(8.dp)) }
            items(buckets, key = { it.first }) { (period,rows) ->
                SectionCard {
                    Text(period,fontWeight=FontWeight.Bold,fontSize=16.sp)
                    rows.groupBy { it.kind }.forEach { (kind,group) ->
                        Text(tr(if(kind==SaleEntry.HOTSPOT) "Hotspot" else "Broadband")+" ("+group.size+")",color=Ui.Muted)
                        Text(group.cashTotals(),fontWeight=FontWeight.SemiBold)
                    }
                    val dollars = rows.mapNotNull { it.usd }
                    if (dollars.isNotEmpty() && rows.any { it.currency!="$" }) {
                        val total = decimalMoney(dollars.sumOf { BigDecimal.valueOf(it) },"$")
                        Text(phrase("الإجمالي بالدولار","USD total")+"  "+total,color=Ui.Primary,fontWeight=FontWeight.Bold)
                    }
                    if (dollars.size < rows.size) Text(phrase("المبالغ القديمة بلا سعر صرف تظهر بعملتها ولا تدخل في إجمالي الدولار.",
                        "Older amounts without an exchange rate are shown separately and excluded from USD totals."),color=Ui.Muted,fontSize=12.sp)
                }
            }
        }
    }
}
