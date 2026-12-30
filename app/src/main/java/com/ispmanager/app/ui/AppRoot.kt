package com.ispmanager.app.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxSize
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import kotlinx.coroutines.launch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.animation.togetherWith
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ispmanager.app.data.Lang
import com.ispmanager.app.data.tr

sealed interface Screen {
    data object Home : Screen
    data object LocalSnmp : Screen
    /** Broadband: subscribers, speeds, payments, sales and the network, as tabs. */
    data object List : Screen
    data object Hotspot : Screen
    data object Addons : Screen
    data object Alerts : Screen
    data object Settings : Screen
    data class Detail(val id: String) : Screen
    data class Form(val id: String?) : Screen
    data class SectorDetail(val id: String) : Screen
    data class SectorForm(val id: String?) : Screen
    data object DishTools : Screen
    data object RouterSettings : Screen
    data object Activity : Screen
    data object ApiGuide : Screen
    data object AddRouter : Screen
    data object Routers : Screen
    data class RouterScript(val id: Int) : Screen
    /** First-time router setup done by the app itself. */
    data object SetupWizard : Screen
    data object ServerBackups : Screen
}

@Composable
fun AppRoot(vm: AppViewModel = viewModel()) {
    val connections by vm.connections.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(androidx.compose.ui.platform.LocalConfiguration.current.locales) {
        vm.refreshLanguage()
    }
    val language by vm.language.collectAsStateWithLifecycle()
    val themeSetting by vm.theme.collectAsStateWithLifecycle()
    val fontSetting by vm.fontSize.collectAsStateWithLifecycle()
    val lockEnabled by vm.lockEnabled.collectAsStateWithLifecycle()
    var screen by remember {
        mutableStateOf<Screen>(
            when {
                connections.isEmpty() -> Screen.SetupWizard
                else -> Screen.Home
            }
        )
    }
    var bbTab by remember { mutableStateOf(0) }
    var netTab by remember { mutableStateOf(0) }
    var locked by remember { mutableStateOf(lockEnabled) }

    // Lock again when the app was in the background for a while.
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, lockEnabled) {
        var stoppedAt = 0L
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_STOP) stoppedAt = System.currentTimeMillis()
            if (e == Lifecycle.Event.ON_START && lockEnabled && stoppedAt > 0 &&
                System.currentTimeMillis() - stoppedAt > 30_000
            ) locked = true
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    // Hide the app in the recent-apps list while the lock is on.
    val context = LocalContext.current
    DisposableEffect(lockEnabled) {
        val window = (context as? android.app.Activity)?.window
        if (lockEnabled) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { }
    }

    val dark = when (themeSetting) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
    val factor = when (fontSetting) { 0 -> 0.9f; 2 -> 1.15f; else -> 1f }
    val direction = if (language == Lang.AR) LayoutDirection.Rtl else LayoutDirection.Ltr
    val base = LocalDensity.current

    CompositionLocalProvider(
        LocalLang provides language,
        LocalLayoutDirection provides direction,
        LocalDensity provides Density(base.density, base.fontScale * factor)
    ) {
        // Re-create the screens when language or theme change so every text and color is read again.
        key(language, dark, fontSetting) {
            IspTheme(dark) {
                if (locked && lockEnabled) {
                    LockScreen(onUnlocked = { locked = false })
                } else {
                    var checking by remember {mutableStateOf(connections.isEmpty())}
                    AccountSync(vm,screen==Screen.Settings)
                    RestoreRouters(vm,connections,{checking=false}) {
                        if(screen==Screen.SetupWizard)screen=Screen.Home
                    }
                    if(checking){
                        Box(Modifier.fillMaxSize(),contentAlignment=androidx.compose.ui.Alignment.Center){
                            androidx.compose.material3.CircularProgressIndicator()
                        }
                    } else {
                        RouteMonitor(vm)
                        Box(Modifier.fillMaxSize()){
                            Content(vm, screen, { screen = it }, bbTab, { bbTab = it }, netTab, { netTab = it })
                            SshApprovalDialog(vm)
                            val support=LocalSupport.current
                            support.first?.let {SupportCorner(it,support.second)}
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Content(vm: AppViewModel, screen: Screen, go: (Screen) -> Unit, bbTab: Int, setBbTab: (Int) -> Unit, netTab: Int, setNetTab: (Int) -> Unit) {
    val snackbar = remember { SnackbarHostState() }
    val message by vm.message.collectAsStateWithLifecycle()
    val sectors by vm.sectors.collectAsStateWithLifecycle()
    val dishes by vm.dishes.collectAsStateWithLifecycle()
    val noRouter = vm.connections.collectAsStateWithLifecycle().value.isEmpty()

    // The snackbar runs in its own scope: clearing the message must not cancel the one being shown.
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(message) {
        message?.let {
            if(it.contains("Coroutine was cancelled",true) || it.contains("CancellationException")){
                vm.message.value=null
                return@LaunchedEffect
            }
            val pendingUndo=vm.undo.value
            val canUndo = pendingUndo != null
            vm.message.value = null
            scope.launch {
                val result = snackbar.showSnackbar(
                    it,
                    actionLabel = if (canUndo) tr("Undo") else null,
                    duration = if (canUndo) SnackbarDuration.Long else SnackbarDuration.Short
                )
                if(pendingUndo!=null && vm.undo.value===pendingUndo){
                    if (result == SnackbarResult.ActionPerformed) vm.undoLast() else vm.dismissUndo()
                }
            }
        }
    }

    val isTab = screen is Screen.Home || screen is Screen.List || screen is Screen.Hotspot ||
        screen is Screen.Addons || screen is Screen.Alerts || screen is Screen.Settings
    val incidents = sectors.count { it.isDown } + dishes.count { it.isDown }

    BackHandler(enabled = screen !is Screen.Home && !(screen is Screen.SetupWizard && noRouter)) {
        go(
            when (val s = screen) {
                is Screen.Form -> if (s.id != null) Screen.Detail(s.id) else Screen.List
                is Screen.SectorForm -> if (s.id != null) Screen.SectorDetail(s.id) else Screen.List
                is Screen.SectorDetail -> Screen.List
                Screen.DishTools, Screen.LocalSnmp -> Screen.List
                is Screen.Detail -> Screen.List
                is Screen.RouterScript -> Screen.Routers
                Screen.RouterSettings, Screen.Activity, Screen.ApiGuide, Screen.AddRouter, Screen.Routers, Screen.SetupWizard, Screen.ServerBackups -> Screen.Settings
                else -> Screen.Home
            }
        )
    }

    Scaffold(
        containerColor = Ui.Page,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (isTab) {
                NavigationBar(
                    containerColor = Ui.Card,
                    tonalElevation = 0.dp
                ) {
                    TabItem(screen is Screen.Home, Icons.Filled.Home, "Dashboard") { go(Screen.Home) }
                    TabItem(screen is Screen.List && bbTab!=4, Icons.Filled.People, "Broadband") { setBbTab(0);go(Screen.List) }
                    TabItem(screen is Screen.Hotspot, Icons.Filled.Wifi, "Hotspot") { go(Screen.Hotspot) }
                    TabItem(screen is Screen.List && bbTab==4, Icons.Filled.Router, "Network") { setBbTab(4);go(Screen.List) }
                    TabItem(screen is Screen.Settings || screen is Screen.Addons, Icons.Filled.Settings, phrase("المزيد","More")) { go(Screen.Settings) }
                }
            }
        }
    ) { padding ->
        val holder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
        androidx.compose.animation.AnimatedContent(
            targetState = screen,
            modifier = Modifier.padding(padding),
            transitionSpec = {
                androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(180)).togetherWith(
                    androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120))
                )
            },
            label = "screen"
        ) { target ->
          // Each screen keeps its scroll position and typed text while you visit another one.
          holder.SaveableStateProvider(target.toString()) {
            when (val s = target) {
                Screen.Home -> DashboardScreen(
                    vm,
                    onOpenClients = { setBbTab(0); go(Screen.List) },
                    onOpenSub = { go(Screen.Detail(it)) },
                    onOpenSector = { setBbTab(4); setNetTab(0); go(Screen.SectorDetail(it)) },
                    onAdd = { go(Screen.Form(null)) },
                    onOpenAlerts = { vm.refreshEvents(); go(Screen.Alerts) },
                    onOpenSettings = { go(Screen.Settings) },
                    onOpenHotspot = { go(Screen.Hotspot) },
                    onOpenSales = { setBbTab(3); go(Screen.List) }
                )
                Screen.LocalSnmp -> LocalSnmpScreen(vm, onBack = { go(Screen.List) })
                Screen.List -> BroadbandScreen(
                    vm, bbTab, setBbTab, netTab, setNetTab,
                    onOpenSub = { go(Screen.Detail(it)) },
                    onAdd = { go(Screen.Form(null)) },
                    onOpenSector = { go(Screen.SectorDetail(it)) },
                    onAddSector = { go(Screen.SectorForm(null)) },
                    onOpenDishTools = { go(Screen.DishTools) },
                    onOpenSnmp = { go(Screen.LocalSnmp) }
                )
                Screen.Hotspot -> HotspotScreen(vm)
                Screen.Addons -> AddonsScreen(vm)
                Screen.Alerts -> AlertsScreen(
                    vm,
                    onOpenSector = { setBbTab(4); setNetTab(0); go(Screen.SectorDetail(it)) },
                    onOpenSub = { go(Screen.Detail(it)) },
                    onOpenTools = { go(Screen.Settings) }
                )
                Screen.DishTools -> DishToolsScreen(
                    vm, onBack = { go(Screen.List) },
                    onOpenSector = { go(Screen.SectorDetail(it)) }
                )
                Screen.Settings -> SettingsScreen(
                    vm,
                    onRouter = { go(Screen.RouterSettings) },
                    onSetupWizard = { go(Screen.SetupWizard) },
                    onActivity = { go(Screen.Activity) },
                    onAddons = { go(Screen.Addons) },
                    onAddRouter = { go(Screen.AddRouter) },
                    onRouters = { go(Screen.Routers) },
                    onServerBackups = { go(Screen.ServerBackups) }
                )
                is Screen.Detail -> DetailScreen(
                    vm, s.id,
                    onBack = { go(Screen.List) },
                    onEdit = { go(Screen.Form(s.id)) }
                )
                is Screen.Form -> FormScreen(
                    vm, s.id,
                    onBack = { go(if (s.id != null) Screen.Detail(s.id) else Screen.List) },
                    onSaved = { go(if (s.id != null) Screen.Detail(s.id) else Screen.List) },
                    presetSector = null
                )
                is Screen.SectorDetail -> SectorDetailScreen(
                    vm, s.id,
                    onBack = { go(Screen.List) },
                    onEdit = { go(Screen.SectorForm(s.id)) },
                    onOpenSub = { go(Screen.Detail(it)) }
                )
                is Screen.SectorForm -> SectorFormScreen(
                    vm, s.id,
                    onBack = { go(if (s.id != null) Screen.SectorDetail(s.id) else Screen.List) },
                    onSaved = { go(if (s.id != null) Screen.SectorDetail(s.id) else Screen.List) }
                )
                Screen.RouterSettings -> RouterScreen(
                    vm,
                    onConnected = { go(Screen.Home) },
                    onBack = { go(if (noRouter) Screen.SetupWizard else Screen.Settings) }
                )
                Screen.SetupWizard -> SetupWizardScreen(
                    vm,
                    onDone = { go(Screen.Home) },
                    onManual = { go(Screen.RouterSettings) },
                    onWinBox = { go(Screen.AddRouter) }
                )
                Screen.Activity -> ActivityScreen(vm, onBack = { go(Screen.Settings) })
                Screen.ApiGuide -> ApiGuideScreen(onBack = { go(Screen.Settings) })
                Screen.AddRouter -> AddRouterScreen(onDone = { go(Screen.Routers) })
                Screen.ServerBackups -> ServerBackupsScreen(vm=vm,onBack = { go(Screen.Settings) })
                Screen.Routers -> RoutersScreen(
                    onBack = { go(Screen.Settings) },
                    onAdd = { go(Screen.AddRouter) },
                    onScript = { go(Screen.RouterScript(it)) }
                )
                is Screen.RouterScript -> RouterScriptScreen(s.id, onBack = { go(Screen.Routers) })
            }
          }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.TabItem(
    selected: Boolean,
    icon: ImageVector,
    label: String,
    badge: Int = 0,
    onClick: () -> Unit
) {
    NavigationBarItem(
        selected = selected,
        onClick = onClick,
        icon = {
            if (badge > 0) BadgedBox(badge = { Badge { androidx.compose.material3.Text(badge.toString()) } }) { Icon(icon, contentDescription = null) }
            else Icon(icon, contentDescription = null)
        },
        label = { Text(label, fontSize = 10.sp, maxLines = 1) },
        colors = NavigationBarItemDefaults.colors(
            selectedIconColor = Ui.Primary,
            selectedTextColor = Ui.Primary,
            indicatorColor = if (Ui.dark) Color(0xFF1A3A80) else Color(0xFFE6EEFF),
            unselectedIconColor = Ui.Muted,
            unselectedTextColor = Ui.Muted
        )
    )
}


/** Explicit identity approval; no read/write is replayed when a key is approved. */
@Composable
private fun SshApprovalDialog(vm:AppViewModel){
    val requests by vm.sshApprovals.collectAsStateWithLifecycle()
    val batch=com.ispmanager.app.data.batchApprovals(requests)
    if(batch.size>1){
        androidx.compose.material3.AlertDialog(
            onDismissRequest={vm.resolveSshApprovals(batch,false)},
            title={Text(phrase("تحقق من هوية ${batch.size} أجهزة","Verify ${batch.size} SSH devices"))},
            text={androidx.compose.foundation.layout.Column(verticalArrangement=androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)){
                Text(phrase("راجع العناوين والبصمات. لم تُرسل كلمة المرور. وافق فقط إذا كنت تثق بهذه الشبكة.","Review the addresses and fingerprints. No password was sent. Approve only on a network you trust."))
                if(batch.any{it.legacy})Text(phrase("الأجهزة المعلّمة «تشفير قديم» سيُسمح لها بخوارزميات أضعف.","Devices marked legacy will be allowed weaker algorithms."),color=Ui.Warn)
                androidx.compose.foundation.lazy.LazyColumn(androidx.compose.ui.Modifier.heightIn(max=280.dp)){
                    items(batch.size){i->
                        val c=batch[i]
                        Text(c.host+":"+c.port+"  "+(if(c.legacy)phrase("تشفير قديم","legacy") else c.fingerprint.orEmpty()),fontSize=12.sp)
                    }
                }
            }},
            confirmButton={androidx.compose.material3.TextButton(onClick={vm.resolveSshApprovals(batch,true)}){Text(phrase("أوافق على الكل (${batch.size})","Approve all (${batch.size})"))}},
            dismissButton={androidx.compose.material3.TextButton(onClick={vm.resolveSshApprovals(batch,false)}){Text("Cancel")}}
        )
        return
    }
    val candidate=requests.firstOrNull() ?: return
    androidx.compose.material3.AlertDialog(
        onDismissRequest={vm.resolveSshApproval(candidate,false)},
        title={Text(if(candidate.legacy)phrase("توافق SSH القديم","Legacy SSH compatibility") else phrase("تحقق من هوية جهاز SSH","Verify SSH device identity"))},
        text={androidx.compose.foundation.layout.Column(verticalArrangement=androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)){
            Text(candidate.host+":"+candidate.port)
            if(candidate.legacy){
                Text(phrase("الجهاز لا يدعم الخوارزميات الحديثة. السماح بالخوارزميات القديمة يضعف التشفير، ويقتصر على هذا العنوان الخاص والمنفذ. ستظل بصمة المفتاح مطلوبة.","This device cannot negotiate modern SSH. Allowing legacy algorithms weakens encryption, is limited to this private address and port, and still requires host-key verification."),color=Ui.Warn)
            }else{
                candidate.previous?.let{Text(phrase("البصمة السابقة: ","Previous fingerprint: ")+it,color=Ui.Warn)}
                Text(candidate.fingerprint.orEmpty())
                Text(phrase("طابق البصمة مع الجهاز عبر قناة موثوقة قبل الموافقة. لم تُرسل كلمة المرور.","Compare this fingerprint with the device using a trusted source. No password was sent."))
            }
        }},
        confirmButton={androidx.compose.material3.TextButton(onClick={vm.resolveSshApproval(candidate,true)}){Text(if(candidate.legacy)phrase("أوافق على التوافق القديم","Allow legacy compatibility") else phrase("تحققت من البصمة","I verified the fingerprint"))}},
        dismissButton={androidx.compose.material3.TextButton(onClick={vm.resolveSshApproval(candidate,false)}){Text("Cancel")}}
    )
}
