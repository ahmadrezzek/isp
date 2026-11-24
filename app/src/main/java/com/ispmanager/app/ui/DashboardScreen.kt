package com.ispmanager.app.ui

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ispmanager.app.data.Lang
import com.ispmanager.app.data.PayKind
import com.ispmanager.app.data.formatBps
import com.ispmanager.app.data.payStatus
import com.ispmanager.app.data.tr
import kotlinx.coroutines.delay
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale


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
    val dishes by vm.dishes.collectAsStateWithLifecycle()
    val res by vm.resource.collectAsStateWithLifecycle()
    val wan by vm.wanName.collectAsStateWithLifecycle()
    val wanHistory by vm.wanHistory.collectAsStateWithLifecycle()
    val top by vm.topUsers.collectAsStateWithLifecycle()
    val error by vm.dashError.collectAsStateWithLifecycle()
    val language by vm.language.collectAsStateWithLifecycle()
    val salesList by vm.sales.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val owner = LocalLifecycleOwner.current
    val connected = vm.activeConn() != null

    // Live data: a sample every 2 seconds, the client list again every 30 seconds, only while visible.
    LaunchedEffect(connected) {
        if (!connected) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            vm.loadDashboard()
            var n = 0
            while (true) {
                delay(2000)
                vm.tickDashboard()
                if (++n % 15 == 0) vm.refreshQuiet()
            }
        }
    }

    val total = subs.size
    val disabled = subs.count { it.disabled }
    val online = subs.count { it.online }
    val offline = subs.count { !it.online && !it.disabled }
    val active = subs.filter { !it.disabled }
    val today = LocalDate.now()
    val unpaid = active.filter { payStatus(it.info).kind == PayKind.UNPAID }
    val dueSoon = active.count { payStatus(it.info).kind == PayKind.SOON }
    val expected = active.sumOf { it.info.net ?: 0.0 }
    val collected = active.filter { it.info.isPaid(today.year, today.monthValue) == true }.sumOf { it.info.net ?: 0.0 }

    val downSectors = sectors.filter { it.isDown }
    val downNums = downSectors.map { it.num }.toSet()
    val byUser = subs.associateBy { it.username }
    val lonelyDishes = dishes.filter { d -> d.isDown && (byUser[d.user]?.info?.sector).let { it == null || it !in downNums } }
    val almostFull = sectors.filter { s -> s.max > 0 && subs.count { it.info.sector == s.num }.toFloat() / s.max >= 0.9f }

    val routerOk = connected && res != null && error == null
    val dateText = today.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale(language.code)))

    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header: date, title, router pill, language switch and settings.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(dateText, color = Ui.Muted, fontSize = 13.sp)
                    Text("Overview", fontSize = 26.sp, fontWeight = FontWeight.Bold)
                }
                if (connected) {
                    if (routerOk) Pill(tr("Router online"), Ui.Good, Ui.GoodBg)
                    else if (error != null) Pill(tr("Router unreachable"), Ui.Bad, Ui.BadBg)
                    else Pill(tr("Connecting..."), Ui.Off, Ui.OffBg)
                }
                Box(
                    Modifier
                        .padding(start = 8.dp)
                        .background(Ui.Card, RoundedCornerShape(50))
                        .border(1.dp, Ui.Line, RoundedCornerShape(50))
                        .clickable { vm.setLanguage(if (language == Lang.AR) Lang.EN else Lang.AR) }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(if (language == Lang.AR) "EN" else "ع", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
                IconButton(onClick = onOpenSettings) { Icon(Icons.Filled.Settings, contentDescription = "Settings") }
            }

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

            // 2 x 2 numbers.
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                StatCard("Online now", online.toString(), tr("of %s total", total), Ui.Good, Modifier.weight(1f), onOpenClients)
                StatCard("Offline", offline.toString(), if (disabled > 0) tr("%s disabled", disabled) else tr("not connected"), Ui.Bad, Modifier.weight(1f), onOpenClients)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                StatCard("Unpaid", unpaid.size.toString(), tr("%s due soon", dueSoon), Ui.Warn, Modifier.weight(1f), onOpenClients)
                StatCard("Collected", "$" + String.format(Locale.US, "%,.0f", collected), tr("of $%s", String.format(Locale.US, "%,.0f", expected)), Ui.Primary, Modifier.weight(1f), onOpenClients)
            }

            // Today's sales, and a way into the hotspot.
            run {
                val todayKey = today.toString()
                val todays = salesList.filter { it.date == todayKey }
                val hs = todays.filter { it.kind == com.ispmanager.app.data.SaleEntry.HOTSPOT }
                val bb = todays.filter { it.kind != com.ispmanager.app.data.SaleEntry.HOTSPOT }
                val unit = remember { vm.hotspotUnit() }
                fun f(d: Double) = com.ispmanager.app.data.CommentCodec.fmtFee(d)
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenSales)) {
                        Column(Modifier.weight(1f)) {
                            Text("Today's sales", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            Text(tr("Hotspot: %s cards, %s", hs.size, f(hs.sumOf { it.amount }) + if (unit.isBlank()) "" else " $unit"), color = Ui.Muted, fontSize = 13.sp)
                            Text(tr("Broadband: %s payments, $%s", bb.size, f(bb.sumOf { it.amount })), color = Ui.Muted, fontSize = 13.sp)
                        }
                    }
                    OutlinedButton(onClick = onOpenHotspot, modifier = Modifier.fillMaxWidth()) { Text("Open Hotspot") }
                }
            }

            // Live WAN graph.
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("WAN traffic", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Text(
                            if (wan != null) tr("Port %s · last 15 minutes", wan) else tr("Looking for the WAN port..."),
                            color = Ui.Muted,
                            fontSize = 12.sp
                        )
                    }
                    val last = wanHistory.lastOrNull()
                    Column(horizontalAlignment = Alignment.End) {
                        Text("↓ " + formatBps(last?.first ?: 0L), color = Ui.Primary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        Text("↑ " + formatBps(last?.second ?: 0L), color = Ui.Orange, fontWeight = FontWeight.Bold, fontSize = 14.sp)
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
                    AttentionRow(tr("%s dishes are not replying", lonelyDishes.size), tr("The sector itself is up"), Ui.Bad) { onOpenAlerts() }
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
                            Text("↓ " + formatBps(u.down), color = Ui.Primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            Text("   ↑ " + formatBps(u.up), color = Ui.Orange, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = onAdd, modifier = Modifier.weight(1f)) { Text("Add subscriber") }
                OutlinedButton(onClick = onOpenClients, modifier = Modifier.weight(1f)) { Text("Bulk change") }
            }
        }
    }
}

@Composable
private fun StatCard(label: String, value: String, sub: String, color: Color, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        color = Ui.Card,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier.border(1.dp, Ui.Line, RoundedCornerShape(16.dp)).clickable(onClick = onClick)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, color = Ui.Muted, fontSize = 12.sp)
            Text(value, color = color, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text(sub, color = Ui.Muted, fontSize = 12.sp)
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
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = Ui.Muted, fontSize = 12.sp)
            Text("$percent%", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (percent >= warnAt) Ui.Bad else Color.Unspecified)
        }
        Box(Modifier.fillMaxWidth().height(6.dp).background(Ui.Track, RoundedCornerShape(3.dp))) {
            Box(Modifier.fillMaxWidth(shown / 100f).height(6.dp).background(color, RoundedCornerShape(3.dp)))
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
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(Modifier.height(36.dp).background(color, RoundedCornerShape(2.dp)).padding(horizontal = 2.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(sub, color = Ui.Muted, fontSize = 12.sp)
        }
    }
}
