package com.ispmanager.app.ui
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.ispmanager.app.data.LocalSnmpAuth

@Composable
internal fun SnmpV3Fields(user:String,onUser:(String)->Unit,auth:String,onAuth:(String)->Unit,privacy:String,onPrivacy:(String)->Unit,
    algorithm:LocalSnmpAuth,onAlgorithm:(LocalSnmpAuth)->Unit,enabled:Boolean){
    OutlinedTextField(user,{onUser(it.take(32))},label={Text(phrase("اسم مستخدم SNMPv3","SNMPv3 username"))},singleLine=true,enabled=enabled,modifier=Modifier.fillMaxWidth())
    OutlinedTextField(auth,{onAuth(it.take(128))},label={Text(phrase("كلمة المصادقة","Authentication passphrase"))},visualTransformation=PasswordVisualTransformation(),singleLine=true,enabled=enabled,modifier=Modifier.fillMaxWidth())
    OutlinedTextField(privacy,{onPrivacy(it.take(128))},label={Text(phrase("كلمة التشفير","Privacy passphrase"))},visualTransformation=PasswordVisualTransformation(),singleLine=true,enabled=enabled,modifier=Modifier.fillMaxWidth())
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
        FilterChip(selected=algorithm==LocalSnmpAuth.SHA256,onClick={onAlgorithm(LocalSnmpAuth.SHA256)},enabled=enabled,label={Text("SHA-256")})
        FilterChip(selected=algorithm==LocalSnmpAuth.SHA1,onClick={onAlgorithm(LocalSnmpAuth.SHA1)},enabled=enabled,label={Text("SHA-1")})
    }
}
