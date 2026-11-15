package com.ispmanager.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.CommentCodec
import com.ispmanager.app.data.payStatus
import java.time.LocalDate

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

@Composable
fun DetailScreen(vm: AppViewModel, id: String, onBack: () -> Unit, onEdit: () -> Unit) {
    val subs by vm.subscribers.collectAsStateWithLifecycle()
    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val s = subs.firstOrNull { it.id == id }

    var confirmDelete by remember { mutableStateOf(false) }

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
        val today = LocalDate.now()
        val pay = payStatus(s.info)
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
                        listOf(s.info.phone, s.info.day?.let { "pays on day $it" }.orEmpty())
                            .filter { it.isNotBlank() }.joinToString(" · "),
                        color = Ui.Muted,
                        fontSize = 13.sp
                    )
                }
                StatusDot(statusText, statusColor)
            }

            SectionCard("Account") {
                KeyValue("Username", s.username)
                KeyValue("Address", s.address)
                KeyValue("Uptime", s.uptime)
                KeyValue("Sector", s.info.sector?.toString() ?: "")
                KeyValue("Dish IP", s.info.dishIp)
            }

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

            SectionCard("Payments ${today.year}") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        s.info.fee?.let { "$${CommentCodec.fmtFee(it)} per month" } ?: "No monthly fee set",
                        color = Ui.Muted,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                    androidx.compose.material3.Surface(color = payBg, shape = RoundedCornerShape(50)) {
                        Text(
                            pay.label,
                            color = payFg,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
                for (rowStart in 0 until 12 step 6) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        for (m in rowStart + 1..rowStart + 6) {
                            val paid = s.info.isPaid(today.year, m)
                            val (fg, bg) = when (paid) {
                                true -> Ui.Good to Ui.GoodBg
                                false -> Ui.Warn to Ui.WarnBg
                                null -> Ui.Off to Ui.OffBg
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .background(bg, RoundedCornerShape(10.dp))
                                    .clickable { vm.setPaid(s, today.year, m, paid != true) }
                                    .padding(vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(MONTHS[m - 1], color = fg, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                Text(
                                    when (paid) { true -> "paid"; false -> "unpaid"; null -> "-" },
                                    color = fg,
                                    fontSize = 11.sp,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                }
                Text("Tap a month to switch it between paid and unpaid.", color = Ui.Muted, fontSize = 12.sp)
            }

            SectionCard("Stored in the router comment") {
                Text(
                    s.rawComment.ifBlank { "(empty)" },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { vm.setPaid(s, today.year, today.monthValue, true) },
                    modifier = Modifier.weight(1.4f)
                ) { Text("Mark ${MONTHS[today.monthValue - 1]} as paid") }
                OutlinedButton(
                    onClick = { vm.setDisabled(s, !s.disabled) },
                    modifier = Modifier.weight(1f)
                ) { Text(if (s.disabled) "Enable" else "Disable") }
            }
            OutlinedButton(
                onClick = { confirmDelete = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Ui.Bad),
                modifier = Modifier.fillMaxWidth()
            ) { Text("Delete subscriber") }
        }

        if (confirmDelete) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { Text("Delete ${s.label}?") },
                text = { Text("The PPP secret is removed from the router. This cannot be undone.") },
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
