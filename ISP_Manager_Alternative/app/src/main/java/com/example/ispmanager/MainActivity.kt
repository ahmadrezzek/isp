package com.example.ispmanager

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class Subscriber(
    val id: Int,
    val name: String,
    val phone: String,
    val plan: String,
    val area: String,
    val status: String
)

private val seedSubscribers = listOf(
    Subscriber(1, "محمد أحمد", "01000000001", "20 Mbps", "المنطقة الشمالية", "نشط"),
    Subscriber(2, "أحمد محمود", "01000000002", "50 Mbps", "وسط البلد", "نشط"),
    Subscriber(3, "سارة علي", "01000000003", "10 Mbps", "المنطقة الجنوبية", "متأخر"),
    Subscriber(4, "خالد حسن", "01000000004", "30 Mbps", "وسط البلد", "موقوف")
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ISPManagerApp() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ISPManagerApp() {
    var page by remember { mutableStateOf("الرئيسية") }
    var subscribers by remember { mutableStateOf(seedSubscribers) }
    var search by remember { mutableStateOf("") }
    var showAdd by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Subscriber?>(null) }

    MaterialTheme(colorScheme = lightColorScheme(
        primary = androidx.compose.ui.graphics.Color(0xFF155EEF),
        secondary = androidx.compose.ui.graphics.Color(0xFF0E9384),
        surface = androidx.compose.ui.graphics.Color(0xFFF8FAFC)
    )) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Column {
                        Text("ISP Manager", fontWeight = FontWeight.Bold)
                        Text("لوحة إدارة مزود خدمة الإنترنت", fontSize = 12.sp)
                    } },
                    actions = { IconButton(onClick = { page = "الإعدادات" }) { Icon(Icons.Default.Settings, "الإعدادات") } }
                )
            },
            bottomBar = {
                NavigationBar {
                    listOf("الرئيسية", "المشتركون", "الاشتراكات", "القطاعات").forEach { item ->
                        NavigationBarItem(
                            selected = page == item,
                            onClick = { page = item },
                            icon = {
                                Icon(when(item) {
                                    "الرئيسية" -> Icons.Default.Dashboard
                                    "المشتركون" -> Icons.Default.People
                                    "الاشتراكات" -> Icons.Default.ReceiptLong
                                    else -> Icons.Default.Map
                                }, item)
                            },
                            label = { Text(item) }
                        )
                    }
                }
            },
            floatingActionButton = {
                if (page == "المشتركون") FloatingActionButton(onClick = { showAdd = true }) {
                    Icon(Icons.Default.Add, "إضافة مشترك")
                }
            }
        ) { padding ->
            CompositionLocalProvider(LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Rtl) {
                when(page) {
                    "الرئيسية" -> Dashboard(subscribers, Modifier.padding(padding))
                    "المشتركون" -> SubscribersPage(
                        subscribers, search, { search = it },
                        onSelect = { selected = it },
                        modifier = Modifier.padding(padding)
                    )
                    "الاشتراكات" -> SimpleInfoPage("إدارة الاشتراكات", listOf(
                        "الباقات: 10 / 20 / 30 / 50 Mbps",
                        "تجديد الاشتراك وتسجيل الدفعات",
                        "متابعة الاشتراكات المنتهية والمتأخرة",
                        "هذه النسخة تعرض بيانات تجريبية محلية"
                    ), Modifier.padding(padding))
                    "القطاعات" -> SimpleInfoPage("القطاعات والمناطق", listOf(
                        "المنطقة الشمالية", "وسط البلد", "المنطقة الجنوبية",
                        "يمكن ربط كل مشترك بقطاعه"
                    ), Modifier.padding(padding))
                    else -> SettingsPage(Modifier.padding(padding))
                }
            }
        }
    }

    if (showAdd) AddSubscriberDialog(
        onDismiss = { showAdd = false },
        onSave = { name, phone, plan, area ->
            subscribers = subscribers + Subscriber(
                (subscribers.maxOfOrNull { it.id } ?: 0) + 1,
                name, phone, plan, area, "نشط"
            )
            showAdd = false
        }
    )
    selected?.let { sub ->
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(sub.name) },
            text = { Text("الهاتف: ${sub.phone}\nالباقة: ${sub.plan}\nالقطاع: ${sub.area}\nالحالة: ${sub.status}") },
            confirmButton = { TextButton(onClick = { selected = null }) { Text("إغلاق") } }
        )
    }
}

@Composable
fun Dashboard(subscribers: List<Subscriber>, modifier: Modifier = Modifier) {
    val active = subscribers.count { it.status == "نشط" }
    val overdue = subscribers.count { it.status == "متأخر" }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("مرحباً بك 👋", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("ملخص حالة الشبكة والمشتركين", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatCard("إجمالي المشتركين", subscribers.size.toString(), Icons.Default.People, Modifier.weight(1f))
            StatCard("المشتركون النشطون", active.toString(), Icons.Default.CheckCircle, Modifier.weight(1f))
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatCard("اشتراكات متأخرة", overdue.toString(), Icons.Default.Warning, Modifier.weight(1f))
            StatCard("القطاعات", "3", Icons.Default.Map, Modifier.weight(1f))
        }
        Spacer(Modifier.height(20.dp))
        Text("آخر المشتركين", fontSize = 18.sp, fontWeight = FontWeight.Bold)
        subscribers.takeLast(3).reversed().forEach { SubscriberRow(it, {}) }
        Spacer(Modifier.height(12.dp))
        Card {
            Column(Modifier.padding(16.dp)) {
                Text("حالة الاتصال بالراوتر", fontWeight = FontWeight.Bold)
                Text("غير متصل — لم يتم ضبط بيانات MikroTik بعد", color = MaterialTheme.colorScheme.error)
                Text("أدخل بيانات الاتصال بعد تجهيز واجهة الربط.")
            }
        }
    }
}

@Composable
fun StatCard(title: String, value: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier = Modifier) {
    Card(modifier) {
        Column(Modifier.padding(14.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(8.dp))
            Text(value, fontSize = 25.sp, fontWeight = FontWeight.Bold)
            Text(title, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun SubscribersPage(
    subscribers: List<Subscriber>, search: String, onSearch: (String) -> Unit,
    onSelect: (Subscriber) -> Unit, modifier: Modifier = Modifier
) {
    Column(modifier.fillMaxSize().padding(16.dp)) {
        Text("المشتركون", fontSize = 23.sp, fontWeight = FontWeight.Bold)
        OutlinedTextField(
            value = search, onValueChange = onSearch, modifier = Modifier.fillMaxWidth(),
            label = { Text("بحث بالاسم أو رقم الهاتف") },
            leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true
        )
        Spacer(Modifier.height(8.dp))
        val filtered = subscribers.filter {
            it.name.contains(search, true) || it.phone.contains(search, true)
        }
        Text("${filtered.size} مشترك", color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(filtered, key = { it.id }) { sub -> SubscriberRow(sub) { onSelect(sub) } }
        }
    }
}

@Composable
fun SubscriberRow(sub: Subscriber, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.AccountCircle, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(38.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(sub.name, fontWeight = FontWeight.SemiBold)
                Text("${sub.phone} • ${sub.plan}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AssistChip(onClick = onClick, label = { Text(sub.status) })
        }
    }
}

@Composable
fun AddSubscriberDialog(onDismiss: () -> Unit, onSave: (String, String, String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }
    var plan by remember { mutableStateOf("20 Mbps") }
    var area by remember { mutableStateOf("المنطقة الشمالية") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("إضافة مشترك") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("اسم المشترك") }, singleLine = true)
                OutlinedTextField(phone, { phone = it }, label = { Text("رقم الهاتف") }, singleLine = true)
                OutlinedTextField(plan, { plan = it }, label = { Text("الباقة") }, singleLine = true)
                OutlinedTextField(area, { area = it }, label = { Text("القطاع") }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank() && phone.isNotBlank(), onClick = {
                onSave(name.trim(), phone.trim(), plan.trim(), area.trim())
            }) { Text("حفظ") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إلغاء") } }
    )
}

@Composable
fun SimpleInfoPage(title: String, lines: List<String>, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize().padding(16.dp)) {
        Text(title, fontSize = 23.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        lines.forEach { line ->
            Card(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.CheckCircleOutline, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(10.dp))
                    Text(line)
                }
            }
        }
    }
}

@Composable
fun SettingsPage(modifier: Modifier = Modifier) {
    var host by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("8729") }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("إعدادات الاتصال", fontSize = 23.sp, fontWeight = FontWeight.Bold)
        Text("إعدادات أولية — لا يتم الاتصال بالراوتر في هذه النسخة.")
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(host, { host = it }, Modifier.fillMaxWidth(), label = { Text("عنوان الراوتر / IP") }, singleLine = true)
        OutlinedTextField(port, { port = it }, Modifier.fillMaxWidth(), label = { Text("منفذ API الآمن") }, singleLine = true)
        OutlinedTextField(username, { username = it }, Modifier.fillMaxWidth(), label = { Text("اسم المستخدم") }, singleLine = true)
        Spacer(Modifier.height(12.dp))
        Card {
            Column(Modifier.padding(14.dp)) {
                Text("تنبيه أمني", fontWeight = FontWeight.Bold)
                Text("لا تدخل كلمة مرور حقيقية هنا حالياً. يجب تنفيذ تخزين آمن والتحقق من شهادة TLS قبل تفعيل الاتصال الفعلي.")
            }
        }
        Spacer(Modifier.height(12.dp))
        Text("الإعدادات المدخلة مؤقتة داخل الشاشة ولا تُحفظ.")
    }
}
