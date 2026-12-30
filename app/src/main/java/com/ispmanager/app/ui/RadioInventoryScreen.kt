package com.ispmanager.app.ui

import android.content.Intent
import android.net.Uri
import com.ispmanager.app.data.radioKey
import com.ispmanager.app.data.DishSsh
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Alignment
import androidx.compose.material3.Checkbox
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
    val runs by vm.dishRuns.collectAsStateWithLifecycle()
    val busy by vm.dishBusy.collectAsStateWithLifecycle()
    var picked by remember(router,outside,range){mutableStateOf(setOf<String>())}
    var user by remember(router){mutableStateOf("ubnt")}
    var oldPass by remember(router,outside,range){mutableStateOf("")}
    var checked by remember(router,outside,range){mutableStateOf<List<String>>(emptyList())}
    // Fixed when the user continues, so later results do not change which radios are included.
    var verified by remember(router,outside,range){mutableStateOf<List<String>>(emptyList())}
    var approve by remember(router,outside,range){mutableStateOf(false)}
    // Passwords, logins and results live in memory only, for this router and this range.
    DisposableEffect(router,outside,range){ onDispose{vm.clearDishSession()} }

    val ok=checked.filter{runs[radioKey(it)]?.state==2}
    val failed=checked.count{runs[radioKey(it)]?.state==3}

    LazyColumn(Modifier.fillMaxSize().padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
        item{
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
                Text("تغيير كلمة مرور الأجهزة ضمن النطاق",fontWeight=FontWeight.Bold)
                Text("تُقرأ القائمة من الراوتر دون ربط بمشترك. ظهور الجهاز لا يؤكد أنه متصل الآن. تُغيَّر كلمة المرور فقط، ولا تُمس إعدادات الربط أو الواي فاي.",color=Ui.Muted)
                OutlinedTextField(range,{range=normalizeDigits(it.trim())},singleLine=true,
                    label={Text("نطاق IP")},placeholder={Text("192.168.48.1/24")},
                    enabled=!loading&&!busy,isError=range.isNotEmpty()&&!valid,modifier=Modifier.fillMaxWidth())
                if(router==null || outside)Text("اختر الراوتر واتصل بشبكته المحلية أولاً.",color=Ui.Warn)
                Button(onClick={
                    result=null;picked=emptySet();checked=emptyList();verified=emptyList()
                    vm.clearDishSession()
                    vm.readRadioInventory(range){result=it}
                },enabled=valid&&!loading&&!busy&&router!=null&&!outside,modifier=Modifier.fillMaxWidth()){
                    Text(if(loading)"جارٍ التحميل…" else "اكتشاف أجهزة UBNT في النطاق")
                }
                result?.let{rows->
                    Text(if(rows.isEmpty())"لم تظهر أجهزة مطابقة في جدول الراوتر." else "عدد الأجهزة المطابقة "+rows.size+" · المحدد "+picked.size)
                }
            }
        }
        val rows=result.orEmpty()
        if(rows.isNotEmpty() && verified.isEmpty()){
            item{
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    OutlinedButton(onClick={picked=rows.map{it.ip}.toSet();checked=emptyList()},enabled=!busy){Text("تحديد الكل")}
                    OutlinedButton(onClick={picked=emptySet();checked=emptyList()},enabled=!busy&&picked.isNotEmpty()){Text("إلغاء التحديد")}
                }
            }
            items(rows,key={it.ip}){row->
                SectionCard {
                    Row(verticalAlignment=Alignment.CenterVertically){
                        Checkbox(row.ip in picked,{on->picked=if(on)picked+row.ip else picked-row.ip;checked=emptyList()},enabled=!busy)
                        Column(Modifier.weight(1f)){
                            Text(row.label.ifBlank{row.ip})
                            Text(row.ip+"  ·  "+row.mac)
                            Text(if(row.registered)"عنوان قطاع مسجل" else "جهاز محتمل حسب MAC، تحقق من هويته",color=Ui.Muted)
                        }
                    }
                    if(row.ip in checked)RunRow(row.ip,row.ip,runs[radioKey(row.ip)])
                    OutlinedButton(onClick={review=row}){Text("فتح إدارة الجهاز")}
                }
            }
            item{
                SectionCard("كلمة المرور القديمة"){
                    OutlinedTextField(user,{user=it;checked=emptyList()},singleLine=true,enabled=!busy,
                        label={Text("اسم المستخدم")},modifier=Modifier.fillMaxWidth())
                    OutlinedTextField(oldPass,{oldPass=it;checked=emptyList()},singleLine=true,enabled=!busy,
                        label={Text("كلمة المرور القديمة")},visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
                    Button(onClick={
                        checked=rows.map{it.ip}.filter{it in picked}
                        vm.verifyRadios(checked,user,oldPass)
                    },enabled=!busy&&!loading&&!outside&&picked.isNotEmpty()&&user.isNotBlank()&&oldPass.isNotEmpty(),modifier=Modifier.fillMaxWidth()){
                        Text("فحص الدخول ("+picked.size+")")
                    }
                    if(checked.isNotEmpty()){
                        Text("تم التحقق "+ok.size+" · فشل "+failed+" · بقي "+(checked.size-ok.size-failed))
                        if(failed>0)OutlinedButton(onClick={vm.retryRadios(checked.filter{runs[radioKey(it)]?.state==3},user,oldPass)},
                            enabled=!busy&&!outside&&oldPass.isNotEmpty(),modifier=Modifier.fillMaxWidth()){Text("إعادة فحص الفاشلة ("+failed+")")}
                        Button(onClick={approve=true},enabled=!busy&&ok.isNotEmpty(),modifier=Modifier.fillMaxWidth()){
                            Text("متابعة مع الأجهزة المتحقق منها ("+ok.size+")")
                        }
                    }
                }
            }
        }
        if(verified.isNotEmpty())item{ NewRadioPassword(vm,verified,runs,busy) }
    }
    if(approve)ConfirmDialog("تغيير كلمة مرور UBNT","تم التحقق من "+ok.size+" أجهزة. هل توافق على متابعة تعديل كلمة المرور فقط؟",
        "متابعة",true,{approve=false;verified=ok},{approve=false})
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

@Composable
private fun NewRadioPassword(vm:AppViewModel,ips:List<String>,runs:Map<String,AppViewModel.DishRun>,busy:Boolean){
    var newPass by remember{mutableStateOf("")}
    var second by remember(newPass){mutableStateOf("")}
    var first by remember{mutableStateOf<String?>(null)} // the radio that was changed first, as a test
    var skipped by remember{mutableStateOf(setOf<String>())}
    val safe=DishSsh.cleanValue(newPass,6,40)
    val valid=safe&&newPass==second
    val keys=ips.map{radioKey(it)}
    SectionCard("كلمة المرور الجديدة"){
        Text("تُغيَّر على جهاز واحد أولاً، وبعد نجاحه على البقية. إن لم يقبل الجهاز الكلمة الجديدة تُعاد القديمة.",color=Ui.Muted)
        OutlinedTextField(newPass,{newPass=it},enabled=first==null&&!busy,singleLine=true,label={Text("كلمة المرور الجديدة")},
            supportingText={Text("من 6 إلى 40 حرفاً. الممنوع: ' \" \\ | & $ `")},isError=newPass.isNotEmpty()&&!safe,
            visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
        OutlinedTextField(second,{second=it},enabled=first==null&&!busy,singleLine=true,label={Text("تأكيد كلمة المرور الجديدة")},
            isError=second.isNotEmpty()&&newPass!=second,visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth())
        val test=first
        val next=keys.firstOrNull{it !in skipped}
        if(test==null){
            if(next==null){
                Text("تخطيت جميع الأجهزة.",color=Ui.Warn)
                OutlinedButton(onClick={skipped=emptySet()}){Text("البدء من جديد")}
            }else Button(onClick={first=next;vm.changeDishPassword(listOf(next),newPass)},
                enabled=valid&&!busy,modifier=Modifier.fillMaxWidth()){Text("تغيير على جهاز واحد أولاً ("+ips[keys.indexOf(next)]+")")}
        }else{
            val done=vm.dishPasswordChanged(test)
            val rest=keys.filter{!vm.dishPasswordChanged(it) && it !in skipped}
            if(done)Button(onClick={vm.changeDishPassword(rest,newPass)},
                enabled=valid&&!busy&&rest.isNotEmpty(),modifier=Modifier.fillMaxWidth()){
                Text(if(rest.isNotEmpty())"تغيير على البقية ("+rest.size+")" else if(skipped.isEmpty())"تم تغيير جميع الأجهزة" else "انتهى · تم تخطي "+skipped.size)
            }
            if(!done&&!busy){
                OutlinedButton(onClick={first=null},modifier=Modifier.fillMaxWidth()){Text("إعادة المحاولة")}
                OutlinedButton(onClick={skipped=skipped+test;first=null},modifier=Modifier.fillMaxWidth()){Text("تخطَّ هذا الجهاز")}
            }
        }
        ips.forEach{RunRow(it,it,runs[radioKey(it)])}
    }
}
