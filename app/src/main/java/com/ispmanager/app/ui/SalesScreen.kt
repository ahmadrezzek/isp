package com.ispmanager.app.ui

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
    val loading by vm.loading.collectAsStateWithLifecycle()
    val pending by vm.pendingBilling.collectAsStateWithLifecycle()
    val ledgerIssue by vm.salesLedgerIssue.collectAsStateWithLifecycle()
    val lang by vm.language.collectAsStateWithLifecycle()
    val ar=lang==com.ispmanager.app.data.Lang.AR
    var tab by remember { mutableStateOf(0) }
    
    // Reading the cards records the ones used since the last visit.
    LaunchedEffect(Unit) { vm.loadCards() }

    val buckets = remember(sales,tab,only) {
        sales.filter { only == null || it.kind == only }.cashRows()
            .groupBy { if (tab == 0) it.date else it.date.take(7) }
            .toList().sortedByDescending { it.first }
    }

    Column(Modifier.fillMaxSize()) {
        if (!embedded) Bar("Sales", onBack = onBack)
        SegmentTabs(listOf(tr("Daily"), tr("Monthly")), tab, emptyMap()) { tab = it }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(phrase("تُعرض الدفعات يوم قبضها بعملتها الفعلية، والبطاقات يوم أول استخدام.","Payments appear in the currency and on the date received. Cards count on first use."), color = Ui.Muted, fontSize = 12.sp)
                    if(ledgerIssue)Text(if(ar)"تعذر قراءة دفتر التحصيل. الأرقام المعروضة قد تكون ناقصة؛ لم يتم حذف البيانات." else "Sales ledger could not be read. Displayed totals may be incomplete; data has not been deleted.",color=Ui.Bad)
                    pending?.let { name ->
                        Text(if(ar)"دفعة معلقة: $name. راجع حالة الراوتر قبل متابعة الدفعات." else "Pending payment: $name. Review the router state before continuing.",color=Ui.Bad)
                        Text(if(ar)"المراجعة تقرأ الراوتر فقط: تؤكد النتيجة المطابقة أو تلغي الطلب إذا بقيت الحالة الأصلية." else "Review only reads the router: it confirms a matching result or clears the request if the original state remains.",color=Ui.Muted,fontSize=12.sp)
                        OutlinedButton(onClick={vm.reviewPendingPayment()},enabled=!loading,modifier=Modifier.fillMaxWidth()){
                            Text(if(ar)"مراجعة الدفعة المعلقة" else "Review pending payment")
                        }
                    }
                    OutlinedButton(onClick = { vm.loadCards() }, enabled = !loading, modifier = Modifier.fillMaxWidth()) { Text("Refresh") }
                }
            }
            if (buckets.isEmpty()) item { Text("No sales recorded yet.", color = Ui.Muted, modifier = Modifier.padding(8.dp)) }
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
