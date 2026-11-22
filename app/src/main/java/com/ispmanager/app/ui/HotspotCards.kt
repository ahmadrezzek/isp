package com.ispmanager.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.gestures.detectDragGestures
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
    var printing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.loadCards() }

    if (printing) {
        CardPrint(vm, cards, onDone = { printing = false })
        return
    }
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
                OutlinedButton(onClick = { printing = true }, enabled = cards.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("Cards PDF (A4)") }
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

@Composable
private fun CardPrint(vm: AppViewModel, cards: List<HotspotCard>, onDone: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val network by vm.networkName.collectAsStateWithLifecycle()
    val batches = cards.map { it.batch }.distinct().sortedDescending()
    var batch by remember { mutableStateOf<String?>(batches.firstOrNull()) }
    var onlyNew by remember { mutableStateOf(true) }
    var w by remember { mutableStateOf("85") }
    var h by remember { mutableStateOf("50") }
    var margin by remember { mutableStateOf("8") }
    var gap by remember { mutableStateOf("2") }
    var design by remember { mutableStateOf(1) }
    var price by remember { mutableStateOf(true) }
    var validity by remember { mutableStateOf(true) }
    var profile by remember { mutableStateOf(false) }
    val store = remember { com.ispmanager.app.data.CardTemplate(context) }
    var templateBmp by remember { mutableStateOf(store.bitmap()) }
    var fields by remember { mutableStateOf(store.fields()) }
    var selected by remember { mutableStateOf("user") }
    LaunchedEffect(design, templateBmp) { if (design == 3 && templateBmp == null) design = 3 }

    val spec = com.ispmanager.app.data.SheetSpec(
        widthMm = (w.toFloatOrNull() ?: 85f).coerceIn(30f, 200f), heightMm = (h.toFloatOrNull() ?: 50f).coerceIn(20f, 280f),
        marginMm = (margin.toFloatOrNull() ?: 8f).coerceIn(0f, 30f), gapMm = (gap.toFloatOrNull() ?: 2f).coerceIn(0f, 20f),
        design = design, showPrice = price, showValidity = validity, showProfile = profile,
        template = templateBmp, fields = fields
    )
    val chosen = cards.filter { (batch == null || it.batch == batch) && (!onlyNew || it.state == CardState.NEW) }.sortedBy { it.name }
    val faces = chosen.map { com.ispmanager.app.data.CardFace(network.ifBlank { "Wi-Fi" }, it.name, it.password, it.validity, it.price, it.profile) }
    val per = com.ispmanager.app.data.CardSheet.perPage(spec)
    val pages = com.ispmanager.app.data.CardSheet.pages(faces.size, spec)

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionCard("Which cards") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                FilterPill(tr("All batches"), batch == null) { batch = null }
                batches.forEach { b -> FilterPill(b.ifBlank { "-" }, batch == b) { batch = b } }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterPill(tr("New only"), onlyNew) { onlyNew = true }
                FilterPill(tr("All states"), !onlyNew) { onlyNew = false }
            }
            Text(tr("%s cards selected", chosen.size), color = Ui.Muted, fontSize = 13.sp)
        }
        SectionCard("Card size (mm)") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                FilterPill("85 x 50", w == "85" && h == "50") { w = "85"; h = "50" }
                FilterPill("70 x 40", w == "70" && h == "40") { w = "70"; h = "40" }
                FilterPill("55 x 35", w == "55" && h == "35") { w = "55"; h = "35" }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { SizeField(w, { w = it }, "Width") }
                Box(Modifier.weight(1f)) { SizeField(h, { h = it }, "Height") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { SizeField(margin, { margin = it }, "Page margin") }
                Box(Modifier.weight(1f)) { SizeField(gap, { gap = it }, "Gap between cards") }
            }
            Text(
                if (per == 0) tr("The card is bigger than the page.") else tr("%s cards per page, %s pages", per, pages),
                color = if (per == 0) Ui.Bad else Ui.Muted, fontSize = 13.sp
            )
        }
        SectionCard("Design") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                FilterPill(tr("Header"), design == 1) { design = 1 }
                FilterPill(tr("Plain"), design == 0) { design = 0 }
                FilterPill(tr("Compact"), design == 2) { design = 2 }
                FilterPill(tr("My template"), design == 3) { design = 3 }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                FilterPill(tr("Price"), price) { price = !price }
                FilterPill(tr("Valid for"), validity) { validity = !validity }
                FilterPill(tr("Package"), profile) { profile = !profile }
            }
        }
        if (design == 3) TemplateEditor(
            vm, store, templateBmp, fields, selected, spec, faces.firstOrNull() ?: com.ispmanager.app.data.CardFace(network.ifBlank { "Wi-Fi" }, "123456", "123456", "1d", "5", ""),
            onSelect = { selected = it },
            onFields = { fields = it; store.saveFields(it) },
            onTemplate = { templateBmp = it },
            onShape = { ratio -> h = com.ispmanager.app.data.CommentCodec.fmtFee(((w.toFloatOrNull() ?: 85f) * ratio).toDouble().let { Math.round(it * 10) / 10.0 }) }
        )
        SectionCard("Preview") {
            if (faces.isEmpty() || per == 0) {
                Text("Nothing to show.", color = Ui.Muted)
            } else {
                val shown = minOf(pages, 6)
                for (p in 0 until shown) {
                    val bmp = remember(faces, spec, p) { com.ispmanager.app.data.CardSheet.previewPage(faces, p, spec) }
                    androidx.compose.foundation.Image(
                        bitmap = bmp.asImageBitmap(), contentDescription = null,
                        modifier = Modifier.fillMaxWidth().aspectRatio(210f / 297f).border(1.dp, Ui.Muted)
                    )
                    Text(tr("Page %s of %s", p + 1, pages), color = Ui.Muted, fontSize = 12.sp)
                }
                if (pages > shown) Text(tr("Only the first %s pages are previewed. The PDF has all of them.", shown), color = Ui.Muted, fontSize = 12.sp)
            }
        }
        Button(
            onClick = { try { shareCardsPdf(context, faces, spec) } catch (e: Exception) { vm.message.value = e.message ?: tr("Request failed") } },
            enabled = faces.isNotEmpty() && per > 0, modifier = Modifier.fillMaxWidth()
        ) { Text("Make PDF and share") }
        OutlinedButton(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Back") }
    }
}

@Composable
private fun SizeField(value: String, onChange: (String) -> Unit, label: String) {
    OutlinedTextField(
        value = value, onValueChange = { onChange(normalizeDigits(it).filter { c -> c.isDigit() || c == '.' }.take(5)) },
        label = { Text(label) }, singleLine = true, textStyle = numberStyle(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth()
    )
}

private fun mainActivityOf(context: android.content.Context): com.ispmanager.app.MainActivity? {
    var c = context
    while (c is android.content.ContextWrapper && c !is com.ispmanager.app.MainActivity) c = c.baseContext
    return c as? com.ispmanager.app.MainActivity
}

@Composable
private fun TemplateEditor(
    vm: AppViewModel,
    store: com.ispmanager.app.data.CardTemplate,
    template: android.graphics.Bitmap?,
    fields: List<com.ispmanager.app.data.FieldPos>,
    selected: String,
    spec: com.ispmanager.app.data.SheetSpec,
    sample: com.ispmanager.app.data.CardFace,
    onSelect: (String) -> Unit,
    onFields: (List<com.ispmanager.app.data.FieldPos>) -> Unit,
    onTemplate: (android.graphics.Bitmap?) -> Unit,
    onShape: (Float) -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var boxW by remember { mutableStateOf(1) }
    var boxH by remember { mutableStateOf(1) }
    val cur = fields.first { it.key == selected }
    fun update(f: (com.ispmanager.app.data.FieldPos) -> com.ispmanager.app.data.FieldPos) = onFields(fields.map { if (it.key == selected) f(it) else it })
    fun label(k: String) = when (k) { "user" -> tr("User"); "pass" -> tr("Password"); "valid" -> tr("Valid for"); else -> tr("Price") }

    SectionCard("My template") {
        Text("Pick a picture of your card from the phone, then drag the values to their places on it.", color = Ui.Muted, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = {
                val a = mainActivityOf(context)
                if (a == null) { vm.message.value = tr("Cannot open the file picker: %s", ""); return@Button }
                try {
                    a.pickFile("image/*") { uri ->
                        if (uri != null) try { store.saveFrom(uri); onTemplate(store.bitmap()) } catch (e: Exception) { vm.message.value = tr("Cannot read that file: %s", e.message ?: "") }
                    }
                } catch (e: Exception) { vm.message.value = tr("Cannot open the file picker: %s", e.message ?: "") }
            }, modifier = Modifier.weight(1f)) { Text(if (template == null) "Choose a picture" else "Change the picture") }
            if (template != null) OutlinedButton(onClick = { store.remove(); onTemplate(null) }, modifier = Modifier.weight(1f)) { Text("Remove") }
        }
        if (template == null) {
            Text("No picture yet. Until you choose one, the card is drawn plain.", color = Ui.Warn, fontSize = 12.sp)
        } else {
            OutlinedButton(onClick = { onShape(template.height.toFloat() / template.width) }, modifier = Modifier.fillMaxWidth()) { Text("Make the card the same shape as the picture") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                com.ispmanager.app.data.FieldPos.KEYS.forEach { k -> FilterPill(label(k), selected == k) { onSelect(k) } }
            }
            val bmp = remember(sample, spec) { com.ispmanager.app.data.CardSheet.previewCard(sample, spec.copy(design = 3), 900) }
            androidx.compose.foundation.Image(
                bitmap = bmp.asImageBitmap(), contentDescription = null,
                modifier = Modifier.fillMaxWidth().aspectRatio(bmp.width.toFloat() / bmp.height).border(1.dp, Ui.Muted)
                    .onSizeChanged { boxW = it.width.coerceAtLeast(1); boxH = it.height.coerceAtLeast(1) }
                    .pointerInput(selected) {
                        detectDragGestures(
                            onDragStart = { p -> update { it.copy(x = (p.x / boxW).coerceIn(0f, 1f), y = (p.y / boxH).coerceIn(0f, 1f)) } },
                            onDrag = { change, _ -> change.consume(); update { it.copy(x = (change.position.x / boxW).coerceIn(0f, 1f), y = (change.position.y / boxH).coerceIn(0f, 1f)) } }
                        )
                    }
            )
            Text(tr("Touch the picture to place: %s", label(selected)), color = Ui.Muted, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { update { it.copy(size = (it.size - 0.01f).coerceAtLeast(0.03f)) } }) { Text("A-") }
                OutlinedButton(onClick = { update { it.copy(size = (it.size + 0.01f).coerceAtMost(0.4f)) } }) { Text("A+") }
                FilterPill(tr("White text"), cur.white) { update { it.copy(white = !it.white) } }
                FilterPill(tr("Show"), cur.show) { update { it.copy(show = !it.show) } }
            }
        }
    }
}
