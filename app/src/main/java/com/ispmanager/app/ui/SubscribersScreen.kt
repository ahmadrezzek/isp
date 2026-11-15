package com.ispmanager.app.ui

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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import java.time.LocalDate

private enum class Filter(val label: String) {
    All("All"), Online("Online"), Offline("Offline"), Unpaid("Unpaid"), Disabled("Disabled")
}

fun payColors(kind: PayKind): Pair<Color, Color> = when (kind) {
    PayKind.PAID -> Ui.Good to Ui.GoodBg
    PayKind.SOON -> Ui.Warn to Ui.WarnBg
    PayKind.UNPAID -> Ui.Bad to Ui.BadBg
}

@Composable
fun SubscribersScreen(vm: AppViewModel, onOpen: (String) -> Unit, onAdd: () -> Unit) {
    val subs by vm.subscribers.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val conn = vm.activeConn()

    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val sectors by vm.sectors.collectAsStateWithLifecycle()

    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(Filter.All) }
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var dialog by remember { mutableStateOf<String?>(null) }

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
            Filter.Unpaid -> payStatus(s.info).kind == PayKind.UNPAID
            Filter.Disabled -> s.disabled
        }
    }

    fun count(f: Filter): Int = when (f) {
        Filter.All -> subs.size
        Filter.Online -> subs.count { it.online }
        Filter.Offline -> subs.count { !it.online && !it.disabled }
        Filter.Unpaid -> subs.count { payStatus(it.info).kind == PayKind.UNPAID }
        Filter.Disabled -> subs.count { it.disabled }
    }

    val shown = subs.filter { matches(it) }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Bar(
                title = if (selecting) "${selected.size} selected" else "Clients",
                actions = {
                    if (selecting) {
                        TextButton(onClick = { selected = subs.filter { matches(it) }.map { it.id }.toSet() }) { Text("All") }
                    } else {
                        IconButton(onClick = { vm.refresh() }) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
                        }
                    }
                    TextButton(onClick = {
                        selecting = !selecting
                        selected = emptySet()
                    }) { Text(if (selecting) "Done" else "Select") }
                }
            )
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())

            if (conn == null) {
                Text(
                    "No router yet. Open the Router tab and add one.",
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
                        label = { Text("${f.label} ${count(f)}") }
                    )
                }
            }
            LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = if (selecting) 96.dp else 88.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(shown, key = { it.id }) { s ->
                    SubscriberRow(s, selecting = selecting, checked = s.id in selected) {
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
                Icon(Icons.Filled.Add, contentDescription = "Add subscriber")
            }
        }

        if (selecting && selected.isNotEmpty()) {
            Surface(
                color = Color.White,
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

        val chosen = subs.filter { it.id in selected }
        val finish = {
            selected = emptySet()
            selecting = false
        }
        val today = LocalDate.now()
        when (dialog) {
            "speed" -> ChoiceDialog(
                title = "Change speed of ${chosen.size} subscribers",
                options = profiles,
                optionLabel = { p -> if (p.rateLimit.isBlank()) p.name else "${p.name}  (${p.rateLimit})" },
                onPick = { vm.bulkProfile(chosen, it.name, finish) },
                onDismiss = { dialog = null }
            )
            "pay" -> ChoiceDialog(
                title = "Payment for ${chosen.size} subscribers",
                options = listOf("Mark this month as paid" to true, "Mark this month as unpaid" to false),
                optionLabel = { it.first },
                onPick = { vm.bulkPaid(chosen, today.year, today.monthValue, it.second, finish) },
                onDismiss = { dialog = null }
            )
            "sector" -> ChoiceDialog(
                title = "Move ${chosen.size} subscribers to a sector",
                options = sectors,
                optionLabel = { sc -> "Sector ${sc.num}" + if (sc.name.isNotBlank() && sc.name != "-") " · ${sc.name}" else "" },
                onPick = { vm.bulkSector(chosen, it.num, finish) },
                onDismiss = { dialog = null }
            )
            "status" -> ChoiceDialog(
                title = "Account status of ${chosen.size} subscribers",
                options = listOf("Disable accounts" to true, "Enable accounts" to false),
                optionLabel = { it.first },
                onPick = { vm.bulkDisable(chosen, it.second, finish) },
                onDismiss = { dialog = null }
            )
        }
    }
}

@Composable
private fun SubscriberRow(s: Subscriber, selecting: Boolean = false, checked: Boolean = false, onClick: () -> Unit) {
    val pay = payStatus(s.info)
    val (payFg, payBg) = payColors(pay.kind)
    val (statusText, statusColor) = when {
        s.disabled -> "Disabled" to Ui.Off
        s.online -> "Online" to Ui.Good
        else -> "Offline" to Ui.Bad
    }
    Surface(
        color = Color.White,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, Ui.Line, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (selecting) Checkbox(checked = checked, onCheckedChange = null)
            Column(Modifier.weight(1f)) {
                Text(s.label, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                val meta = listOf(s.profile, s.address.ifBlank { s.info.dishIp })
                    .filter { it.isNotBlank() }.joinToString(" · ")
                Text(meta, color = Ui.Muted, fontSize = 12.sp)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                StatusDot(statusText, statusColor)
                Pill(pay.label, payFg, payBg)
            }
        }
    }
}
