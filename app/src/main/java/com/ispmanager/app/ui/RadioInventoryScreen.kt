package com.ispmanager.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ispmanager.app.data.RadioRow
import com.ispmanager.app.data.validRadioRange

@Composable
internal fun RadioInventoryScreen(vm:AppViewModel){
    val router by vm.activeId.collectAsStateWithLifecycle()
    val outside by vm.outside.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val context=LocalContext.current
    var range by remember(router){mutableStateOf("")}
    var result by remember(router,outside,range){mutableStateOf<List<RadioRow>?>(null)}
    var review by remember(router,outside,range){mutableStateOf<RadioRow?>(null)}
    val valid=validRadioRange(range)
    Column(Modifier.fillMaxSize().padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
        Text("أجهزة الراوتر ضمن النطاق",fontWeight=androidx.compose.ui.text.font.FontWeight.Bold)
        Text("تُقرأ القائمة من الراوتر دون ربط بمشترك. ظهور الجهاز لا يؤكد أنه متصل الآن.",color=Ui.Muted)
        OutlinedTextField(range,{range=normalizeDigits(it.trim())},singleLine=true,
            label={Text("نطاق IP")},placeholder={Text("192.168.48.1/24")},
            enabled=!loading,isError=range.isNotEmpty()&&!valid,modifier=Modifier.fillMaxWidth())
        if(router==null || outside)Text("اختر الراوتر واتصل بشبكته المحلية أولاً.",color=Ui.Warn)
        Button(onClick={
            result=null
            vm.readRadioInventory(range){result=it}
        },enabled=valid&&!loading&&router!=null&&!outside,modifier=Modifier.fillMaxWidth()){
            Text(if(loading)"جارٍ التحميل…" else "عرض أجهزة UBNT في النطاق")
        }
        result?.let{rows->
            var pinnedOnly by remember(rows){mutableStateOf(false)}
            val pinned=remember(router,rows){rows.filter{it.registered && vm.hasRadioPin(it.ip)}}
            val visible=if(pinnedOnly)pinned else rows
            OutlinedButton(onClick={pinnedOnly=!pinnedOnly}){Text(if(pinnedOnly)"عرض كل الأجهزة" else "قطاعات ببصمة SSH محفوظة ("+pinned.size+")")}
            if(pinnedOnly && pinned.isEmpty())Text("لا توجد قطاعات ببصمة محفوظة في هذا النطاق.")
            Text(if(rows.isEmpty())"لم تظهر أجهزة مطابقة في جدول الراوتر." else "عدد الأجهزة المطابقة "+rows.size)
            LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)){
                items(visible,key={it.ip}){row->
                    SectionCard {
                        Text(row.label.ifBlank{row.ip})
                        Text(row.ip+"  ·  "+row.mac)
                        Text(if(row.registered)"عنوان قطاع مسجل" else "جهاز محتمل حسب MAC، تحقق من هويته",color=Ui.Muted)
                        if(row.registered)Text(if(row in pinned)"بصمة SSH محفوظة · لم تُفحص الآن" else "لا توجد بصمة SSH محفوظة",color=Ui.Muted)
                        OutlinedButton(onClick={review=row}){Text("فتح إدارة الجهاز")}
                    }
                }
            }
        }
    }
    review?.let{row->
        ConfirmDialog("تأكيد هوية الجهاز","تحقق من ملكية الجهاز وعنوانه "+row.ip+" و MAC "+row.mac+
            ". يمكنك تغيير كلمة المرور من صفحة الجهاز الآمنة. إذا ظهر تحذير شهادة فتوقف.","فتح عبر HTTPS",false,{
            review=null
            if(router==vm.activeId.value && !vm.outside.value){
                try {context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://"+row.ip+"/")))}
                catch(_:android.content.ActivityNotFoundException){vm.message.value="تعذر العثور على متصفح"}
            }
        },{review=null})
    }
}
