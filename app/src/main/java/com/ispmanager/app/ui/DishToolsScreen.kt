package com.ispmanager.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.DishSsh
import com.ispmanager.app.data.Subscriber
import com.ispmanager.app.data.tr

/**
 * Bulk tools for the selected receivers.
 * Step 0: ask for the login. Step 1: check it on every dish. Step 2: change settings.
 */
@Composable
fun DishToolsScreen(vm: AppViewModel, onBack: () -> Unit, onOpenSector: (String) -> Unit) {
    val subs by vm.subscribers.collectAsStateWithLifecycle()
    val sectors by vm.sectors.collectAsStateWithLifecycle()
    val sel by vm.dishSel.collectAsStateWithLifecycle()
    val runs by vm.dishRuns.collectAsStateWithLifecycle()
    val busy by vm.dishBusy.collectAsStateWithLifecycle()
    val route by vm.routeState.collectAsStateWithLifecycle()
    val outside by vm.outside.collectAsStateWithLifecycle()
    val local = route == "Local network" && !outside
    var approve by remember { mutableStateOf(false) }
    var step by remember { mutableStateOf(0) }
    var user by remember { mutableStateOf("ubnt") }
    var pass by remember { mutableStateOf("") }

    // The login lives only in memory and is forgotten when this screen closes.
    DisposableEffect(Unit) { onDispose { vm.clearDishSession() } }

    val chosen = subs.filter { it.username in sel }.sortedBy { it.label.lowercase() }
    // Fixed when the user continues, so later results do not make radios disappear from the list.
    var okKeys by remember { mutableStateOf<List<String>>(emptyList()) }
    var apKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    val verified = chosen.filter { it.username in okKeys }

    Column(Modifier.fillMaxSize()) {
        Bar("Receiver tools", onBack = onBack, subtitle = tr("%s receivers", chosen.size))
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (!local) {
                Text(tr("Connect to the selected router's local network to control receivers."), color = Ui.Warn)
            }
            if (local || step != 0) when (step) {
                0 -> {
                    SectionCard("Radio login") {
                        Text(tr("Enter the receiver login. The first SSH key is saved automatically on the local network. Your password is not saved."), color = Ui.Muted, fontSize = 12.sp)
                        OutlinedTextField(user, { user = it }, singleLine = true, label = { Text("Username") }, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(
                            pass, { pass = it }, singleLine = true, label = { Text("Password") },
                            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            enabled = !busy && user.isNotBlank() && pass.isNotEmpty() && chosen.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { vm.verifyDishes(chosen.map { it.username }, user, pass); step = 1 }
                        ) { Text(tr("Check the login on %s receivers", chosen.size)) }
                    }
                }
                1 -> {
                    val ok = chosen.count { runs[it.username]?.state == 2 }
                    val bad = chosen.count { runs[it.username]?.state == 3 }
                    SectionCard("Login check") {
                        Text(tr("%s verified · %s failed · %s left", ok, bad, chosen.size - ok - bad), fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                enabled = local && !busy && bad > 0, modifier = Modifier.weight(1f),
                                onClick = { vm.verifyDishes(chosen.filter { runs[it.username]?.state == 3 }.map { it.username }, user, pass) }
                            ) { Text("Retry failed") }
                            Button(enabled = local && !busy && ok > 0, modifier = Modifier.weight(1f), onClick = {
                                okKeys = chosen.filter { runs[it.username]?.state == 2 }.map { it.username }
                                apKeys = chosen.filter { runs[it.username]?.station == false }.map { it.username }.toSet()
                                if(vm.passwordsOnly)approve=true else step = 2
                            }) {
                                Text(tr("Continue with %s", ok))
                            }
                        }
                    }
                    if(approve)ConfirmDialog("تغيير كلمة مرور UBNT","تم التحقق من "+okKeys.size+" أجهزة. هل توافق على متابعة تعديل كلمة المرور فقط؟","متابعة",true,{approve=false;step=2},{approve=false})
                    if(!vm.passwordsOnly)OutlinedButton(
                        enabled = local && !busy && ok > 0, modifier = Modifier.fillMaxWidth(),
                        onClick = { vm.inspectDishes(chosen.filter { runs[it.username]?.state == 2 }.map { it.username }.take(3)) }
                    ) { Text("Inspect the configuration (first 3, read only)") }
                    chosen.forEach { RunRow(it.label, it.info.dishIp, runs[it.username]) }
                }
                else -> SettingsStep(vm, verified, apKeys, sectors, runs, busy || !local, onOpenSector)
            }
        }
    }
}

@Composable
internal fun RunRow(title: String, sub: String, r: AppViewModel.DishRun?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            when (r?.state) { 2 -> "✓"; 3 -> "✗"; 1 -> "…"; else -> "·" },
            color = when (r?.state) { 2 -> Ui.Good; 3 -> Ui.Bad; else -> Ui.Muted },
            fontWeight = FontWeight.Bold, fontSize = 18.sp, modifier = Modifier.padding(end = 10.dp)
        )
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1)
            val detail = when {
                r == null -> sub
                r.state == 3 -> r.message
                r.state == 2 -> listOfNotNull(
                    sub.ifBlank { null }, r.ssid.ifBlank { null }?.let { "SSID: $it" }, r.firmware.ifBlank { null },
                    r.message.ifBlank { null }, if (!r.station) tr("This is an access point, not a receiver.") else null
                ).joinToString(" · ")
                else -> r.message.ifBlank { sub }
            }
            Text(detail, color = if (r?.state == 3) Ui.Bad else if (r?.station == false) Ui.Warn else Ui.Muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun SettingsStep(
    vm: AppViewModel,
    dishes: List<Subscriber>,
    accessPoints: Set<String>,
    sectors: List<com.ispmanager.app.data.Sector>,
    runs: Map<String, AppViewModel.DishRun>,
    busy: Boolean,
    onOpenSector: (String) -> Unit
) {
    var newPass by remember { mutableStateOf("") }
    var pwFirst by remember { mutableStateOf<String?>(null) } // username of the test dish once it succeeded
    var second by remember(newPass){mutableStateOf("")}
    var third by remember(newPass){mutableStateOf("")}
    val safe=DishSsh.cleanValue(newPass,6,40)
    val pwValid=safe && newPass==second && second==third
    val stations = dishes.filter { it.username !in accessPoints }

    SectionCard("Radio password (all verified)") {
        Text(
            "Changes the login password on every verified radio without restarting it, and checks that the new password works. If it does not, the old one is put back. Try one radio first.",
            color = Ui.Muted, fontSize = 12.sp
        )
        OutlinedTextField(
            newPass, { newPass = it }, enabled=pwFirst==null && !busy, visualTransformation=PasswordVisualTransformation(), singleLine = true, label = { Text("New password") },
            supportingText = { Text("6-40 characters. Not allowed: ' \" \\ | & $ `") },
            isError = newPass.isNotEmpty() && !safe, modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(second,{second=it},enabled=pwFirst==null && !busy,singleLine=true,
            label={Text("أعد كلمة المرور · ٢ من ٣")},visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
        OutlinedTextField(third,{third=it},enabled=pwFirst==null && !busy,singleLine=true,
            label={Text("تأكيد أخير · ٣ من ٣")},visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
        if(third.isNotEmpty() && !pwValid)Text("تحقق من تطابق الكلمات الثلاث وشروط كلمة المرور",color=Ui.Bad)
        val first = dishes.firstOrNull()
        if (pwFirst == null) {
            Button(
                enabled = pwValid && !busy && first != null, modifier = Modifier.fillMaxWidth(),
                onClick = { first?.let { vm.changeDishPassword(listOf(it.username), newPass); pwFirst = it.username } }
            ) { Text("Change on one radio first") }
        } else {
            val done = runs[pwFirst!!]?.state == 2
            val rest = dishes.filter { it.username != pwFirst }
            Button(
                enabled = pwValid && !busy && done && rest.isNotEmpty(), modifier = Modifier.fillMaxWidth(),
                onClick = { vm.changeDishPassword(rest.map { it.username }, newPass) }
            ) { Text(tr("Change on the other %s", rest.size)) }
            if (!done && !busy) TextButton(onClick = { pwFirst = null }) { Text("Try again") }
        }
        dishes.forEach { d -> runs[d.username]?.takeIf { it.message.isNotBlank() || it.state != 2 }?.let { RunRow(d.label, d.info.dishIp, it) } }
    }

    if(vm.passwordsOnly)return
    // One card per sector, because each sector has its own name and key.
    val groups = stations.groupBy { it.info.sector }
    groups.entries.sortedBy { it.key ?: 999 }.forEach { (num, members) ->
        WirelessGroup(vm, num, members, sectors.firstOrNull { it.num == num }, runs, busy, onOpenSector)
    }
    if (dishes.size > stations.size) {
        Text(tr("%s access points were left out of the wireless change.", dishes.size - stations.size), color = Ui.Warn, fontSize = 12.sp)
    }
}

@Composable
private fun WirelessGroup(
    vm: AppViewModel,
    num: Int?,
    members: List<Subscriber>,
    sector: com.ispmanager.app.data.Sector?,
    runs: Map<String, AppViewModel.DishRun>,
    busy: Boolean,
    onOpenSector: (String) -> Unit
) {
    val current = remember(num) { runs[members.first().username]?.ssid.orEmpty() }
    var ssid by remember(num) { mutableStateOf("") }
    var key by remember(num) { mutableStateOf("") }
    var staged by remember(num) { mutableStateOf(false) }
    val valid = DishSsh.cleanValue(ssid, 1, 32) && DishSsh.cleanValue(key, 8, 63)
    val dishKeys = members.map { it.username }
    val sectorKey = num?.let { "sector:$it" }
    val sectorBrandOk = sector?.brand.equals("ubiquiti", true) && vm.sshCreds(sector?.host.orEmpty()) != null
    val sectorStaged = sectorKey?.let { runs[it]?.state == 2 } == true

    SectionCard(if (num != null) tr("Wireless of sector %s", num) + " · " + tr("%s receivers", members.size) else tr("Wireless of receivers without a sector")) {
        if (current.isNotBlank()) Text(tr("Current name: %s", current), color = Ui.Muted, fontSize = 12.sp)
        OutlinedTextField(
            ssid, { ssid = it }, singleLine = true, label = { Text("New SSID") },
            isError = ssid.isNotEmpty() && !DishSsh.cleanValue(ssid, 1, 32), modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            key, { key = it }, singleLine = true, label = { Text("New wireless password") },
            supportingText = { Text("8-63 characters. Not allowed: ' \" \\ | & $ `") },
            isError = key.isNotEmpty() && !DishSsh.cleanValue(key, 8, 63), modifier = Modifier.fillMaxWidth()
        )
        TextButton(onClick = { key = DishSsh.generate(16) }) { Text("Generate a strong password") }

        Text("Order: 1) Apply on the receivers, 2) change the sector to the same name and key, 3) confirm. Anything not confirmed returns to its old settings by itself after 15 minutes.", color = Ui.Muted, fontSize = 12.sp)

        Button(
            enabled = valid && !busy, modifier = Modifier.fillMaxWidth(),
            onClick = { vm.stageDishWireless(dishKeys, ssid, key); staged = true }
        ) { Text(tr("1) Apply on %s receivers", members.size)) }

        if (sectorKey != null) {
            OutlinedButton(
                enabled = valid && !busy && staged && sectorBrandOk, modifier = Modifier.fillMaxWidth(),
                onClick = { vm.stageDishWireless(listOf(sectorKey), ssid, key) }
            ) { Text("2) Apply on the sector radio") }
            if (!sectorBrandOk) Text("To change the sector from here, save its SSH login on the sector page (Ubiquiti only). Otherwise change it yourself.", color = Ui.Muted, fontSize = 11.sp)
            TextButton(onClick = { onOpenSector(sector?.id.orEmpty()) }, enabled = sector != null) { Text("Open the sector") }
        }

        Button(
            enabled = valid && !busy && staged, modifier = Modifier.fillMaxWidth(),
            onClick = { vm.confirmDishWireless(dishKeys + listOfNotNull(sectorKey.takeIf { sectorStaged }), ssid) }
        ) { Text("3) Confirm and save") }

        (listOfNotNull(sectorKey?.let { it to tr("Sector radio") }) + members.map { it.username to it.label }).forEach { (k, title) ->
            runs[k]?.let { RunRow(title, "", it) }
        }
    }
}
