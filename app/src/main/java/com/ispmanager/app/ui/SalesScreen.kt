package com.ispmanager.app.ui

import com.ispmanager.app.data.paymentTotal
import com.ispmanager.app.data.billingMoney
import com.ispmanager.app.data.hotspotTotals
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
import com.ispmanager.app.data.SaleEntry
import com.ispmanager.app.data.tr

private class Bucket(val label:String,val cards:List<SaleEntry>,val payments:List<SaleEntry>)

/** Daily and monthly sales, hotspot cards and broadband payments apart. */
@Composable
fun SalesScreen(vm: AppViewModel, onBack: (() -> Unit)? = null, embedded: Boolean = false, only: String? = null) {
    val sales by vm.sales.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    var tab by remember { mutableStateOf(0) }
    // Reading the cards records the ones used since the last visit.
    LaunchedEffect(Unit) { vm.loadCards() }

    val buckets = remember(sales,only,tab) {
        sales.filter { only==null || it.kind==only }.groupBy { if(tab==0) it.date else it.date.take(7) }
            .map { (key,list) -> Bucket(key,list.filter { it.kind==SaleEntry.HOTSPOT },
                list.filter { it.kind==SaleEntry.BROADBAND }) }.sortedByDescending { it.label }
    }

    Column(Modifier.fillMaxSize()) {
        if (!embedded) Bar("Sales", onBack = onBack)
        SegmentTabs(listOf(tr("Daily"), tr("Monthly")), tab, emptyMap()) { tab = it }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("A hotspot card counts on the day it is first used. A broadband month counts on the day it is marked paid.", color = Ui.Muted, fontSize = 12.sp)
                    if(buckets.any { b -> b.cards.any { it.unit.isBlank() } })
                        Text(phrase("علامة ? تعني أن العملة غير مسجّلة. تُعرض هذه الأسعار منفصلة.","? means currency was not recorded. These prices are shown separately."),color=Ui.Muted,fontSize=12.sp)
                    OutlinedButton(onClick = { vm.loadCards() }, enabled = !loading, modifier = Modifier.fillMaxWidth()) { Text("Refresh") }
                }
            }
            if (buckets.isEmpty()) item { Text("No sales recorded yet.", color = Ui.Muted, modifier = Modifier.padding(8.dp)) }
            items(buckets, key = { "sales-" + it.label }) { b ->
                SectionCard {
                    Text(b.label, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    if (only == null || only == SaleEntry.HOTSPOT) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(tr("Hotspot") + " (" + b.cards.size + ")")
                        Text(hotspotTotals(b.cards), modifier=Modifier.weight(1f), textAlign=androidx.compose.ui.text.style.TextAlign.End, fontWeight = FontWeight.SemiBold)
                    }
                    if (only == null || only == SaleEntry.BROADBAND) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(tr("Broadband") + " (" + b.payments.size + ")")
                        Text(billingMoney(b.payments.paymentTotal()), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}
