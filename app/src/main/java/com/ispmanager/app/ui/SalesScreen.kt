package com.ispmanager.app.ui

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

private class Bucket(val label: String,val currency:String, var hsSum: BigDecimal = BigDecimal.ZERO, var hsN: Int = 0, var bbSum: BigDecimal = BigDecimal.ZERO, var bbN: Int = 0)

private fun money(v: Double) = "$" + CommentCodec.fmtFee(v)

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

    val buckets = sales.filter { only == null || (it.kind == SaleEntry.HOTSPOT) == (only == SaleEntry.HOTSPOT) }.groupBy { (if (tab == 0) it.date else it.date.take(7)) to it.currency }
        .map { (key, list) ->
            Bucket(key.first+" · "+key.second,currency=key.second).also { b ->
                list.forEach { e ->
                    if (e.kind == SaleEntry.HOTSPOT) { b.hsSum += BigDecimal.valueOf(e.amount); b.hsN++ } else { b.bbSum += BigDecimal.valueOf(e.amount); b.bbN++ }
                }
            }
        }.sortedByDescending { it.label }

    Column(Modifier.fillMaxSize()) {
        if (!embedded) Bar("Sales", onBack = onBack)
        SegmentTabs(listOf(tr("Daily"), tr("Monthly")), tab, emptyMap()) { tab = it }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("A hotspot card counts on the day it is first used. A broadband month counts on the day it is marked paid.", color = Ui.Muted, fontSize = 12.sp)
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
            items(buckets, key = { "sales-" + it.label }) { b ->
                SectionCard {
                    Text(b.label, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    if (only == null || only == SaleEntry.HOTSPOT) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(tr("Hotspot") + " (" + b.hsN + ")")
                        Text(b.hsSum.stripTrailingZeros().toPlainString() + if (b.currency.isBlank()) "" else " "+b.currency, fontWeight = FontWeight.SemiBold)
                    }
                    if (only == null || only == SaleEntry.BROADBAND) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(tr("Broadband") + " (" + b.bbN + ")")
                        Text((if(b.currency=="$")"$"+b.bbSum.stripTrailingZeros().toPlainString() else b.bbSum.stripTrailingZeros().toPlainString()+" "+b.currency), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}
