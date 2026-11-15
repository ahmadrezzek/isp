package com.ispmanager.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.CommentCodec

@Composable
internal fun Field(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    keyboard: KeyboardType = KeyboardType.Text,
    hint: String? = null
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        supportingText = hint?.let { { Text(it) } },
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
fun FormScreen(
    vm: AppViewModel,
    id: String?,
    onBack: () -> Unit,
    onSaved: () -> Unit,
    presetSector: Int? = null
) {
    val subs by vm.subscribers.collectAsStateWithLifecycle()
    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val sectors by vm.sectors.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val existing = id?.let { key -> subs.firstOrNull { it.id == key } }
    val isNew = existing == null

    var name by remember { mutableStateOf(existing?.info?.name.orEmpty()) }
    var phone by remember { mutableStateOf(existing?.info?.phone.orEmpty()) }
    var username by remember { mutableStateOf(existing?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var profile by remember { mutableStateOf(existing?.profile ?: profiles.firstOrNull()?.name.orEmpty()) }
    var sector by remember { mutableStateOf((existing?.info?.sector ?: presetSector)?.toString().orEmpty()) }
    var dish by remember { mutableStateOf(existing?.info?.dishIp.orEmpty()) }
    var day by remember { mutableStateOf(existing?.info?.day?.toString().orEmpty()) }
    var fee by remember { mutableStateOf(existing?.info?.fee?.let { CommentCodec.fmtFee(it) }.orEmpty()) }
    var paid by remember { mutableStateOf(true) }
    var enabled by remember { mutableStateOf(existing?.disabled?.not() ?: true) }
    var error by remember { mutableStateOf<String?>(null) }

    // The profiles can still be loading when the form opens; pick the first one once they arrive.
    if (profile.isBlank() && profiles.isNotEmpty()) profile = profiles.first().name

    Column(Modifier.fillMaxSize()) {
        Bar(title = if (isNew) "Add subscriber" else "Edit subscriber", onBack = onBack)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SectionCard("Subscriber") {
                Field(name, { name = it }, "Full name")
                Field(phone, { phone = it }, "Phone number", KeyboardType.Phone)
            }
            SectionCard("Internet account (PPP secret)") {
                Field(username, { username = it }, "Username", hint = "The PPPoE login of this subscriber.")
                Field(
                    password, { password = it },
                    if (isNew) "Password" else "New password (leave empty to keep)"
                )
                PickerField(
                    label = "Speed (PPP profile)",
                    value = profile,
                    options = profiles,
                    optionLabel = { p -> if (p.rateLimit.isBlank()) p.name else "${p.name}  (${p.rateLimit})" },
                    onPick = { profile = it.name }
                )
            }
            SectionCard("Sector and dish") {
                if (sectors.isEmpty()) {
                    Field(sector, { sector = it }, "Sector number", KeyboardType.Number, "Add sectors in the Sectors tab to pick them from a list.")
                } else {
                    val chosen = sectors.firstOrNull { it.num.toString() == sector.trim() }
                    PickerField(
                        label = "Connected to sector",
                        value = chosen?.let { "Sector ${it.num}" + if (it.name.isNotBlank() && it.name != "-") " · ${it.name}" else "" }
                            ?: sector.trim().let { if (it.isEmpty()) "" else "Sector $it (not defined)" },
                        options = sectors,
                        optionLabel = { sc ->
                            val used = subs.count { it.info.sector == sc.num && it.id != existing?.id }
                            val full = if (used >= sc.max) " · full" else ""
                            "Sector ${sc.num}" + (if (sc.name.isNotBlank() && sc.name != "-") " · ${sc.name}" else "") + "  ($used/${sc.max}$full)"
                        },
                        onPick = { sector = it.num.toString() }
                    )
                }
                Field(dish, { dish = it }, "Receiver dish IP", KeyboardType.Uri, "The router pings this address.")
            }
            SectionCard("Billing") {
                Field(day, { day = it }, "Payment day of the month (1 to 28)", KeyboardType.Number)
                Field(fee, { fee = it }, "Monthly fee (USD)", KeyboardType.Decimal)
                if (isNew) {
                    Text("Current month")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = paid, onClick = { paid = true })
                        Text("Paid")
                        RadioButton(selected = !paid, onClick = { paid = false }, modifier = Modifier.padding(start = 12.dp))
                        Text("Unpaid")
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Account enabled", Modifier.weight(1f), fontSize = 15.sp)
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
            }
            error?.let { Text(it, color = Ui.Bad) }
            Button(
                enabled = !loading,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    error = when {
                        username.isBlank() -> "Enter a username."
                        isNew && password.isBlank() -> "Enter a password."
                        profile.isBlank() -> "Choose a speed profile."
                        else -> null
                    }
                    if (error == null) {
                        val form = SubForm(
                            name, phone, username, password, profile,
                            sector, dish, day, fee, paid, enabled
                        )
                        if (existing == null) vm.addSubscriber(form, onSaved)
                        else vm.updateSubscriber(existing, form, onSaved)
                    }
                }
            ) { Text(if (loading) "Saving..." else "Save to router") }
        }
    }
}
