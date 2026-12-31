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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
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
import com.ispmanager.app.data.Profile

@Composable
fun SpeedsScreen(vm: AppViewModel, onBack: (() -> Unit)? = null, embedded: Boolean = false) {
    val profiles by vm.profiles.collectAsStateWithLifecycle()
    val subs by vm.subscribers.collectAsStateWithLifecycle()
    val fx by vm.exchange.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<Profile?>(null) }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            if (!embedded) Bar("Speeds", onBack = onBack)
            LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 88.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                item { PricingSettings(vm) }
                items(profiles, key = { it.id }) { p ->
                    val users = subs.count { it.profile == p.name }
                    Surface(
                        color = Ui.Card,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, Ui.Line, RoundedCornerShape(14.dp))
                            .clickable { editing = p }
                    ) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(p.name, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                                Text(
                                    tr("Rate limit: %s", p.rateLimit.ifBlank { tr("unlimited") }),
                                    color = Ui.Muted,
                                    fontSize = 12.sp
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(p.price?.let { fx.display(it,p.currency) } ?: tr("No price"), fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = if (p.price == null) Ui.Muted else Ui.Primary)
                                Text(tr("%s users", users), color = Ui.Muted, fontSize = 13.sp)
                            }
                        }
                    }
                }
                if (profiles.isEmpty()) {
                    item { Text("No profiles loaded. Add a router first in Settings.", color = Ui.Muted) }
                }
            }
        }
        FloatingActionButton(
            onClick = { editing = Profile("", "", "", "", "") },
            containerColor = Ui.Primary,
            contentColor = Color.White,
            modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp)
        ) { Icon(Icons.Filled.Add, contentDescription = com.ispmanager.app.data.translate(LocalLang.current, "Add profile")) }
    }

    editing?.let { p ->
        ProfileDialog(
            initial = p,fx=fx,
            usersOnProfile = subs.count { it.profile == p.name },
            onDismiss = { editing = null },
            onSave = { vm.saveProfile(it); editing = null },
            onDelete = { vm.deleteProfile(p); editing = null }
        )
    }
}

@Composable
private fun ProfileDialog(
    initial: Profile,fx:com.ispmanager.app.data.Exchange?,
    usersOnProfile: Int,
    onDismiss: () -> Unit,
    onSave: (Profile) -> Unit,
    onDelete: () -> Unit
) {
    val isNew = initial.id.isBlank()
    var name by remember { mutableStateOf(initial.name) }
    var rate by remember { mutableStateOf(initial.rateLimit) }
    var local by remember { mutableStateOf(initial.localAddress) }
    var remote by remember { mutableStateOf(initial.remoteAddress) }
    val legacy = initial.price != null && initial.currency != "$"
    var replace by remember { mutableStateOf(!legacy) }
    var price by remember { mutableStateOf(initial.price?.takeIf { !legacy }?.let { com.ispmanager.app.data.CommentCodec.fmtFee(it) }.orEmpty()) }
    val parsed = com.ispmanager.app.data.usdPrice(price)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) tr("New speed profile") else tr("Edit %s", initial.name)) },
        text = {
            DialogBody(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                OutlinedTextField(
                    rate, { rate = it },
                    label = { Text("Rate limit (upload/download)") },
                    supportingText = { Text("Example: 8M/8M. The first value is what the subscriber uploads.") },
                    singleLine = true
                )
                if (legacy) {
                    Text(phrase("السعر السابق","Previous price")+"  "+com.ispmanager.app.data.priced(checkNotNull(initial.price),initial.currency),color=Ui.Warn)
                    TextButton(onClick={replace=!replace}) {
                        Text(if(replace) phrase("الاحتفاظ بالسعر السابق","Keep previous price") else phrase("استبدال السعر بسعر بالدولار","Set a new price in USD"))
                    }
                }
                if (replace) {
                    Field(price,{price=it},phrase("السعر الشهري بالدولار ($)","Monthly price (USD)"),
                        androidx.compose.ui.text.input.KeyboardType.Decimal, tr("Applies to every subscriber on this package."))
                    if (parsed != null && fx!=null) Text(fx.display(parsed.amount),color=Ui.Primary)
                    else if(price.isNotBlank() && parsed==null) Text("Invalid monthly fee.",color=Ui.Bad)
                }
                OutlinedTextField(local, { local = it }, label = { Text("Local address (optional)") }, singleLine = true)
                OutlinedTextField(remote, { remote = it }, label = { Text("Remote address or pool (optional)") }, singleLine = true)
                if (!isNew && usersOnProfile > 0) {
                    Text(tr("%s subscribers use this profile.", usersOnProfile), color = Ui.Warn, fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() && (!replace || price.isBlank() || parsed!=null),
                onClick = { onSave(initial.copy(name = name.trim(), rateLimit = rate.trim(), localAddress = local.trim(), remoteAddress = remote.trim(), price = if(replace) parsed?.amount else initial.price,currency=if(replace) "$" else initial.currency)) }
            ) { Text("Save") }
        },
        dismissButton = {
            Row {
                if (!isNew) TextButton(onClick = onDelete, enabled = usersOnProfile == 0) {
                    Text("Delete", color = if (usersOnProfile == 0) Ui.Bad else Ui.Muted)
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        }
    )
}
