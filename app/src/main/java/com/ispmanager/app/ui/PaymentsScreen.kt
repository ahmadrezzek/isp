package com.ispmanager.app.ui

import com.ispmanager.app.data.netTotal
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import com.ispmanager.app.data.tr
import com.ispmanager.app.data.billingTarget
import com.ispmanager.app.data.sameCutoff
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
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

/** Calling code added to local numbers that start with 0. Set from the settings. */
object Dialing {
    @Volatile var code: String = ""
}

internal fun whatsappNumber(phone: String): String {
    val digits = normalizeDigits(phone).filter { it.isDigit() }
    return when {
        digits.startsWith("00") -> digits.drop(2)
        digits.startsWith("0") && Dialing.code.isNotBlank() -> Dialing.code + digits.drop(1)
        else -> digits
    }
}

private fun money(v: Double): String = com.ispmanager.app.data.billingMoney(v)

@Composable
fun PaymentsScreen(vm: AppViewModel, onOpenSub: (String) -> Unit, embedded: Boolean = false) {
    val subs by vm.subscribers.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val today = LocalDate.now()

    val active = subs.filter { !it.disabled }
    fun paidIn(s: Subscriber, d: LocalDate) = s.info.isPaid(d.year, d.monthValue) == true

    val expected = active.netTotal()
    val collected = active.filter { paidIn(it, today) }.netTotal()
    val paidCount = active.count { paidIn(it, today) }
    val unpaid = active.filter { payStatus(it.info,today).kind == PayKind.UNPAID }
    val soon = active.count { payStatus(it.info,today).kind == PayKind.SOON }
    val noFee = active.count { it.info.fee == null }
    val progress = if (expected > 0) (collected / expected).toFloat().coerceIn(0f, 1f) else 0f

    val months = (5 downTo 0).map { today.minusMonths(it.toLong()) }
    val totals = months.map { d -> active.filter { paidIn(it, d) }.netTotal() }
    val top = totals.maxOrNull()?.takeIf { it > 0 } ?: 1.0

    val router by vm.activeId.collectAsStateWithLifecycle()
    var searching by remember(router){mutableStateOf(false)}
    var query by remember(router){mutableStateOf("")}
    var selected by remember(router){mutableStateOf(emptySet<Triple<String,String,String>>())}
    fun target(s:Subscriber)=Triple(s.id,s.username,whatsappNumber(s.info.phone))
    val eligible=unpaid.filter { whatsappNumber(it.info.phone).isNotEmpty() }.map { target(it) }.toSet()
    LaunchedEffect(eligible){selected=selected.intersect(eligible)}
    fun changed(){
        vm.message.value=phrase("تغيّرت بيانات الفوترة. راجع القائمة وأعد المحاولة.","Billing data changed. Review the list and retry.")
    }
    fun remind(s: Subscriber) {
        val now=LocalDate.now()
        val live=vm.subscribers.value.singleOrNull{it.id==s.id}
        if(router==null || router!=vm.activeId.value || live==null || live.disabled ||
            live.billingTarget()!=s.billingTarget() || payStatus(live.info,now).kind!=PayKind.UNPAID){
            changed()
            return
        }
        val number = whatsappNumber(s.info.phone)
        if (number.isEmpty()) {
            vm.message.value = tr("%s has no phone number.", s.label)
            return
        }
        val owed = com.ispmanager.app.data.unpaidMonths(s.info, now)
        if(owed.isEmpty()){changed();return}
        val loc = if (com.ispmanager.app.data.I18n.current == com.ispmanager.app.data.Lang.AR) Locale("ar") else Locale.ENGLISH
        val monthNames = owed.joinToString("، ".takeIf { loc.language == "ar" } ?: ", ") { (y, m) ->
            java.time.Month.of(m).getDisplayName(TextStyle.FULL, loc) + if (y != now.year) " $y" else ""
        }
        val total = s.info.net?.let { java.math.BigDecimal.valueOf(it).multiply(owed.size.toBigDecimal()).toDouble() }
        val template = vm.reminder.value
        val text = if (template.isBlank()) {
            val sum = total?.let { " (" + tr("total %s", money(it)) + ")" }.orEmpty()
            tr("Hello %s, this is a friendly reminder that your internet subscription is unpaid for: %s%s. Thank you.", s.label, monthNames, sum)
        } else {
            template.replace("{name}", s.label).replace("{amount}", total?.let { money(it) }.orEmpty())
                .replace("{total}", total?.let { money(it) }.orEmpty())
                .replace("{months}", monthNames).replace("{count}", owed.size.toString())
                .replace("{day}", s.info.day?.toString().orEmpty())
        }
        val estimate=if(template.isBlank() && total!=null && owed.size>1)
            phrase("المبلغ تقديري حسب الاشتراك الحالي بعد الخصم.","Estimated using the current monthly fee after discounts.")
            else ""
        val uri = Uri.parse("https://wa.me/$number?text=" + Uri.encode(if(estimate.isEmpty())text else "$text\n$estimate"))
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri))
            selected=selected-target(s)
        } catch (e: ActivityNotFoundException) {
            vm.message.value = tr("No app can open WhatsApp links.")
        }
    }

    Column(Modifier.fillMaxSize()) {
        if (!embedded) Bar("Billing")
        val cutoff = vm.cutoffList()
        val shown=cutoff.map { it.first.billingTarget() }
        var confirmCut by remember(router,shown){mutableStateOf(false)}
        val sectorsList by vm.sectors.collectAsStateWithLifecycle()
        val visible=remember(unpaid,query){
            unpaid.filter { s ->
                com.ispmanager.app.data.matchesReminder(query,s.label,s.username,s.info.phone,whatsappNumber(s.info.phone))
            }.sortedBy { it.info.day ?: 99 }
        }
        val recipients=visible.filter{target(it) in selected && target(it) in eligible}
        LazyColumn(Modifier.fillMaxSize(),contentPadding=androidx.compose.foundation.layout.PaddingValues(horizontal=16.dp,vertical=8.dp),
            verticalArrangement=Arrangement.spacedBy(12.dp)){
          item(key="billing-summary"){
           Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
            if (cutoff.isNotEmpty()) {
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("To cut off soon", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Ui.Bad)
                            Text(tr("Late by %s days or more", vm.cutoffDays.value), color = Ui.Muted, fontSize = 12.sp)
                        }
                        Pill(cutoff.size.toString(), Ui.Bad, Ui.BadBg)
                    }
                    cutoff.take(6).forEach { (s, late) ->
                        Row(Modifier.fillMaxWidth().clickable { onOpenSub(s.id) }, verticalAlignment = Alignment.CenterVertically) {
                            Text(s.label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1)
                            Text(tr("%s days late", late), color = Ui.Warn, fontSize = 12.sp)
                        }
                    }
                    if (cutoff.size > 6) Text(tr("and %s more", cutoff.size - 6), color = Ui.Muted, fontSize = 12.sp)
                    OutlinedButton(onClick = { confirmCut = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(tr("Disable these %s accounts", cutoff.size), color = Ui.Bad)
                    }
                }
            }
            if (confirmCut) {
                ConfirmDialog(
                    title = tr("Disable %s accounts?", cutoff.size),
                    text = tr("They are switched off and disconnected. You can undo this right after, or enable them one by one."),
                    confirm = tr("Disable"), danger = true,
                    onConfirm = {
                        val live=vm.cutoffList().map{it.first}
                        if(sameCutoff(router,vm.activeId.value,shown,live.map{it.billingTarget()}))
                            vm.bulkDisable(live,true){}
                        else changed()
                    },
                    onDismiss = { confirmCut = false }
                )
            }

            SectionCard {
                Text(
                    tr("Collected in %s", tr(today.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH))),
                    color = Ui.Muted,
                    fontSize = 13.sp
                )
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(money(collected), fontSize = 32.sp, fontWeight = FontWeight.Bold)
                    Text(tr("of %s expected", money(expected)), color = Ui.Muted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 6.dp))
                }
                Box(Modifier.fillMaxWidth().height(8.dp).background(Ui.Track, RoundedCornerShape(4.dp))) {
                    Box(Modifier.fillMaxWidth(progress).height(8.dp).background(Ui.Primary, RoundedCornerShape(4.dp)))
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Stat("Paid", paidCount.toString(), Ui.Good)
                    Stat("Unpaid", unpaid.size.toString(), Ui.Bad)
                    Stat("Due soon", soon.toString(), Ui.Warn)
                    Stat("Remaining", money(expected - collected), Ui.Off)
                }
                if (noFee > 0) {
                    Text(
                        tr("%s subscribers have no monthly fee set, so they count as $0.", noFee),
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
                                        if (current) Ui.Primary else Ui.TrackBar,
                                        RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp)
                                    )
                            )
                            Text(
                                tr(d.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)),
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

            OutlinedButton(
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    shareMonthlyReport(
                        context,
                        ReportData(
                            title = tr(today.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)) + " " + today.year,
                            total = subs.size,
                            online = subs.count { it.online },
                            paid = paidCount,
                            unpaid = unpaid.size,
                            collected = collected,
                            expected = expected,
                            sectors = sectorsList.map { sc -> sectorTitle(sc.num, sc.name) to subs.count { it.info.sector == sc.num } },
                            months = months.mapIndexed { i, d -> tr(d.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)) to totals[i] }
                        )
                    )
                }
            ) { Text("Share monthly report (image)") }

            Text("Unpaid · send a reminder", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            if (unpaid.isEmpty()) {
                Text("Nobody is late this month.", color = Ui.Muted)
            }
            OutlinedButton(onClick={searching=!searching;query=""}){
                Text(if(searching) phrase("إغلاق البحث","Close search") else phrase("بحث","Search"))
            }
            if(searching) androidx.compose.material3.OutlinedTextField(value=query,onValueChange={query=it},
                modifier=Modifier.fillMaxWidth(),singleLine=true,
                label={Text(phrase("بحث بالاسم أو المستخدم أو الهاتف","Name, username or phone"))},
                trailingIcon={if(query.isNotEmpty()) androidx.compose.material3.TextButton(onClick={query=""}){Text("×")}})
            if(recipients.isNotEmpty()) Row {
                OutlinedButton(onClick={remind(recipients.first())}){
                    Text(phrase("فتح التالي في واتساب","Next in WhatsApp")+" ("+recipients.size+")")
                }
                androidx.compose.material3.TextButton(onClick={selected=emptySet()}){Text(phrase("إلغاء","Clear"))}
            }
            if(visible.isEmpty() && unpaid.isNotEmpty()) Text(phrase("لا توجد نتائج","No matches"))
           }
          }
            items(visible,key={"unpaid-"+it.id}) { s ->
                Surface(
                    color = Ui.Card,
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
                                    s.info.day?.let { tr("pays on day %s", it) }.orEmpty(),
                                    s.info.net?.let { money(it) }.orEmpty()
                                ).filter { it.isNotBlank() }.joinToString(" · "),
                                color = Ui.Warn,
                                fontSize = 12.sp
                            )
                        }
                        androidx.compose.material3.Checkbox(checked=target(s) in selected,enabled=target(s) in eligible,
                            onCheckedChange={selected=if(it) selected+target(s) else selected-target(s)})
                        OutlinedButton(enabled=recipients.isEmpty() || target(s) in selected,onClick = { remind(s) }) { Text("WhatsApp", fontSize = 13.sp) }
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
