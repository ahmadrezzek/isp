package com.ispmanager.app.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.CommentCodec
import com.ispmanager.app.data.PayKind
import com.ispmanager.app.data.Subscriber
import com.ispmanager.app.data.payStatus
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/** Country code added to local numbers that start with 0 (Syria). Change it for another country. */
private const val COUNTRY_CODE = "963"

private fun whatsappNumber(phone: String): String {
    val digits = phone.filter { it.isDigit() }
    return when {
        digits.startsWith("00") -> digits.drop(2)
        digits.startsWith("0") -> COUNTRY_CODE + digits.drop(1)
        else -> digits
    }
}

private fun money(v: Double): String = "$" + String.format(Locale.US, "%,.0f", v)

@Composable
fun PaymentsScreen(vm: AppViewModel, onOpenSub: (String) -> Unit) {
    val subs by vm.subscribers.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val today = LocalDate.now()

    val active = subs.filter { !it.disabled }
    fun fee(s: Subscriber) = s.info.fee ?: 0.0
    fun paidIn(s: Subscriber, d: LocalDate) = s.info.isPaid(d.year, d.monthValue) == true

    val expected = active.sumOf { fee(it) }
    val collected = active.filter { paidIn(it, today) }.sumOf { fee(it) }
    val paidCount = active.count { paidIn(it, today) }
    val unpaid = active.filter { payStatus(it.info).kind == PayKind.UNPAID }
    val soon = active.count { payStatus(it.info).kind == PayKind.SOON }
    val noFee = active.count { it.info.fee == null }
    val progress = if (expected > 0) (collected / expected).toFloat().coerceIn(0f, 1f) else 0f

    val months = (5 downTo 0).map { today.minusMonths(it.toLong()) }
    val totals = months.map { d -> active.filter { paidIn(it, d) }.sumOf { fee(it) } }
    val top = totals.maxOrNull()?.takeIf { it > 0 } ?: 1.0

    fun remind(s: Subscriber) {
        val number = whatsappNumber(s.info.phone)
        if (number.isEmpty()) {
            vm.message.value = "${s.label} has no phone number."
            return
        }
        val feeText = s.info.fee?.let { " of ${money(it)}" }.orEmpty()
        val text = "Hello ${s.label}, this is a friendly reminder that your internet payment$feeText is due. Thank you."
        val uri = Uri.parse("https://wa.me/$number?text=" + Uri.encode(text))
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: ActivityNotFoundException) {
            vm.message.value = "No app can open WhatsApp links."
        }
    }

    Column(Modifier.fillMaxSize()) {
        Bar("Payments")
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SectionCard {
                Text(
                    "Collected in ${today.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}",
                    color = Ui.Muted,
                    fontSize = 13.sp
                )
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(money(collected), fontSize = 32.sp, fontWeight = FontWeight.Bold)
                    Text("of ${money(expected)} expected", color = Ui.Muted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 6.dp))
                }
                Box(Modifier.fillMaxWidth().height(8.dp).background(Color(0xFFEEF1F5), RoundedCornerShape(4.dp))) {
                    Box(Modifier.fillMaxWidth(progress).height(8.dp).background(Ui.Primary, RoundedCornerShape(4.dp)))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Stat("Paid", paidCount.toString(), Ui.Good)
                    Stat("Unpaid", unpaid.size.toString(), Ui.Bad)
                    Stat("Due soon", soon.toString(), Ui.Warn)
                    Stat("Remaining", money(expected - collected), Ui.Off)
                }
                if (noFee > 0) {
                    Text(
                        "$noFee subscribers have no monthly fee set, so they count as $0.",
                        color = Ui.Warn,
                        fontSize = 12.sp
                    )
                }
            }

            SectionCard("Last 6 months") {
                Row(
                    Modifier.fillMaxWidth().height(130.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Bottom
                ) {
                    months.forEachIndexed { i, d ->
                        val current = i == months.lastIndex
                        Column(
                            Modifier.weight(1f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Bottom
                        ) {
                            Text(money(totals[i]), fontSize = 10.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height((80 * (totals[i] / top)).coerceAtLeast(2.0).dp)
                                    .background(
                                        if (current) Ui.Primary else Color(0xFFC9D6F2),
                                        RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp)
                                    )
                            )
                            Text(
                                d.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH),
                                color = Ui.Muted,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(top = 3.dp)
                            )
                        }
                    }
                }
                Text(
                    "Past months use each subscriber's current monthly fee.",
                    color = Ui.Muted,
                    fontSize = 11.sp
                )
            }

            Text("Unpaid · send a reminder", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            if (unpaid.isEmpty()) {
                Text("Nobody is late this month.", color = Ui.Muted)
            }
            unpaid.sortedBy { it.info.day ?: 99 }.forEach { s ->
                Surface(
                    color = Color.White,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Ui.Line, RoundedCornerShape(14.dp))
                        .clickable { onOpenSub(s.id) }
                ) {
                    Row(Modifier.padding(start = 14.dp, end = 10.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s.label, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            Text(
                                listOf(
                                    s.info.day?.let { "pays on day $it" }.orEmpty(),
                                    s.info.fee?.let { money(it) }.orEmpty()
                                ).filter { it.isNotBlank() }.joinToString(" · "),
                                color = Ui.Warn,
                                fontSize = 12.sp
                            )
                        }
                        OutlinedButton(onClick = { remind(s) }) { Text("WhatsApp", fontSize = 13.sp) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Stat(label: String, value: String, color: Color) {
    Column {
        Text(label, color = Ui.Muted, fontSize = 12.sp)
        Text(value, color = color, fontWeight = FontWeight.Bold, fontSize = 17.sp)
    }
}
