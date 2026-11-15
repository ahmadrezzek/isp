package com.ispmanager.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object Ui {
    val Primary = Color(0xFF0B5FFF)
    val Good = Color(0xFF0E6B3F)
    val GoodBg = Color(0xFFE2F4EA)
    val Bad = Color(0xFFA3201A)
    val BadBg = Color(0xFFFCE8E6)
    val Warn = Color(0xFF8A4B00)
    val WarnBg = Color(0xFFFFEFD6)
    val Off = Color(0xFF4A5668)
    val OffBg = Color(0xFFE8ECF1)
    val Muted = Color(0xFF5B6B7F)
    val Page = Color(0xFFF4F6F8)
    val Line = Color(0xFFE3E8EF)
}

@Composable
fun IspTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = Ui.Primary,
            background = Ui.Page,
            surface = Color.White
        ),
        content = content
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Bar(title: String, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(
        title = { Text(title, fontWeight = FontWeight.Bold) },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            }
        },
        actions = actions,
        windowInsets = WindowInsets(0, 0, 0, 0)
    )
}

@Composable
fun Pill(text: String, fg: Color, bg: Color) {
    Surface(color = bg, shape = RoundedCornerShape(50)) {
        Text(
            text,
            color = fg,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
        )
    }
}

@Composable
fun StatusDot(text: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Text(
            text,
            color = color,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 5.dp)
        )
    }
}

@Composable
fun SectionCard(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = Color.White,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().border(1.dp, Ui.Line, RoundedCornerShape(16.dp))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (title != null) Text(title, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            content()
        }
    }
}

@Composable
fun KeyValue(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = Ui.Muted, fontSize = 14.sp)
        Text(value.ifBlank { "-" }, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    }
}

/** A read-only field that opens a list of choices. */
@Composable
fun <T> PickerField(
    label: String,
    value: String,
    options: List<T>,
    optionLabel: (T) -> String,
    onPick: (T) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { Icon(Icons.Filled.ArrowDropDown, contentDescription = null) },
            modifier = Modifier.fillMaxWidth()
        )
        Box(Modifier.matchParentSize().clickable { open = true })
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(label) },
            text = {
                Column {
                    options.forEachIndexed { index, option ->
                        if (index > 0) HorizontalDivider()
                        Text(
                            optionLabel(option),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onPick(option); open = false }
                                .padding(vertical = 14.dp)
                        )
                    }
                    if (options.isEmpty()) Text("Nothing to choose from yet.", color = Ui.Muted)
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Cancel") } }
        )
    }
}

/** A small dialog with one tappable line per option. */
@Composable
fun <T> ChoiceDialog(
    title: String,
    options: List<T>,
    optionLabel: (T) -> String,
    onPick: (T) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                options.forEachIndexed { index, option ->
                    if (index > 0) HorizontalDivider()
                    Text(
                        optionLabel(option),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(option); onDismiss() }
                            .padding(vertical = 14.dp)
                    )
                }
                if (options.isEmpty()) Text("Nothing to choose from yet.", color = Ui.Muted)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

/** Two lines (download in blue, upload in orange) drawn from the last samples. */
@Composable
fun Sparkline(down: List<Long>, up: List<Long>, modifier: Modifier = Modifier) {
    val top = maxOf(down.maxOrNull() ?: 0L, up.maxOrNull() ?: 0L, 1_000_000L).toFloat()
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawLine(Ui.Line, Offset(0f, h - 1f), Offset(w, h - 1f), strokeWidth = 2f)
        fun draw(values: List<Long>, color: Color) {
            if (values.size < 2) return
            val path = Path()
            values.forEachIndexed { i, v ->
                val x = w * i / (values.size - 1)
                val y = h - 4f - (h - 8f) * (v / top)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, color, style = Stroke(width = 4f, cap = StrokeCap.Round))
        }
        draw(down, Ui.Primary)
        draw(up, Color(0xFFB45309))
    }
}

fun ago(timeMs: Long, now: Long = System.currentTimeMillis()): String {
    val sec = ((now - timeMs) / 1000).coerceAtLeast(0)
    return when {
        sec < 60 -> "just now"
        sec < 3600 -> "${sec / 60} min ago"
        sec < 86400 -> "${sec / 3600} h ago"
        else -> "${sec / 86400} d ago"
    }
}
