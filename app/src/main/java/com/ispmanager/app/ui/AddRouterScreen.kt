package com.ispmanager.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ispmanager.app.data.ServerApi
import com.ispmanager.app.data.ServerException
import com.ispmanager.app.data.Session
import com.ispmanager.app.data.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Adds a router by its serial (it must be licensed to this account), then shows the setup script.
 * The owner-side licence check happens on the server; the script is valid for a limited time.
 */
@Composable
fun AddRouterScreen(onDone: () -> Unit) {
    val context = LocalContext.current
    val session = remember { Session(context) }
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var serial by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var script by remember { mutableStateOf<String?>(null) }

    fun add() {
        val token = session.token
        if (token == null) { error = tr("Sign in again"); return }
        if (serial.isBlank()) { error = tr("Enter the router serial"); return }
        error = null
        busy = true
        scope.launch {
            try {
                val id = withContext(Dispatchers.IO) { ServerApi.addRouter(token, serial.trim(), name.trim()) }
                script = withContext(Dispatchers.IO) { ServerApi.routerScript(token, id) }
            } catch (e: ServerException) {
                error = tr(e.message ?: "Could not reach the server")
            } finally {
                busy = false
            }
        }
    }

    val current = script
    if (current == null) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(tr("Add router"), style = MaterialTheme.typography.titleLarge)
            Text(tr("Enter the serial number of the router. It must be licensed to your account."))
            OutlinedTextField(name, { name = it }, label = { Text(tr("Router name")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(serial, { serial = it }, label = { Text(tr("Router serial")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = { add() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(tr("Add router"))
            }
            if (busy) CircularProgressIndicator()
            OutlinedButton(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text(tr("Cancel")) }
        }
    } else {
        ScriptStep(current, context, onDone)
    }
}

@Composable
private fun ScriptStep(script: String, context: Context, onDone: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(tr("Router added. Now set it up:"), style = MaterialTheme.typography.titleMedium)
        Text(tr("1. Open the router in Winbox and go to New Terminal.\n2. Copy the script below and paste it into the terminal, then press Enter.\n3. Wait for the message \"enrolled\". The router then sends its status every minute."))
        Text(
            script,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("router script", script))
        }, modifier = Modifier.fillMaxWidth()) {
            Text(tr("Copy script"))
        }
        OutlinedButton(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text(tr("Done")) }
    }
}
