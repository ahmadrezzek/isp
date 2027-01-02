package com.ispmanager.app.ui

import com.ispmanager.app.data.display

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import com.ispmanager.app.data.tr
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.PayKind
import com.ispmanager.app.data.Subscriber
import com.ispmanager.app.data.payStatus
import com.ispmanager.app.data.dues
import com.ispmanager.app.data.balanceText
import java.time.LocalDate

private enum class Filter(val label: String) {
    All("All"), Online("Online"), Offline("Offline"), Unpaid("Unpaid"), Past("Past balances"), Disabled("Disabled")
}

fun payColors(kind: PayKind): Pair<Color, Color> = when (kind) {
    PayKind.PAID -> Ui.Good to Ui.GoodBg
    PayKind.SOON -> Ui.Warn to Ui.WarnBg
    PayKind.UNPAID -> Ui.Bad to Ui.BadBg
}

@Composable
fun SubscribersScreen(vm: AppViewModel, onOpen: (String) -> Unit, onAdd: () -> Unit, embedded: Boolean = false) {
    val fx by vm.exchange.collectAsStateWithLifecycle()
    val subs by vm.subscribers.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val readIssue by vm.subscriberReadIssue.collectAsStateWithLifecycle()
    val conn = vm.activeConn()
    val today = billingToday()
    val arrears = remember(subs,today) {
        subs.associate { it.id to it.dues(today).past }.filterValues { it.isNotEmpty() }
    }

    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val sectors by vm.sectors.collectAsStateWithLifecycle()

    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(Filter.All) }
    var selecting by remember(conn?.id) { mutableStateOf(false) }
    var selected by remember(conn?.id) { mutableStateOf(setOf<String>()) }
    var dialog by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }

    // Use the same active, readable accounts as the dashboard for this filter.
    fun unpaid(s: Subscriber) = !s.disabled && !s.historyMissing && payStatus(s.info, today).kind == PayKind.UNPAID

    fun matches(s: Subscriber): Boolean {
        val q = query.trim().lowercase()
        val textOk = q.isEmpty() ||
            s.label.lowercase().contains(q) ||
            s.username.lowercase().contains(q) ||
            s.info.phone.contains(q) ||
            s.info.dishIp.contains(q) ||
            s.address.contains(q)
        if (!textOk) return false
        return when (filter) {
            Filter.All -> true
            Filter.Online -> s.online
            Filter.Offline -> !s.online && !s.disabled
            Filter.Unpaid -> unpaid(s)
            Filter.Past -> s.id in arrears
            Filter.Disabled -> s.disabled
        }
    }

    fun count(f: Filter): Int = when (f) {
        Filter.All -> subs.size
        Filter.Online -> subs.count { it.online }
        Filter.Offline -> subs.count { !it.online && !it.disabled }
        Filter.Unpaid -> subs.count { unpaid(it) }
        Filter.Past -> arrears.size
        Filter.Disabled -> subs.count { it.disabled }
    }

    val shown = subs.filter { matches(it) }
    val chosen = subs.filter { it.id in selected }
    val batch by vm.archiveBatch.collectAsStateWithLifecycle()
    batch?.let { ArchiveBatchDialog(vm, it) }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            val barTitle = if (selecting) tr("%s selected", selected.size) else tr("Clients")
            val barActions: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
                if (selecting) {
                    TextButton(onClick = { selected = subs.filter { matches(it) }.map { it.id }.toSet() }) { Text("All") }
                } else {
                    if (conn != null) {
                        val filtered = query.isNotBlank() || filter != Filter.All
                        TextButton(enabled = !loading && shown.isNotEmpty(), onClick = {
                            vm.prepareArchiveBatch(if (filtered) shown else null)
                        }) {
                            Text(if (filtered) phrase("ترحيل الظاهرين", "Archive results")
                                else phrase("ترحيل الجميع", "Archive all"))
                        }
                    }
                    IconButton(onClick = { vm.refresh() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = com.ispmanager.app.data.translate(LocalLang.current, "Refresh"))
                    }
                }
                TextButton(onClick = {
                    selecting = !selecting
                    selected = emptySet()
                }) { Text(if (selecting) "Done" else "Select") }
            }
            if (embedded) {
                // Inside the Broadband section the section title and tabs are already above: only the actions stay.
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(if (selecting) barTitle else "", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).padding(start = 8.dp))
                    barActions()
                }
            } else {
                Bar(title = barTitle, actions = barActions)
            }
            if (selecting && chosen.isNotEmpty()) {
                TextButton(enabled = !loading, modifier = Modifier.fillMaxWidth(),
                    onClick = { vm.prepareArchiveBatch(chosen) }) {
                    Text(phrase("ترحيل دفعات المحددين (${chosen.size})", "Archive selected histories (${chosen.size})"))
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            readIssue?.let { issue ->
                Text(
                    if (issue == SubscriberReadIssue.Network)
                        phrase("تعذّر تحديث المشتركين. سنعيد المحاولة تلقائيًا.", "Subscriber update failed. Retrying automatically.")
                    else phrase("تعذّر تحديث المشتركين. تحقق من الاتصال والصلاحيات ثم حدّث القائمة.",
                        "Subscriber update failed. Check access and refresh the list."),
                    color = Ui.Warn, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                )
            }

            if (conn == null) {
                Text(
                    "No router yet. Open Settings and add one.",
                    color = Ui.Muted,
                    modifier = Modifier.padding(20.dp)
                )
                return@Column
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Search name, phone or IP") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            )
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(Filter.entries.toList()) { f ->
                    FilterChip(
                        selected = filter == f,
                        onClick = { filter = f },
                        label = { Text((if(f==Filter.Past) phrase("متأخرات سابقة","Past balances") else tr(f.label)) + " " + count(f)) }
                    )
                }
            }
            LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = if (selecting) 96.dp else 88.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(shown, key = { it.id }) { s ->
                    SubscriberRow(s, fx, arrears[s.id]?.balanceText(fx,phrase("سعر غير محدد","No price")), selecting = selecting, checked = s.id in selected) {
                        if (selecting) {
                            selected = if (s.id in selected) selected - s.id else selected + s.id
                        } else {
                            onOpen(s.id)
                        }
                    }
                }
                if (shown.isEmpty() && !loading) {
                    item {
                        Text(
                            if (subs.isEmpty()) "No subscribers loaded." else "No subscriber matches.",
                            color = Ui.Muted,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }
            }
        }
        if (conn != null && !selecting) {
            FloatingActionButton(
                onClick = onAdd,
                containerColor = Ui.Primary,
                contentColor = Color.White,
                modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp)
            ) {
                Icon(Icons.Filled.Add, contentDescription = com.ispmanager.app.data.translate(LocalLang.current, "Add subscriber"))
            }
        }

        if (selecting && selected.isNotEmpty()) {
            Surface(
                color = Ui.Card,
                shadowElevation = 8.dp,
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            ) {
                Row(Modifier.padding(8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    TextButton(onClick = { dialog = "speed" }) { Text("Speed") }
                    TextButton(onClick = { dialog = "pay" }) { Text("Payment") }
                    TextButton(onClick = { dialog = "sector" }) { Text("Sector") }
                    TextButton(onClick = { dialog = "status" }) { Text("Status") }
                }
            }
        }

        val finish = {
            selected = emptySet()
            selecting = false
        }
        pending?.let { (what, act) ->
            ConfirmDialog(
                title = tr("Apply to %s subscribers?", chosen.size),
                text = what + "\n" + tr("You can undo this right after."),
                confirm = tr("Apply"),
                onConfirm = act,
                onDismiss = { pending = null }
            )
        }
        when (dialog) {
            "speed" -> ChoiceDialog(
                title = tr("Change speed of %s subscribers", chosen.size),
                options = profiles,
                optionLabel = { p -> if (p.rateLimit.isBlank()) p.name else "${p.name}  (${p.rateLimit})" },
                onPick = { p -> pending = tr("Set speed %s", p.name) to { vm.bulkProfile(chosen, p.name, finish) } },
                onDismiss = { dialog = null }
            )
            "pay" -> ChoiceDialog(
                title = tr("Payment for %s subscribers", chosen.size),
                options = listOf(phrase("سداد متبقي الشهر الحالي بعملة الاشتراك","Settle current month in the subscription currency") to true, tr("Mark this month as unpaid") to false),
                optionLabel = { it.first },
                onPick = { o -> pending = o.first to { vm.bulkPaid(chosen, today.year, today.monthValue, o.second, finish) } },
                onDismiss = { dialog = null }
            )
            "sector" -> ChoiceDialog(
                title = tr("Move %s subscribers to a sector", chosen.size),
                options = sectors,
                optionLabel = { sc -> sectorTitle(sc.num, sc.name) },
                onPick = { sc -> pending = tr("Move to Sector %s", sc.num) to { vm.bulkSector(chosen, sc.num, finish) } },
                onDismiss = { dialog = null }
            )
            "status" -> ChoiceDialog(
                title = tr("Account status of %s subscribers", chosen.size),
                options = listOf("Disable accounts" to true, "Enable accounts" to false),
                optionLabel = { it.first },
                onPick = { o -> pending = o.first to { vm.bulkDisable(chosen, o.second, finish) } },
                onDismiss = { dialog = null }
            )
        }
    }
}

@Composable
private fun SubscriberRow(s: Subscriber, fx: com.ispmanager.app.data.Exchange?, past: String?, selecting: Boolean = false, checked: Boolean = false, onClick: () -> Unit) {
    val pay = payStatus(s.info)
    val (payFg, payBg) = payColors(pay.kind)
    val (statusText, statusColor) = when {
        s.disabled -> tr("Disabled") to Ui.Off
        s.online -> tr("Online") to Ui.Good
        else -> tr("Offline") to Ui.Bad
    }
    Surface(
        color = Ui.Card,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, Ui.Line, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (selecting) Checkbox(checked = checked, onCheckedChange = null)
            Avatar(s.label, statusColor)
            Column(Modifier.weight(1f)) {
                Text(s.label, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1)
                Text(
                    tr("Account") + ": " + s.username,
                    color = Ui.Muted, fontSize = 12.sp, maxLines = 1
                )
                val pr = s.info.net?.let { "  ·  " + fx.display(it,s.info.currency) }.orEmpty()
                Text(s.profile + pr, color = Ui.Primary, fontSize = 12.sp, maxLines = 2)
                if(s.historyMissing) Text(phrase("الدفعات غير متاحة","Payments unavailable"),color=Ui.Warn,fontSize=12.sp)
                if(past!=null) Text(phrase("متأخرات","Past due")+" · "+past,color=Ui.Warn,fontSize=12.sp)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                StatusDot(statusText, statusColor)
                if(!s.historyMissing) Pill(if(past!=null && pay.kind==PayKind.PAID) phrase("الشهر مدفوع","Month paid") else pay.label, payFg, payBg)
            }
        }
    }
}
