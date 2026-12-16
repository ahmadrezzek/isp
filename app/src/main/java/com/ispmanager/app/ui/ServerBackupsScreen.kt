package com.ispmanager.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ispmanager.app.data.ServerApi
import com.ispmanager.app.data.ServerException
import com.ispmanager.app.data.Session
import com.ispmanager.app.data.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.time.Instant

private data class ServerBackup(val time: Long?, val kind: String, val sizeBytes: Long, val source: String, val note: String)

private class BackupList(val rows: List<ServerBackup>, val checkedAt: Long?)

/** Blocking. The copies the server holds of the account's router (the router sends them by itself). */
private fun loadBackups(token: String, tunnel:String?): BackupList {
    val routers = ServerApi.routers(token)
    if (routers.length() == 0) return BackupList(emptyList(), null)
    val row=(0 until routers.length()).map { routers.getJSONObject(it) }.singleOrNull {
        if(tunnel.isNullOrBlank()) routers.length()==1 else it.optString("tunnel_ip")==tunnel
    } ?: throw ServerException(tr("Select a linked router"))
    val answer = ServerApi.routerBackups(token,row.getInt("id"))
    val arr = answer.optJSONArray("backups") ?: JSONArray()
    val rows = (0 until arr.length()).map { i ->
        val b = arr.getJSONObject(i)
        ServerBackup(
            runCatching { Instant.parse(b.optString("created_at")).toEpochMilli() }.getOrNull(),
            b.optString("kind"), b.optLong("size"), b.optString("source"), b.optString("note")
        )
    }
    val checked = if (answer.isNull("checked_at")) null else runCatching { Instant.parse(answer.optString("checked_at")).toEpochMilli() }.getOrNull()
    return BackupList(rows, checked)
}

private fun sourceText(source: String) = when (source) {
    "app" -> tr("Changed from the app")
    "external" -> tr("Changed outside the app (WinBox or another tool)")
    "first" -> tr("First copy")
    "manual" -> tr("Requested by hand")
    else -> tr("Daily copy")
}

/** The router backups kept on the server, with what was done before each one. */
@Composable
fun ServerBackupsScreen(tunnel:String?, onBack: () -> Unit) {
    val context = LocalContext.current
    val session = remember { Session(context) }
    var list by remember { mutableStateOf<BackupList?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(reload) {
        val token = session.token
        if (token == null) { error = tr("Sign in again"); return@LaunchedEffect }
        error = null
        try {
            list = withContext(Dispatchers.IO) { loadBackups(token,tunnel) }
        } catch (e: ServerException) {
            error = tr(e.message ?: "Could not reach the server")
        }
    }

    Column(Modifier.fillMaxSize()) {
        Bar("Backups on the server", onBack = onBack)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("The router sends its settings to the server by itself: once a day and whenever something changes in it. Each copy says what was done before it.", color = Ui.Muted, fontSize = 12.sp)
            error?.let { Text(it, color = Ui.Bad) }
            val l = list
            when {
                l == null && error == null -> CircularProgressIndicator()
                l != null -> {
                    l.checkedAt?.let { Text(tr("The router last checked in with the server %s.", ago(it)), color = Ui.Muted, fontSize = 12.sp) }
                    if (l.rows.isEmpty()) Text("No copies yet. They appear after the router is linked and has sent its settings.", color = Ui.Muted)
                    l.rows.forEach { b ->
                        SectionCard {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(b.time?.let { ago(it) } ?: "-", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                Text((if (b.kind == "backup") "BACKUP" else "RSC") + "  " + (b.sizeBytes / 1024) + " KB", color = Ui.Muted, fontSize = 12.sp)
                            }
                            Text(sourceText(b.source), color = if (b.source == "external") Ui.Warn else Ui.Muted, fontSize = 13.sp)
                            if (b.note.isNotBlank()) Text(b.note, fontSize = 13.sp)
                        }
                    }
                }
            }
            OutlinedButton(onClick = { reload++ }, modifier = Modifier.fillMaxWidth()) { Text("Refresh") }
        }
    }
}
