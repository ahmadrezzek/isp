package com.ispmanager.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.*

private fun statusText(status: ArchiveStatus) = when (status) {
    ArchiveStatus.Ready -> phrase("جاهز للاستيراد", "Ready to import")
    ArchiveStatus.NoHistory -> phrase("لا سجل سابق", "No prior history")
    ArchiveStatus.Linked -> phrase("مؤرشف سابقًا", "Already archived")
    ArchiveStatus.Pending -> phrase("دفعة معلّقة", "Pending payment")
    ArchiveStatus.Review -> phrase("راجع التعليق أو الأرشيف", "Review comment or archive")
    ArchiveStatus.Changed -> phrase("تعذّرت مطابقة المشترك", "Subscriber not matched")
    ArchiveStatus.Failed -> phrase("تعذّر الحفظ أو التحقق", "Save or verification failed")
    ArchiveStatus.Verified -> phrase("محفوظ ومتحقق منه", "Saved and verified")
    ArchiveStatus.NoRoom -> phrase("محفوظ، لا مساحة للمرجع", "Saved, no room for reference")
    ArchiveStatus.Cleaned -> phrase("تم التنظيف والتحقق", "Cleaned and verified")
    ArchiveStatus.Unconfirmed -> phrase("تعديل غير مؤكد، افحص التعليق", "Write unconfirmed, check comment")
}

private val ArchiveStatus.needsReview get() = this in setOf(
    ArchiveStatus.Review, ArchiveStatus.Pending, ArchiveStatus.Changed, ArchiveStatus.Failed,
    ArchiveStatus.NoRoom, ArchiveStatus.Unconfirmed
)

@Composable
internal fun ArchiveBatchDialog(vm: AppViewModel, batch: ArchiveBatch) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) vm.stopArchiveBatch()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); vm.stopArchiveBatch() }
    }
    val stopping by vm.archiveStopRequested.collectAsStateWithLifecycle()
    val busy by vm.loading.collectAsStateWithLifecycle()
    val ready = batch.count(ArchiveStatus.Ready)
    val verified = batch.count(ArchiveStatus.Verified)
    val review = batch.counts.filterKeys { it.needsReview }.values.sum()
    val saved = (if (batch.cleaning) batch.total else verified) + batch.count(ArchiveStatus.NoRoom)
    val router = vm.activeConn()?.let { it.name.ifBlank { it.host } }.orEmpty()
    var reviewOnly by remember { mutableStateOf(false) }
    var confirmClean by remember { mutableStateOf<Boolean?>(null) }
    val title = when {
        batch.running && batch.cleaning -> phrase("تنظيف التعليقات", "Cleaning comments")
        batch.running -> phrase("استيراد الدفعات", "Importing payments")
        batch.total > 0 -> phrase("نتيجة الترحيل", "Archive results")
        else -> phrase("معاينة الترحيل", "Archive preview")
    }
    Dialog(
        onDismissRequest = { if (!batch.running) vm.closeArchiveBatch() },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)
    ) {
        Surface(Modifier.fillMaxSize(), color = Ui.Page) {
            Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 20.sp)
                    if (!batch.running) TextButton(onClick = vm::closeArchiveBatch) { Text(phrase("إغلاق", "Close")) }
                }
                Text("$router · " + phrase("${batch.rows.size} مشترك · قبل ${batch.year}",
                    "${batch.rows.size} subscribers · before ${batch.year}"), fontWeight = FontWeight.SemiBold)
                if (batch.running) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
                    Text(phrase("اكتمل ${batch.processed} من ${batch.total}. أبقِ التطبيق مفتوحًا.",
                        "${batch.processed} of ${batch.total} complete. Keep the app open."), color = Ui.Primary)
                }
                if (batch.stopped) Text(phrase(
                    "توقفت العملية. راجع النتيجة وحدّث بيانات الراوتر قبل بدء معاينة جديدة.",
                    "Stopped. Review the results and refresh the router before a new preview."
                ), color = Ui.Warn)
                if (batch.count(ArchiveStatus.Unconfirmed) > 0) Text(phrase(
                    "توجد كتابة غير مؤكدة. افحص تعليق المشترك على الراوتر قبل إعادة المحاولة.",
                    "A write was not confirmed. Check the router comment before retrying."
                ), color = Ui.Bad)
                val showReview = reviewOnly && review > 0
                if (review > 0 && !batch.running) TextButton(onClick = { reviewOnly = !showReview }) {
                    Text(if (showReview) phrase("عرض الجميع", "Show everyone")
                        else phrase("عرض الحالات التي تحتاج مراجعة ($review)", "Show issues ($review)"), color = Ui.Warn)
                }
                key(showReview) {
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            SectionCard {
                                if (batch.total == 0) KeyValue(phrase("جاهزون للاستيراد", "Ready to import"), ready.toString())
                                else {
                                    KeyValue(phrase("تم التحقق عند الاستيراد", "Verified at import"), saved.toString())
                                    if (batch.cleaning) KeyValue(phrase("تم تنظيف التعليق", "Comments cleaned"),
                                        batch.count(ArchiveStatus.Cleaned).toString())
                                    if (ready > 0) KeyValue(phrase("بانتظار التحقق", "Awaiting verification"), ready.toString())
                                }
                                KeyValue(phrase("مؤرشفون سابقًا", "Already archived"), batch.count(ArchiveStatus.Linked).toString())
                                KeyValue(phrase("دون سجل سابق", "No prior history"), batch.count(ArchiveStatus.NoHistory).toString())
                                KeyValue(phrase("بحاجة إلى مراجعة", "Need review"), review.toString())
                                Text(phrase(
                                    "يُحفظ سجل الأشهر والأقساط فقط. تبقى بيانات ${batch.year} على الراوتر. اضغط اسم المشترك لمعاينة التفاصيل.",
                                    "Only month status and installments are archived. ${batch.year} stays on the router. Tap a subscriber for details."
                                ), fontSize = 13.sp, color = Ui.Muted)
                            }
                        }
                        items(if (showReview) batch.rows.filter { it.status.needsReview } else batch.rows,
                            key = { it.subscriber.id }) { row -> ArchiveItem(row) }
                    }
                }
                if (batch.running) {
                    OutlinedButton(onClick = vm::stopArchiveBatch, enabled = !stopping, modifier = Modifier.fillMaxWidth()) {
                        Text(if (stopping) phrase("جارٍ التوقف بأمان", "Stopping safely") else phrase("إيقاف", "Stop"))
                    }
                } else if (!batch.stopped && batch.total == 0 && ready > 0) {
                    Button(onClick = { confirmClean = false }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text(phrase("استيراد إلى الخادم والتحقق ($ready)", "Import and verify ($ready)"))
                    }
                } else if (!batch.stopped && !batch.cleaning && verified > 0) {
                    Text(phrase("لم تتغيّر التعليقات. يمكنك الإغلاق الآن أو تنظيف السجلات المتحقق منها.",
                        "Comments are unchanged. Close now or clean the verified records."), fontSize = 13.sp, color = Ui.Muted)
                    OutlinedButton(onClick = { confirmClean = true }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text(phrase("تنظيف علامات السنوات السابقة ($verified)", "Clean previous years ($verified)"), color = Ui.Bad)
                    }
                }
            }
        }
        confirmClean?.let { clean ->
            ConfirmDialog(
                if (clean) phrase("تعديل $verified تعليقًا على الراوتر؟", "Update $verified router comments?")
                else phrase("ترحيل دفعات $ready مشترك؟", "Import $ready payment histories?"),
                router + "\n" + if (clean) phrase(
                    "حدّث جميع الهواتف أولًا. بعد إعادة التحقق وحفظ نسخة أصلية على هذا الهاتف، يُستبدل سجل السداد والديون والأقساط قبل ${batch.year} بمرجع أرشيف. تبقى بقية البيانات كما هي.",
                    "Update all phones first. After rechecking and backing up each original on this phone, replace payment, debt and installment marks before ${batch.year} with an archive reference. Keep all other data."
                ) else phrase(
                    "سيقرأ التطبيق السجلات المحفوظة من الخادم لمطابقتها. لن يعدّل أي تعليق أو يسجّل مبيعات.",
                    "The app will read the records back from the server to verify them. Comments and sales will stay unchanged."
                ),
                if (clean) phrase("تحقق ونظّف", "Verify and clean") else phrase("استيراد", "Import"),
                danger = clean, onConfirm = { vm.startArchivePass(batch, clean) }, onDismiss = { confirmClean = null }
            )
        }
    }
}

@Composable
private fun ArchiveItem(row: ArchiveRow) {
    val s = row.subscriber
    val plan = row.plan
    var expanded by remember(s.id) { mutableStateOf(false) }
    Surface(shape = RoundedCornerShape(14.dp), color = Ui.Card, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.clickable { expanded = !expanded }.padding(14.dp)) {
            Text(if (s.label == s.username) s.username else s.label + " · " + s.username, fontWeight = FontWeight.SemiBold)
            Text(statusText(row.status) + (plan?.let { " · " + phrase("${it.record.entries.size} شهر", "${it.record.entries.size} months") }.orEmpty()),
                color = when {
                    row.status.needsReview -> Ui.Warn
                    row.status == ArchiveStatus.Cleaned || row.status == ArchiveStatus.Verified -> Ui.Good
                    else -> Ui.Muted
                }, fontSize = 14.sp)
            if (expanded) {
                plan?.record?.entries?.forEach { (month, value) ->
                    KeyValue(month.toString(), when (value) {
                        "P" -> phrase("مدفوع", "Paid")
                        "U" -> phrase("غير مدفوع", "Unpaid")
                        else -> phrase("جزئي", "Partial") + " · $" + value.substringAfter('/') + " / $" + value.substringBefore('/')
                    })
                }
                Text(phrase("التعليق الأصلي", "Original comment"), color = Ui.Muted, fontSize = 13.sp)
                Text(s.rawComment.ifBlank { "—" }, fontSize = 13.sp)
                if (plan != null) {
                    Text(phrase("التعليق بعد التنظيف", "Comment after cleanup"), color = Ui.Muted, fontSize = 13.sp)
                    Text(plan.cleaned, fontSize = 13.sp)
                }
            }
        }
    }
}
