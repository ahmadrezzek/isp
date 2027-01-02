package com.ispmanager.app.ui

import com.ispmanager.app.data.cashRows
import com.ispmanager.app.data.cashTotals
import com.ispmanager.app.data.monthBalance
import com.ispmanager.app.data.dues
import com.ispmanager.app.data.display

import com.ispmanager.app.data.TrafficText

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.MonetizationOn
import androidx.compose.material.icons.filled.PeopleAlt
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.filled.TrendingDown
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ispmanager.app.data.Lang
import com.ispmanager.app.data.PayKind
import com.ispmanager.app.data.payStatus
import com.ispmanager.app.data.tr
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale


@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    vm: AppViewModel,
    onOpenClients: () -> Unit,
    onOpenSub: (String) -> Unit,
    onOpenSector: (String) -> Unit,
    onAdd: () -> Unit,
    onOpenAlerts: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenHotspot: () -> Unit = {},
    onOpenSales: () -> Unit = {}
) {
    val subs by vm.subscribers.collectAsStateWithLifecycle()
    val sectors by vm.sectors.collectAsStateWithLifecycle()
    val netwatchKnown by vm.netwatchKnown.collectAsStateWithLifecycle()
    val dishes by vm.dishes.collectAsStateWithLifecycle()
    val res by vm.resource.collectAsStateWithLifecycle()
    val wan by vm.wanName.collectAsStateWithLifecycle()
    val wanHistory by vm.wanHistory.collectAsStateWithLifecycle()
    val wanCurrent by vm.wanCurrent.collectAsStateWithLifecycle()
    val top by vm.topUsers.collectAsStateWithLifecycle()
    val error by vm.dashError.collectAsStateWithLifecycle()
    val language by vm.language.collectAsStateWithLifecycle()
    val salesList by vm.sales.collectAsStateWithLifecycle()
    val pendingBilling by vm.pendingBilling.collectAsStateWithLifecycle()
    val ledgerIssue by vm.salesLedgerIssue.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val owner = LocalLifecycleOwner.current
    val route by vm.routeState.collectAsStateWithLifecycle()
    val connected = route=="Local network" || route=="Connected via VPN"

    val routerKey by vm.activeId.collectAsStateWithLifecycle()
    val manual=remember(routerKey){androidx.compose.runtime.mutableIntStateOf(0)}
    val counts by androidx.compose.runtime.produceState<Pair<Int,Int>?>(null, routerKey, route, owner,manual.intValue) {
        value = null
        if (connected) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = vm.dashboardCards()
                delay(30000L)
            }
        }
    }

    // Live data: a sample every 2 seconds, the client list again every 30 seconds, only while visible.
    LaunchedEffect(route,routerKey,owner) {
        if (!connected) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            vm.loadDashboard()
            var n = 0
            while (true) {
                delay(2000)
                vm.tickDashboard()
                if (++n % 15 == 0) launch { vm.refreshQuiet() }
            }
        }
    }

    val total = subs.size
    val disabled = subs.count { it.disabled }
    val online = subs.count { it.online }
    val offline = subs.count { !it.online && !it.disabled }
    val active = subs.filter { !it.disabled && !it.historyMissing }
    val today = billingToday()
    val unpaid = active.filter { payStatus(it.info).kind == PayKind.UNPAID }
    val dueSoon = active.count { payStatus(it.info).kind == PayKind.SOON }
    val fx by vm.exchange.collectAsStateWithLifecycle()
    val ledger = remember(salesList) { salesList.associateBy { it.id } }
    val dues = remember(active,today) { active.map { it.dues(today) } }
    val amounts=active.groupBy{it.info.currency}.map{(unit,rows)->
        val balances = rows.map { it.monthBalance(ledger,today.year,today.monthValue) }
        val collected = balances.sumOf { it.collected }
        val expected = collected + balances.sumOf { it.outstanding }
        com.ispmanager.app.data.priced(collected,unit)+" / "+fx.display(expected,unit)
    }.joinToString(" · ").ifBlank{"0"}


    val downSectors = sectors.filter { netwatchKnown && it.isDown }
    val byUser = subs.associateBy { it.username }
    val lonelyDishes = dishes.filter { d -> netwatchKnown && d.isDown && com.ispmanager.app.data.sectorConfirmedUp(byUser[d.user]?.info?.sector,sectors) }
    val almostFull = sectors.filter { s -> s.max > 0 && subs.count { it.info.sector == s.num }.toFloat() / s.max >= 0.9f }

    val dateText = today.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale(language.code)))

    val updated by vm.lastRefresh.collectAsStateWithLifecycle()
    val subscriberIssue by vm.subscriberReadIssue.collectAsStateWithLifecycle()
    androidx.compose.material3.pulltorefresh.PullToRefreshBox(
        isRefreshing=loading,
        onRefresh={ if(connected){ if(!loading){ manual.intValue++;vm.refresh() } } else vm.retryRoute.value++ },
        modifier=Modifier.fillMaxSize()
    ) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(0.dp)
        ) {
            // Hero header with status.
            Box(
                Modifier.fillMaxWidth()
                    .background(
                        androidx.compose.ui.graphics.Brush.verticalGradient(
                            listOf(
                                if (Ui.dark) Color(0xFF0D1E36) else Color(0xFFE8EFFF),
                                Ui.Page
                            )
                        )
                    )
                    .padding(horizontal = 16.dp, vertical = 6.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)){RouterSelector(vm)}
                        InlineSupport()
                    }
                    // Top row: lang + settings
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(dateText, color = Ui.Muted, fontSize = 12.sp)
                        }
                        Box(
                            Modifier
                                .background(Ui.Card, RoundedCornerShape(50))
                                .border(1.dp, Ui.Line, RoundedCornerShape(50))
                                .clickable { vm.setLanguage(if (language == Lang.AR) Lang.EN else Lang.AR) }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(if (language == Lang.AR) "EN" else "ع", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                        IconButton(onClick=onOpenAlerts,modifier=Modifier.size(40.dp)){
                            val count=downSectors.size+dishes.count{it.isDown}
                            androidx.compose.material3.BadgedBox(badge={if(count>0)androidx.compose.material3.Badge{Text(count.toString())}}){
                                Icon(Icons.Filled.Notifications,contentDescription=tr("Alerts"),tint=Ui.Muted)
                            }
                        }
                        IconButton(onClick = onOpenSettings, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Filled.Settings, contentDescription = com.ispmanager.app.data.translate(LocalLang.current, "Settings"), tint = Ui.Muted)
                        }
                    }
                    // Title + router status
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("Overview", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, color = Ui.Text)
                        }
                        ConnectionBadge(vm)
                    }
                    Row(verticalAlignment=Alignment.CenterVertically){
                        Column(Modifier.weight(1f)){
                            Text(phrase("تحديث المشتركين ","Subscribers updated ")+(updated?.let {
                                java.text.SimpleDateFormat("HH:mm:ss",Locale.getDefault()).format(java.util.Date(it))
                            } ?: "—"),fontSize=12.sp,color=Ui.Muted)
                            if(subscriberIssue != null || updated==null || System.currentTimeMillis()-(updated ?: 0L) !in 0L..90_000L)
                                Text("Subscriber data may be stale",fontSize=12.sp,color=Ui.Warn)
                        }
                        Diagnostics(vm)
                    }
                }
            }

            Column(
                Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp, top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {

            if (!connected && vm.activeConn()!=null) return@Column
            if (!connected) {
                SectionCard {
                    Text("No router yet", fontWeight = FontWeight.Bold)
                    Text("Open Settings and add your router connection.", color = Ui.Muted, fontSize = 13.sp)
                    Button(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) { Text("Open Settings") }
                }
                return@Column
            }


            error?.let {
                Surface(color = Ui.BadBg, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                    Text(it, color = Ui.Bad, fontSize = 13.sp, modifier = Modifier.padding(12.dp))
                }
            }

            run {
                val todays = salesList.cashRows().filter { it.date == today.toString() }
                val (hs, bb) = todays.partition { it.kind == com.ispmanager.app.data.SaleEntry.HOTSPOT }
                @Composable fun line(label:String, value:String, tint:Color, open:()->Unit) {
                    Row(Modifier.fillMaxWidth().clickable(onClick=open).padding(vertical=3.dp),
                        verticalAlignment=Alignment.CenterVertically) {
                        Text(label, modifier=Modifier.weight(1f), fontSize=14.sp)
                        Text(value, color=tint, fontWeight=FontWeight.Bold, fontSize=15.sp)
                    }
                }
                SectionCard {
                    if(!netwatchKnown || sectors.any{!it.isUp && !it.isDown && !it.status.equals("disabled",true)} ||
                        dishes.any{!it.isUp && !it.isDown && !it.status.equals("disabled",true)})
                        Text("Monitoring data incomplete",color=Ui.Warn,fontSize=12.sp)
                    line("Broadband", total.toString(), Ui.Primary, onOpenClients)
                    line("Online now", online.toString(), Ui.Good, onOpenClients)
                    line("Offline", offline.toString() + " · " + tr("%s disabled", disabled), Ui.Bad, onOpenClients)
                    line("Unpaid", unpaid.size.toString() + " · " + tr("%s due soon", dueSoon), Ui.Warn, onOpenClients)
                    line("Current month paid / total", amounts, Ui.Primary, onOpenSales)
                    DebtSummary(dues,fx)
                    if(subs.any { it.historyMissing }) Text(phrase("الأرصدة غير مكتملة. حدّث أرشيف الدفعات.",
                        "Balances incomplete. Refresh the payment archive."),color=Ui.Warn,fontSize=12.sp)
                    if(pendingBilling!=null || ledgerIssue)Text(phrase("تنبيه: دفتر التحصيل بحاجة إلى مراجعة.","Sales ledger needs review."),color=Ui.Bad,fontSize=12.sp,modifier=Modifier.clickable(onClick=onOpenSales))
                    line("Today's sales", tr("%s payments", bb.size) + " · " + bb.cashTotals(), Ui.Primary, onOpenSales)
                }
                SectionCard {
                    line("Hotspot", tr("%s cards total", counts?.first?.toString() ?: "—"), Ui.Primary, onOpenHotspot)
                    line("Connected cards", counts?.second?.toString() ?: "—", Ui.Good, onOpenHotspot)
                    line("Today's sales", tr("%s cards", hs.size) + " · " + hs.cashTotals(), Ui.Primary, onOpenSales)
                }
            }

            // Four lights: Google, the server, the router's gateway and one the owner picks.
            ConnectionMonitorCard(vm)

            // Live WAN graph.
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("WAN traffic", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Text(
                            if (wan != null) tr("Port %s · recent valid samples",wan) else tr("WAN port unavailable"),
                            color = Ui.Muted,
                            fontSize = 12.sp
                        )
                    }
                    val last=wanCurrent?.takeIf{connected}
                    Column(horizontalAlignment = Alignment.End) {
                        Text(last?.let{TrafficText.speed(it.first,false)} ?: "—", color = Ui.Primary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text(last?.let{TrafficText.speed(it.second,true)} ?: "—", color = Ui.Orange, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    }
                }
                Sparkline(
                    down = wanHistory.map { it.first },
                    up = wanHistory.map { it.second },
                    modifier = Modifier.fillMaxWidth().height(110.dp)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    LegendDot("Download", Ui.Primary)
                    LegendDot("Upload", Ui.Orange)
                }
            }

            // Router information.
            res?.let { r ->
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(r.identity.ifBlank { r.board.ifBlank { "Router" } }, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Text(
                                listOf(r.board, "RouterOS " + r.version).filter { it.isNotBlank() }.joinToString(" · "),
                                color = Ui.Muted,
                                fontSize = 12.sp
                            )
                        }
                        Pill(tr("up %s", r.uptime), Ui.Off, Ui.OffBg)
                    }
                    Meter("CPU", r.cpu, 80)
                    Meter("Memory", r.memUsedPercent, 90)
                    if (r.storageUsedPercent > 0) Meter("Storage", r.storageUsedPercent, 90)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        r.temperature?.let { SmallValue("Temperature", "$it°C") }
                        r.voltage?.let { SmallValue("Voltage", "$it V") }
                        SmallValue("Subscribers", total.toString())
                        SmallValue("Sectors", sectors.size.toString())
                    }
                }
            }

            // Needs attention.
            SectionCard("Needs attention") {
                var any = false
                downSectors.forEach { s ->
                    any = true
                    val affected = subs.count { it.info.sector == s.num }
                    AttentionRow(
                        tr("%s is not replying", sectorTitle(s.num, s.name)),
                        tr("%s subscribers affected", affected), Ui.Bad
                    ) { onOpenSector(s.id) }
                }
                if (lonelyDishes.isNotEmpty()) {
                    any = true
                    AttentionRow(tr("%s dishes are not replying", lonelyDishes.size), tr("Check individual devices"), Ui.Bad) { onOpenAlerts() }
                }
                if (unpaid.isNotEmpty()) {
                    any = true
                    AttentionRow(tr("%s subscribers have not paid", unpaid.size), tr("Send a reminder from Payments"), Ui.Warn) { onOpenClients() }
                }
                almostFull.forEach { s ->
                    any = true
                    AttentionRow(tr("%s is almost full", sectorTitle(s.num, s.name)), tr("%s / %s receivers", subs.count { it.info.sector == s.num }, s.max), Ui.Warn) { onOpenSector(s.id) }
                }
                if (!any) Text(if (loading) "Loading..." else "Everything looks fine.", color = Ui.Good, fontSize = 14.sp)
            }

            // Top users right now.
            if (top.isNotEmpty()) {
                SectionCard("Top users right now") {
                    top.forEach { u ->
                        Row(
                            Modifier.fillMaxWidth().clickable { onOpenSub(u.id) },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(u.label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1)
                            Column {
                                Text(TrafficText.speed(u.down, false), color = Ui.Primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                Text(TrafficText.speed(u.up, true), color = Ui.Orange, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = onAdd, modifier = Modifier.weight(1f).height(50.dp)) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(6.dp))
                    Text("Add subscriber")
                }
                FilledTonalButton(onClick = onOpenClients, modifier = Modifier.weight(1f).height(50.dp)) {
                    Icon(Icons.Filled.PeopleAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(6.dp))
                    Text("All clients")
                }
            }
            } // end inner Column
        }
    }
}

@Composable
private fun LegendDot(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.height(8.dp).padding(end = 0.dp).background(color, RoundedCornerShape(50)).padding(horizontal = 4.dp))
        Text(label, color = Ui.Muted, fontSize = 11.sp, modifier = Modifier.padding(start = 6.dp))
    }
}

@Composable
private fun Meter(label: String, percent: Int, warnAt: Int) {
    val shown = percent.coerceIn(0, 100)
    val color = if (percent >= warnAt) Ui.Bad else Ui.Primary
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = Ui.Muted, fontSize = 12.sp)
            Text("$percent%", fontSize = 12.sp, fontWeight = FontWeight.Bold,
                color = if (percent >= warnAt) Ui.Bad else Ui.Text)
        }
        Box(Modifier.fillMaxWidth().height(7.dp).background(Ui.Track, RoundedCornerShape(4.dp))) {
            Box(Modifier.fillMaxWidth(shown / 100f).height(7.dp).background(color, RoundedCornerShape(4.dp)))
        }
    }
}

@Composable
private fun SmallValue(label: String, value: String) {
    Column {
        Text(label, color = Ui.Muted, fontSize = 11.sp)
        Text(value, fontWeight = FontWeight.Bold, fontSize = 14.sp)
    }
}

@Composable
private fun AttentionRow(title: String, sub: String, color: Color, onClick: () -> Unit) {
    val bg = color.copy(alpha = if (Ui.dark) 0.08f else 0.06f)
    Row(
        Modifier.fillMaxWidth()
            .background(bg, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(Modifier.size(width = 3.dp, height = 36.dp).background(color, RoundedCornerShape(2.dp)))
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = Ui.Text)
            Text(sub, color = Ui.Muted, fontSize = 12.sp)
        }
        Icon(Icons.Filled.GridView, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
    }
}

@Composable
internal fun RouterSelector(vm:AppViewModel, enabled:Boolean=true) {
    val list by vm.connections.collectAsStateWithLifecycle()
    val current by vm.activeId.collectAsStateWithLifecycle()
    val dialog=remember { androidx.compose.runtime.mutableStateOf(false) }
    if(list.isEmpty()) return
    val selected=list.firstOrNull { it.id==current }
    OutlinedButton(onClick={dialog.value=true},enabled=enabled && list.size>1){
        Text((selected?.name?.takeIf{it.isNotBlank()} ?: selected?.host ?: tr("Select a linked router"))+if(list.size>1) " ▾" else "")
    }
    if(dialog.value) ChoiceDialog(title=tr("My routers"),options=list,
        optionLabel={it.name+" · "+(it.tunnelHost ?: it.host)},
        onPick={if(it.id!=current) vm.setActive(it.id)},onDismiss={dialog.value=false})
}
