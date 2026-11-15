package com.ispmanager.app.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import androidx.core.content.FileProvider
import com.ispmanager.app.data.CommentCodec
import com.ispmanager.app.data.Subscriber
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

private fun shareCacheFile(context: Context, fileName: String, mime: String, title: String, write: (File) -> Unit) {
    val dir = File(context.cacheDir, "shared").apply { mkdirs() }
    val file = File(dir, fileName)
    write(file)
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, title))
}

fun shareText(context: Context, fileName: String, mime: String, text: String, title: String) =
    shareCacheFile(context, fileName, mime, title) { it.writeText(text) }

/** Draws a simple payment receipt as a PNG and opens the share sheet (WhatsApp, etc.). */
fun shareReceipt(context: Context, s: Subscriber, year: Int, month: Int) {
    val w = 900
    val h = 560
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    c.drawColor(0xFFFFFFFF.toInt())

    fun paint(size: Float, color: Int, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        this.color = color
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    c.drawRect(0f, 0f, w.toFloat(), 120f, Paint().apply { color = 0xFF0B5FFF.toInt() })
    c.drawText("Payment receipt", 40f, 76f, paint(48f, 0xFFFFFFFF.toInt(), true))

    val monthName = java.time.Month.of(month).getDisplayName(TextStyle.FULL, Locale.ENGLISH)
    val amount = s.info.fee?.let { "$" + CommentCodec.fmtFee(it) } ?: "-"
    val rows = listOf(
        "Subscriber" to s.label,
        "Account" to s.username,
        "Period" to "$monthName $year",
        "Plan" to s.profile,
        "Amount" to amount,
        "Date" to LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
    )
    var y = 190f
    for ((k, v) in rows) {
        c.drawText(k, 40f, y, paint(30f, 0xFF5B6B7F.toInt()))
        c.drawText(v, 300f, y, paint(34f, 0xFF0F1B2D.toInt(), true))
        y += 56f
    }
    c.drawRect(40f, 500f, 220f, 548f, Paint().apply { color = 0xFFE2F4EA.toInt() })
    c.drawText("PAID", 78f, 536f, paint(34f, 0xFF0E6B3F.toInt(), true))
    c.drawText("Thank you", 640f, 536f, paint(30f, 0xFF5B6B7F.toInt()))

    shareCacheFile(context, "receipt-${s.username}-$year-$month.png", "image/png", "Share receipt") {
        it.outputStream().use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
    }
}
