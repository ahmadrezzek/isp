package com.ispmanager.app.ui

import com.ispmanager.app.data.display
import com.ispmanager.app.data.partial
import com.ispmanager.app.data.monthSale
import com.ispmanager.app.data.dues
import com.ispmanager.app.data.balanceText

import com.ispmanager.app.data.TrafficText

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CellTower
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Router
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import kotlinx.coroutines.delay
import com.ispmanager.app.data.tr
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.CommentCodec
import com.ispmanager.app.data.DishWatch
import com.ispmanager.app.data.Sector
import com.ispmanager.app.data.Subscriber
import com.ispmanager.app.data.payStatus
import java.time.LocalDate

private fun openWeb(context: android.content.Context, host: String, onFail: () -> Unit) {
    if (host.isBlank()) return onFail()
    val url = if (host.startsWith("http")) host else "http://$host"
    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { onFail() }
}

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

@Composable
fun DetailScreen(vm: AppViewModel, id: String, onBack: () -> Unit, onEdit: () -> Unit) {
    val subs by vm.subscribers.collectAsStateWithLifecycle()
    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val busy by vm.loading.collectAsStateWithLifecycle()
    val sales by vm.sales.collectAsStateWithLifecycle()
    val ledger = remember(sales) { sales.associateBy { it.id } }
    val dishes by vm.dishes.collectAsStateWithLifecycle()
    val sectors by vm.sectors.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val s = subs.firstOrNull { it.id == id }

    var confirmDelete by remember { mutableStateOf(false) }
    var pendingDevice by remember(id) { mutableStateOf<String?>(null) }
    val outside by vm.outside.collectAsStateWithLifecycle()
    fun openTarget(address: String) {
        val ip = address.trim()
        if (outside) pendingDevice = ip
        else openWeb(context, ip) { vm.message.value = tr("Cannot open the page.") }
    }
    var extendDialog by remember { mutableStateOf(false) }
    val fx by vm.exchange.collectAsStateWithLifecycle()
    var collect by remember(id) { mutableStateOf<Triple<Subscriber,Int,Int>?>(null) }
    var reverse by remember(id) { mutableStateOf<Triple<Subscriber,Int,Int>?>(null) }
    var receiptFor by remember(id) { mutableStateOf<List<Pair<Int, Int>>?>(null) }
    val traffic by vm.subTraffic.collectAsStateWithLifecycle()
    val currentTraffic by vm.subTrafficCurrent.collectAsStateWithLifecycle()
    val trafficRoute by vm.routeState.collectAsStateWithLifecycle()

    // Live traffic of this subscriber's PPPoE session, refreshed every 2 seconds while the page is open.
    val username = s?.username
    val online = s?.online == true
    val trafficRouter by vm.activeId.collectAsStateWithLifecycle()
    VisibleUpdates(trafficRouter,username,online,trafficRoute) {
        vm.clearSubTraffic()
        if(username!=null && online && trafficRoute in setOf("Local network","Connected via VPN")){
            while (true) {
                vm.tickSubTraffic(username)
                delay(2000)
            }
        }
    }
    DisposableEffect(id,username) { onDispose { vm.clearSubTraffic(); vm.clearReport() } }

    Column(Modifier.fillMaxSize()) {
        Bar(
            title = "Subscriber",
            onBack = onBack,
            actions = { TextButton(onClick = onEdit) { Text("Edit") } }
        )
        if (s == null) {
            Text("This subscriber is no longer in the list.", color = Ui.Muted, modifier = Modifier.padding(20.dp))
            return@Column
        }
        val today = billingToday()
        var yearShown by remember(trafficRouter, id, today.year) { mutableStateOf(today.year) }
        val dues = remember(s,today) { s.dues(today) }
        val yearOpen = dues.outstanding.filter { it.period.year == yearShown }
        val pay = payStatus(s.info,today)
        val (payFg, payBg) = payColors(pay.kind)
        val (statusText, statusColor) = when {
            s.disabled -> "Disabled" to Ui.Off
            s.online -> "Online" to Ui.Good
            else -> "Offline" to Ui.Bad
        }

        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(s.label, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(
                        listOf(s.info.phone, s.info.day?.let { tr("pays on day %s", it) }.orEmpty())
                            .filter { it.isNotBlank() }.joinToString(" · "),
                        color = Ui.Muted,
                        fontSize = 13.sp
                    )
                }
                StatusDot(statusText, statusColor)
            }

            if (s.info.phone.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    IconAction(Icons.Filled.Call, "Call", Modifier.weight(1f)) {
                        try { context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + s.info.phone.filter { it.isDigit() || it == '+' }))) }
                        catch (e: Exception) { vm.message.value = tr("No app can make calls.") }
                    }
                    IconAction(Icons.Filled.Chat, "WhatsApp", Modifier.weight(1f), tint = Ui.Good) {
                        try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/" + whatsappNumber(s.info.phone)))) }
                        catch (e: Exception) { vm.message.value = tr("No app can open WhatsApp links.") }
                    }
                }
            }

            SectionCard("Account") {
                KeyValue("Username", s.username)
                KeyValue("Address", s.address)
                if (s.online) {
                    KeyValue("Connected for", com.ispmanager.app.data.rosSeconds(s.uptime).let { if (it > 0) com.ispmanager.app.data.durationText(it) else s.uptime })
                } else if (!s.disabled) {
                    val off = com.ispmanager.app.data.secondsSince(s.lastLoggedOut)
                    if (off != null) KeyValue("Offline for", com.ispmanager.app.data.durationText(off))
                    KeyValue("Went offline at", s.lastLoggedOut)
                }
                if (s.lastReason.isNotBlank()) KeyValue("Last disconnect reason", s.lastReason)
                KeyValue("Sector", s.info.sector?.toString() ?: "")
                if (s.online) {
                    val last = currentTraffic?.takeIf{trafficRoute in setOf("Local network","Connected via VPN")}
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Live traffic", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        Column {
                            Text(last?.let{TrafficText.speed(it.first,false)} ?: "—", color = Ui.Primary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            Text(last?.let{TrafficText.speed(it.second,true)} ?: "—", color = Ui.Orange, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }
                    Sparkline(
                        down = traffic.map { it.first }, up = traffic.map { it.second },
                        modifier = Modifier.fillMaxWidth().height(70.dp)
                    )
                } else {
                    Text("Live traffic appears when the subscriber is online.", color = Ui.Muted, fontSize = 12.sp)
                }
                val sectorOf = sectors.firstOrNull { it.num == s.info.sector }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    IconAction(Icons.Filled.RestartAlt, "Restart", Modifier.weight(1f), enabled = s.online, tint = Ui.Warn) {
                        vm.restartConnection(s)
                    }
                    IconAction(Icons.Filled.Router, "Router", Modifier.weight(1f), enabled = s.online) {
                        openTarget(s.address)
                    }
                    IconAction(Icons.Filled.CellTower, "Sector", Modifier.weight(1f), enabled = !sectorOf?.host.isNullOrBlank()) {
                        openTarget(sectorOf?.host.orEmpty())
                    }
                }
            }

            val dish = dishes.firstOrNull { it.user == s.username }
            val diag = diagnose(s, dish, sectors.firstOrNull { it.num == s.info.sector })
            Surface(color = diag.bg, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text(tr("Diagnosis: %s", diag.title), fontWeight = FontWeight.Bold, color = diag.fg, fontSize = 14.sp)
                    Text(diag.text, fontSize = 13.sp)
                }
            }

            GroupLabel("Line and dish")
            SectionCard("Dish") {
                KeyValue("Dish IP", s.info.dishIp)
                KeyValue("Dish MAC", s.info.dishMac)
                KeyValue(
                    "Router check",
                    when {
                        dish == null -> "Not monitored"
                        dish.isUp -> if (dish.since.isNotBlank()) tr("Replying since %s", dish.since) else tr("Replying")
                        dish.isDown -> if (dish.since.isNotBlank()) tr("Not replying since %s", dish.since) else tr("Not replying")
                        else -> "Waiting for first check"
                    }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    IconAction(Icons.Filled.OpenInBrowser, "Open dish", Modifier.weight(1f), enabled = s.info.dishIp.isNotBlank()) {
                        openTarget(s.info.dishIp)
                    }
                }
            }

            val sectorHost = sectors.firstOrNull { it.num == s.info.sector }?.host.orEmpty()
            OpeningsCard(vm, s.info.dishIp, sectorHost, s.address)
            pendingDevice?.let { target ->
                OpenDeviceDialog(
                    target,
                    onOpen = { port, minutes ->
                        pendingDevice = null
                        if (outside) vm.openDevice(target, port, minutes) { url ->
                            openWeb(context, url) { vm.message.value = tr("Cannot open the page.") }
                        }
                    },
                    onDismiss = { pendingDevice = null }
                )
            }

            SubscriberNote(vm,s.username)
            DishFromSectorCard(vm, s, sectors)

            CloudUsage(vm,s.username)
            Button(onClick={vm.runReport(s)},modifier=Modifier.fillMaxWidth()){ Text("Full subscriber check") }
            val rep by vm.report.collectAsStateWithLifecycle()
            rep?.let { r ->
                var technical by remember(r){ mutableStateOf(false) }
                val clipboard=androidx.compose.ui.platform.LocalClipboardManager.current
                val current=if(technical) r.owner else r.text
                AlertDialog(
                    onDismissRequest = { if (!r.running) vm.clearReport() },
                    title = { Text("Complaint report") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                            when {
                                r.running -> {
                                    Text("Measuring the line. Keep the app open.", fontSize = 13.sp)
                                    androidx.compose.material3.LinearProgressIndicator(progress = { r.progress }, modifier = Modifier.fillMaxWidth())
                                }
                                r.error.isNotBlank() -> Text(r.error, color = Ui.Bad)
                                else -> {
                                    SegmentTabs(listOf(tr("Subscriber"),tr("Network owner")),if(technical) 1 else 0){ technical=it==1 }
                                    Text(current,fontSize=13.sp)
                                    TextButton(onClick={clipboard.setText(androidx.compose.ui.text.AnnotatedString(current))}){ Text("Copy report") }
                                    TextButton(onClick={vm.runReport(s)}){Text("Check again")}
                                }
                            }
                        }
                    },
                    confirmButton = {
                        if (!technical && s.info.phone.isNotBlank() && !r.running && r.text.isNotBlank()) Row {
                            TextButton(onClick = {
                                try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/" + whatsappNumber(s.info.phone) + "?text=" + Uri.encode(r.text)))) }
                                catch (e: Exception) { vm.message.value = tr("No app can open WhatsApp links.") }
                            }) { Text("WhatsApp") }
                        }
                    },
                    dismissButton = { TextButton(onClick = { vm.clearReport() }) { Text(if (r.running) "Cancel" else "Close") } }
                )
            }

            GroupLabel("Speed")
            SectionCard("Speed") {
                PickerField(
                    label = "PPP profile",
                    value = s.profile,
                    options = profiles,
                    optionLabel = { p -> if (p.rateLimit.isBlank()) p.name else "${p.name}  (${p.rateLimit})" },
                    onPick = { p -> if (p.name != s.profile) vm.changeProfile(s, p.name) }
                )
                Text("The connection restarts for a moment after changing the speed.", color = Ui.Muted, fontSize = 12.sp)
            }

            FreeSubCard(vm, s)

            GroupLabel("Billing")
            if (!s.historyMissing) SectionCard(phrase("رصيد الاشتراكات","Subscription balance")) {
                DebtSummary(listOf(dues),fx)
                dues.past.firstOrNull()?.let { first ->
                    val p = first.period
                    TextButton(onClick={yearShown=p.year;collect=Triple(s,p.year,p.monthValue)}) {
                        Text(phrase("تحصيل أقدم دين","Collect oldest balance")+" · $p")
                    }
                }
                if (dues.past.any { s.partial(it.period.year,it.period.monthValue)==null }) {
                    Text(phrase("تُقدّر الأشهر السابقة بلا دفعات بسعر الاشتراك الحالي بعد الخصم.",
                        "Past months without payments use the current discounted price."),
                        fontSize=12.sp,color=Ui.Muted)
                }
            }
            if (!s.historyMissing) SectionCard(tr("Payments %s", yearShown)) {
                BillingYearPicker(yearShown,today.year) { yearShown=it }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        s.info.net?.let { n ->
                            fx.display(n,s.info.currency)+phrase(" شهريًا"," monthly") +
                                (s.info.discount?.takeIf { it > 0 }?.let { "  (" + "خصم "+com.ispmanager.app.data.priced(it,s.info.currency) + ")" } ?: "")
                        } ?: tr("No monthly fee set"),
                        color = Ui.Muted,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                    if (yearShown == today.year) androidx.compose.material3.Surface(color = payBg, shape = RoundedCornerShape(50)) {
                        Text(
                            pay.label,
                            color = payFg,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
                KeyValue(phrase("متبقي السنة","Year balance"),yearOpen.balanceText(fx,phrase("سعر غير محدد","No price")))
                for (rowStart in 0 until 12 step 6) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        for (m in rowStart + 1..rowStart + 6) {
                            val recorded = s.info.isPaid(yearShown, m)
                            val paid = recorded ?: false.takeIf { yearOpen.any { it.period.monthValue == m } }
                            val partial = s.partial(yearShown,m)
                            val (fg, bg) = when (paid) {
                                true -> Ui.Good to Ui.GoodBg
                                false -> Ui.Warn to Ui.WarnBg
                                null -> Ui.Off to Ui.OffBg
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .background(bg, RoundedCornerShape(10.dp))
                                    .clickable(enabled = !busy) {
                                        when {
                                            yearShown < today.year && partial != null ->
                                                vm.message.value = phrase("دفعة جزئية محفوظة. استخدم تحصيل المتبقي.",
                                                    "Installment protected. Use Collect balance.")
                                            yearShown < today.year -> vm.markPreviousMonth(s, yearShown, m)
                                            paid == true -> reverse = Triple(s, yearShown, m)
                                            else -> collect = Triple(s, yearShown, m)
                                        }
                                    }
                                    .padding(vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(MONTHS[m - 1], color = fg, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                Text(
                                    when {
                                        partial != null -> phrase("جزئي", "Part")
                                        yearShown < today.year && recorded == null && paid == false -> phrase("مستحق", "Due")
                                        paid == true -> "paid"
                                        paid == false -> "unpaid"
                                        else -> "-"
                                    },
                                    color = fg,
                                    fontSize = 11.sp,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                }
                if (yearShown < today.year) {
                    Text(phrase("اضغط الشهر الفارغ أو المستحق لتعليمه غير مدفوع، ثم اضغطه ثانية لتعليمه مدفوعًا. لا تتغيّر المبيعات. للقبض استخدم تحصيل المتبقي.",
                        "Tap an unmarked or due month to mark it unpaid, then tap again to mark it paid. Sales stay unchanged. Use Collect balance to record cash."),
                        color = Ui.Muted, fontSize = 12.sp)
                    // A real receipt can only be removed by the explicit, confirmed reversal.
                    for (m in 1..12) {
                        if (s.info.isPaid(yearShown, m) == true && s.monthSale(ledger, yearShown, m) != null) {
                            TextButton(enabled = !busy, onClick = { reverse = Triple(s, yearShown, m) }) {
                                Text(phrase("مراجعة إلغاء السداد", "Review payment reversal") + " · $m/$yearShown")
                            }
                        }
                    }
                } else {
                    Text(phrase("اضغط الشهر لتحصيل دفعة أو إلغاء السداد.","Tap a month to collect a payment or reverse settlement."), color=Ui.Muted,fontSize=12.sp)
                }
                yearOpen.forEach { charge ->
                    val m = charge.period.monthValue
                    if (charge.period < java.time.YearMonth.from(today) || s.partial(yearShown,m)!=null) {
                        TextButton(onClick={collect=Triple(s,yearShown,m)}) {
                            Text("$m/$yearShown · "+phrase("تحصيل المتبقي","Collect balance")+"  "+
                                listOf(charge).balanceText(fx,phrase("سعر غير محدد","No price")),color=Ui.Warn)
                        }
                    }
                }
                s.info.until?.let { KeyValue("Extended until", it.toString()) }
                OutlinedButton(onClick = { extendDialog = true }, modifier = Modifier.fillMaxWidth()) { Text("Extend payment deadline") }
            }

            PaymentArchiveCard(vm,s,today.year)
            SectionCard("Stored in the router comment") {
                Text(
                    s.rawComment.ifBlank { "(empty)" },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    enabled=!s.historyMissing && yearShown==today.year && s.info.isPaid(today.year,today.monthValue)!=true,
                    onClick = { collect=Triple(s,today.year,today.monthValue) },
                    modifier = Modifier.weight(1.4f)
                ) { Text(tr("Mark %s as paid", tr(MONTHS[today.monthValue - 1]))) }
                OutlinedButton(
                    onClick = { vm.setDisabled(s, !s.disabled) },
                    modifier = Modifier.weight(1f)
                ) { Text(if (s.disabled) "Enable" else "Disable") }
            }
            OutlinedButton(
                onClick = {
                    val paid = s.info.months.filterKeys { it==yearShown }.flatMap { (y, m) -> m.filter { it.value }.keys.map { y to it } }
                    val cur = today.year to today.monthValue
                    receiptFor = listOf(if (cur in paid) cur else paid.maxWithOrNull(compareBy({ it.first }, { it.second })) ?: cur)
                },
                enabled = !s.historyMissing && s.info.months[yearShown]?.values?.any { it } == true,
                modifier = Modifier.fillMaxWidth()
            ) { Text("Payment receipt") }
            OutlinedButton(
                onClick = { confirmDelete = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Ui.Bad),
                modifier = Modifier.fillMaxWidth()
            ) { Text("Delete subscriber") }
        }

        collect?.let { (target,year,month) ->
            CollectDialog(vm,target,year,month,{collect=null}) { receiptFor=listOf(year to month) }
        }
        reverse?.let { (target,year,month) ->
            ConfirmDialog(phrase("إلغاء سداد الشهر","Reverse month payment"),
                phrase("سيعود الشهر غير مدفوع وتُحذف كل دفعاته من دفتر التحصيل.","The month will become unpaid and all of its payments will be removed from the ledger.")+"  $month/$year",
                phrase("إلغاء السداد","Reverse payment"),true,
                { reverse=null; vm.setPaid(target,year,month,false) },{ reverse=null })
        }
        receiptFor?.let { ReceiptDialog(vm, s, it) { receiptFor = null } }

        if (extendDialog) {
            ChoiceDialog(
                title = tr("Extend payment deadline"),
                options = listOf(3, 7, 14, 30, 0),
                optionLabel = { if (it == 0) tr("Remove the extension") else tr("%s days from today", it) },
                onPick = { vm.extend(s, if (it == 0) null else it) },
                onDismiss = { extendDialog = false }
            )
        }

        if (confirmDelete) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { Text(tr("Delete %s?", s.label)) },
                text = { DialogBody { Text("The PPP secret is removed from the router. This cannot be undone.") } },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDelete = false
                        vm.deleteSubscriber(s) { onBack() }
                    }) { Text("Delete", color = Ui.Bad) }
                },
                dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
            )
        }
    }
}

private data class Diag(val title: String, val text: String, val fg: Color, val bg: Color)

private fun hint(s: Subscriber): String =
    com.ispmanager.app.data.disconnectHint(s.lastReason)?.let { "\n" + tr("Likely cause: %s", tr(it.first)) } ?: ""

private fun diagnose(s: Subscriber, dish: DishWatch?, sector: Sector?): Diag {
    val dishUp = when {
        dish == null -> null
        dish.isUp -> true
        dish.isDown -> false
        else -> null
    }
    return when {
        s.disabled -> Diag(tr("account is disabled"), tr("This subscriber is switched off on purpose."), Ui.Off, Ui.OffBg)
        sector != null && sector.isDown -> Diag(
            tr("Sector %s is down", sector.num),
            tr("The transmitter dish does not reply, so every receiver behind it is offline."), Ui.Bad, Ui.BadBg
        )
        dish == null && s.online -> Diag(tr("account is online"), tr("No dish is monitored for this subscriber. Add the dish IP and sync from Settings."), Ui.Good, Ui.GoodBg)
        dish == null -> Diag(tr("account is offline"), tr("No dish is monitored, so the cause is unknown. Add the dish IP and sync from Settings.") + hint(s), Ui.Warn, Ui.WarnBg)
        dishUp == true && s.online -> Diag(tr("all healthy"), tr("The dish replies to ping and the PPPoE account is connected."), Ui.Good, Ui.GoodBg)
        dishUp == true -> Diag(tr("problem at the subscriber"), tr("The dish replies but the account is offline. Check the customer's router, cable or password.") + hint(s), Ui.Warn, Ui.WarnBg)
        dishUp == false && !s.online -> Diag(tr("dish is not replying"), tr("Check the dish, its power or the link to the sector.") + hint(s), Ui.Bad, Ui.BadBg)
        dishUp == false -> Diag(tr("dish does not answer ping"), tr("The account is online, so check that the dish IP saved here is correct."), Ui.Warn, Ui.WarnBg)
        else -> Diag(tr("waiting for the first check"), tr("The router has not tested this dish yet."), Ui.Off, Ui.OffBg)
    }
}

@Composable
private fun CloudUsage(vm: AppViewModel,user:String) {
    val id by vm.activeId.collectAsStateWithLifecycle()
    var data by remember(user,id){mutableStateOf<com.ispmanager.app.data.UsageWindow?>(null)}
    VisibleUpdates(user,id){
        while(true){
            try {
                val next=com.ispmanager.app.data.usageWindow(vm.serverTraffic(user))
                if(vm.activeId.value==id)data=next
            } catch(e:kotlinx.coroutines.CancellationException){throw e}
              catch(_:Exception){data=data?.copy(stale=true)}
            kotlinx.coroutines.delay(60000)
        }
    }
    SectionCard("Data usage") {
        val snapshot=data
        if(snapshot==null) Text("No server samples yet",color=Ui.Muted)
        else {
            val today=snapshot.today
            val rows=snapshot.rows
            val days=snapshot.days
            val month=snapshot.month
            KeyValue("Last 30 days",TrafficText.usage(days.sumOf{it.second},days.sumOf{it.third}))
            UsageBars(days,Modifier.fillMaxWidth().height(70.dp))
            KeyValue(if(snapshot.partialMonth) phrase("هذا الشهر (آخر 30 يوماً فقط)","This month (last 30 days only)") else tr("This month"),if(rows.keys.none{it.startsWith(today.toString().take(7))}) "—" else TrafficText.usage(month.sumOf{it.second},month.sumOf{it.third}))
            if(snapshot.stale) Text("No recent readings",color=Ui.Warn)
            var show by remember { mutableStateOf(false) }
            TextButton(onClick={show=!show}){ Text("Daily details") }
            if(show) for((date,d,u) in days.reversed()) {
                val r=rows[date.toString()]
                KeyValue(date.toString(),if(r==null) "—" else TrafficText.usage(d,u)+(if(r.optInt("gaps")>0) " *" else ""))
            }
            if(show) Text("* Incomplete readings",color=Ui.Muted)
        }
    }
}
