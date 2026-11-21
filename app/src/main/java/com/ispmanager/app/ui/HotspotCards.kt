package com.ispmanager.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.CardState
import com.ispmanager.app.data.HotspotCard
import com.ispmanager.app.data.tr
import java.time.format.DateTimeFormatter

private val shownTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** Hotspot cards: make a batch, see which are new, used or expired, clear the expired ones. */
@Composable
fun CardsTab(vm: AppViewModel) {
    val cards by vm.cards.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    var creating by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf<CardState?>(null) }
    var confirmExpired by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.loadCards() }

    if (creating) {
        CardForm(vm, onDone = { creating = false })
        return
    }

    val shown = cards.filter { filter == null || it.state == filter }
        .sortedWith(compareByDescending<HotspotCard> { it.batch }.thenBy { it.name })
    val expired = cards.filter { it.state == CardState.EXPIRED }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { creating = true }, enabled = !loading, modifier = Modifier.fillMaxWidth()) { Text("Create cards") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    FilterPill(tr("All") + " (" + cards.size + ")", filter == null) { filter = null }
                    FilterPill(tr("New") + " (" + cards.count { it.state == CardState.NEW } + ")", filter == CardState.NEW) { filter = CardState.NEW }
                    FilterPill(tr("Used") + " (" + cards.count { it.state == CardState.USED } + ")", filter == CardState.USED) { filter = CardState.USED }
                    FilterPill(tr("Expired") + " (" + expired.size + ")", filter == CardState.EXPIRED) { filter = CardState.EXPIRED }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { vm.loadCards() }, enabled = !loading, modifier = Modifier.weight(1f)) { Text("Refresh") }
                    OutlinedButton(onClick = { confirmExpired = true }, enabled = !loading && expired.isNotEmpty(), modifier = Modifier.weight(1f)) {
                        Text(tr("Delete expired") + " (" + expired.size + ")")
                    }
                }
            }
        }
        if (shown.isEmpty()) item { Text("No cards here yet.", color = Ui.Muted, modifier = Modifier.padding(8.dp)) }
        items(shown, key = { "card-" + it.id }) { c -> CardRow(c) }
    }

    if (confirmExpired) {
        ConfirmDialog(
            title = tr("Delete %s expired cards?", expired.size),
            text = tr("They are removed from the router. This cannot be undone."),
            confirm = "Delete", danger = true,
            onConfirm = { vm.deleteCards(expired); confirmExpired = false },
            onDismiss = { confirmExpired = false }
        )
    }
}

@Composable
private fun CardRow(c: HotspotCard) {
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(c.name, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
            when (c.state) {
                CardState.NEW -> Pill(tr("New"), Color.White, Ui.Primary)
                CardState.USED -> Pill(tr("Used"), Color.White, Ui.Warn)
                CardState.EXPIRED -> Pill(tr("Expired"), Color.White, Ui.Muted)
            }
        }
        if (c.password.isNotBlank() && c.password != c.name) Text(tr("Password") + ": " + c.password, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        if (c.price.isNotBlank()) Text(tr("Price") + ": $" + c.price, fontSize = 13.sp)
        Text(c.profile + if (c.validity.isNotBlank()) "  ·  " + tr("Valid for") + " " + c.validity else "", color = Ui.Muted, fontSize = 12.sp)
        if (c.firstAt.isNotBlank()) {
            val first = c.firstTime
            Text(tr("First login") + ": " + (first?.format(shownTime) ?: c.firstAt), fontSize = 13.sp)
            c.expiresAt?.let { Text(tr("Ends") + ": " + it.format(shownTime), fontSize = 13.sp) }
        }
    }
}

@Composable
private fun CardForm(vm: AppViewModel, onDone: () -> Unit) {
    val info by vm.hotspotInfo.collectAsStateWithLifecycle()
    val monitor by vm.monitorInstalled.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val progress by vm.cardProgress.collectAsStateWithLifecycle()
    val profiles = info?.profiles.orEmpty()
    var profileName by remember { mutableStateOf(profiles.firstOrNull { it.hasOurScript }?.name ?: profiles.firstOrNull()?.name.orEmpty()) }
    var pickProfile by remember { mutableStateOf(false) }
    var count by remember { mutableStateOf("50") }
    var prefix by remember { mutableStateOf("") }
    var nameLen by remember { mutableStateOf("6") }
    var nameMode by remember { mutableStateOf(0) }
    var passMode by remember { mutableStateOf(0) }
    var passLen by remember { mutableStateOf("6") }
    var passChars by remember { mutableStateOf(0) }
    var valid by remember { mutableStateOf("1") }
    var unit by remember { mutableStateOf("d") }
    var price by remember { mutableStateOf("") }
    var limitH by remember { mutableStateOf("") }
    var limitMb by remember { mutableStateOf("") }

    val chosen = profiles.firstOrNull { it.name == profileName }
    val countN = count.toIntOrNull()
    val nameN = nameLen.toIntOrNull()
    val passN = passLen.toIntOrNull()
    val validN = valid.toIntOrNull()
    val ready = chosen != null && chosen.hasOurScript && monitor == true &&
        countN in 1..500 && nameN in 3..12 && (passMode != 1 || passN in 3..12) && validN != null && validN > 0
    val problem = when {
        profiles.isEmpty() -> tr("There are no hotspot packages. Add one in the Status tab.")
        chosen != null && !chosen.hasOurScript -> tr("Install the card script on this package first (Status tab). Without it the first login is not recorded.")
        monitor != true -> tr("Install the expiry monitor first (Status tab). Without it the cards do not end.")
        else -> null
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionCard("Package") {
            OutlinedButton(onClick = { pickProfile = true }, enabled = profiles.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                Text(profileName.ifBlank { tr("Choose a package") })
            }
            problem?.let { Text(it, color = Ui.Warn, fontSize = 13.sp) }
        }
        SectionCard("How many") {
            NumField(count, { count = it }, "Number of cards", "From 1 to 500.")
        }
        SectionCard("Price") {
            OutlinedTextField(
                price, { price = normalizeDigits(it).filter { c -> c.isDigit() || c == '.' }.take(8) }, label = { Text("Price of each card (USD)") }, singleLine = true, textStyle = numberStyle(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), supportingText = { Text("Optional. Saved on every card and used in the sales figures.") }, modifier = Modifier.fillMaxWidth()
            )
        }
        SectionCard("User name") {
            OutlinedTextField(prefix, { prefix = it.filter { c -> c.code in 33..126 }.take(6) }, label = { Text("Prefix (optional)") }, singleLine = true, textStyle = numberStyle(), modifier = Modifier.fillMaxWidth())
            NumField(nameLen, { nameLen = it }, "Length of the code", "From 3 to 12 characters, not counting the prefix.")
            CharsPills(nameMode) { nameMode = it }
        }
        SectionCard("Password") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                FilterPill(tr("Same as the code"), passMode == 0) { passMode = 0 }
                FilterPill(tr("Separate"), passMode == 1) { passMode = 1 }
                FilterPill(tr("None"), passMode == 2) { passMode = 2 }
            }
            if (passMode == 1) {
                NumField(passLen, { passLen = it }, "Length of the password", "From 3 to 12 characters.")
                CharsPills(passChars) { passChars = it }
            }
        }
        SectionCard("Validity") {
            Text("Counted from the first login: a card first used at 11:00 with one day ends the next day at 11:00.", color = Ui.Muted, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { NumField(valid, { valid = it }, "Validity", null) }
                FilterPill(tr("Hours"), unit == "h") { unit = "h" }
                FilterPill(tr("Days"), unit == "d") { unit = "d" }
            }
        }
        SectionCard("Optional limits") {
            Text("Leave empty for no limit. The time limit counts only the time spent connected.", color = Ui.Muted, fontSize = 12.sp)
            NumField(limitH, { limitH = it }, "Connected hours", null)
            NumField(limitMb, { limitMb = it }, "Data (MB)", null)
        }
        progress?.let {
            LinearProgressIndicator(progress = { it.first.toFloat() / it.second }, modifier = Modifier.fillMaxWidth())
            Text(tr("Creating %s of %s", it.first, it.second), color = Ui.Muted, fontSize = 13.sp)
        }
        Button(
            onClick = {
                if (!ready) {
                    vm.message.value = problem ?: when {
                        countN == null || countN !in 1..500 -> tr("Number of cards") + ": 1 - 500"
                        nameN == null || nameN !in 3..12 -> tr("Length of the code") + ": 3 - 12"
                        passMode == 1 && passN !in 3..12 -> tr("Length of the password") + ": 3 - 12"
                        else -> tr("Validity") + ": > 0"
                    }
                    return@Button
                }
                vm.generateCards(
                    CardSpec(
                        profile = profileName, count = countN ?: 1, prefix = prefix, nameLen = nameN ?: 6, nameMode = nameMode,
                        passMode = passMode, passLen = passN ?: 6, passMode2 = passChars, price = price.toDoubleOrNull()?.let { com.ispmanager.app.data.CommentCodec.fmtFee(it) }.orEmpty(), validityValue = validN ?: 1, validityUnit = unit,
                        limitHours = limitH.toIntOrNull(), limitMb = limitMb.toIntOrNull()
                    ), onDone
                )
            },
            enabled = !loading, modifier = Modifier.fillMaxWidth()
        ) { Text("Create cards") }
        OutlinedButton(onClick = onDone, enabled = !loading, modifier = Modifier.fillMaxWidth()) { Text("Back") }
    }

    if (pickProfile) {
        ChoiceDialog(
            title = tr("Choose a package"), options = profiles,
            optionLabel = { it.name + if (it.hasOurScript) "" else "  (" + tr("no card script") + ")" },
            onPick = { profileName = it.name; pickProfile = false },
            onDismiss = { pickProfile = false }
        )
    }
}

@Composable
private fun NumField(value: String, onChange: (String) -> Unit, label: String, hint: String?) {
    OutlinedTextField(
        value = value, onValueChange = { onChange(normalizeDigits(it).filter { c -> c.isDigit() }.take(6)) },
        label = { Text(label) }, singleLine = true, textStyle = numberStyle(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        supportingText = hint?.let { { Text(it) } }, modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun CharsPills(mode: Int, onPick: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
        FilterPill(tr("Digits"), mode == 0) { onPick(0) }
        FilterPill(tr("Letters"), mode == 1) { onPick(1) }
        FilterPill(tr("Letters and digits"), mode == 2) { onPick(2) }
    }
}
