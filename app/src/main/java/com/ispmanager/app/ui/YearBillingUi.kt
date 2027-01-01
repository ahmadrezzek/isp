package com.ispmanager.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ispmanager.app.data.*
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.Duration
import kotlinx.coroutines.delay

/** Refresh visible billing screens when the phone passes midnight, even with no router changes. */
@Composable
internal fun billingToday(): LocalDate = produceState(LocalDate.now()) {
    while (true) {
        val now = ZonedDateTime.now()
        value = now.toLocalDate()
        val midnight = value.plusDays(1).atStartOfDay(now.zone)
        delay(Duration.between(now,midnight).toMillis().coerceIn(100L,60_000L))
    }
}.value

@Composable
internal fun BillingYearPicker(year: Int, current: Int, onChange: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.SpaceBetween) {
        TextButton(enabled=year>1,onClick={onChange(year-1)}) { Text(phrase("السابقة","Previous")) }
        TextButton(onClick={onChange(current)}) {
            Text(year.toString(),fontWeight=FontWeight.Bold,color=Ui.Primary,fontSize=19.sp)
        }
        TextButton(enabled=year<current,onClick={onChange(year+1)}) { Text(phrase("التالية","Next")) }
    }
}

@Composable
internal fun DebtSummary(accounts: Collection<Dues>, fx: Exchange?) {
    val past = accounts.flatMap { it.past }
    val current = accounts.mapNotNull { it.current }
    val unknown = phrase("سعر غير محدد","No price")
    @Composable fun amount(label:String, rows:List<Charge>, highlight:Boolean=false) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(label, Modifier.weight(1f),fontSize=13.sp,color=Ui.Muted)
            Text(rows.balanceText(fx,unknown),Modifier.weight(1.1f),fontSize=14.sp,
                fontWeight=FontWeight.Bold,color=if(highlight) Ui.Primary else Ui.Text)
        }
    }
    amount(phrase("متأخرات سابقة","Past balances"),past)
    amount(phrase("متبقي الشهر الحالي","Current balance"),current)
    amount(phrase("إجمالي المتبقي","Total outstanding"),past+current,true)
    if (accounts.any { it.current != null && !it.dueNow })
        Text(phrase("يشمل الإجمالي مبالغ لم يحن موعدها بعد.","Total includes amounts not due yet."),fontSize=12.sp,color=Ui.Muted)
}
