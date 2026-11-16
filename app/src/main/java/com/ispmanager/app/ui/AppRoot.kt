package com.ispmanager.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachMoney
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.SettingsEthernet
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ispmanager.app.data.Lang

sealed interface Screen {
    data object Home : Screen
    data object List : Screen
    data class Detail(val id: String) : Screen
    data class Form(val id: String?) : Screen
    data object Sectors : Screen
    data class SectorDetail(val id: String) : Screen
    data class SectorForm(val id: String?) : Screen
    data object Alerts : Screen
    data object Payments : Screen
    data object Ports : Screen
    data object Settings : Screen
    data object Speeds : Screen
    data object RouterSettings : Screen
}

@Composable
fun AppRoot(vm: AppViewModel = viewModel()) {
    val connections by vm.connections.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val language by vm.language.collectAsStateWithLifecycle()
    var screen by remember {
        mutableStateOf<Screen>(if (connections.isEmpty()) Screen.RouterSettings else Screen.Home)
    }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            vm.message.value = null
        }
    }

    val direction = if (language == Lang.AR) LayoutDirection.Rtl else LayoutDirection.Ltr
    CompositionLocalProvider(LocalLang provides language, LocalLayoutDirection provides direction) {
        // Re-create the screens when the language changes so every text is read again.
        key(language) { Content(vm, screen, { screen = it }, snackbar) }
    }
}

@Composable
private fun Content(vm: AppViewModel, screen: Screen, go: (Screen) -> Unit, snackbar: SnackbarHostState) {
    val isTab = screen is Screen.Home || screen is Screen.List || screen is Screen.Sectors ||
        screen is Screen.Ports || screen is Screen.Alerts || screen is Screen.Payments

    BackHandler(enabled = screen !is Screen.Home) {
        go(
            when (val s = screen) {
                is Screen.Form -> if (s.id != null) Screen.Detail(s.id) else Screen.List
                is Screen.SectorForm -> if (s.id != null) Screen.SectorDetail(s.id) else Screen.Sectors
                is Screen.SectorDetail -> Screen.Sectors
                is Screen.Detail -> Screen.List
                Screen.Speeds, Screen.RouterSettings -> Screen.Settings
                else -> Screen.Home
            }
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (isTab) {
                NavigationBar {
                    TabItem(screen is Screen.Home, Icons.Filled.Home, "Home") { go(Screen.Home) }
                    TabItem(screen is Screen.List, Icons.Filled.People, "Clients") { go(Screen.List) }
                    TabItem(screen is Screen.Sectors, Icons.Filled.Wifi, "Sectors") { go(Screen.Sectors) }
                    TabItem(screen is Screen.Ports, Icons.Filled.SettingsEthernet, "Ports") { go(Screen.Ports) }
                    TabItem(screen is Screen.Alerts, Icons.Filled.Notifications, "Alerts") {
                        vm.refreshEvents()
                        go(Screen.Alerts)
                    }
                    TabItem(screen is Screen.Payments, Icons.Filled.AttachMoney, "Payments") { go(Screen.Payments) }
                }
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding)) {
            when (val s = screen) {
                Screen.Home -> DashboardScreen(
                    vm,
                    onOpenClients = { go(Screen.List) },
                    onOpenSub = { go(Screen.Detail(it)) },
                    onOpenSector = { go(Screen.SectorDetail(it)) },
                    onAdd = { go(Screen.Form(null)) },
                    onOpenAlerts = { go(Screen.Alerts) },
                    onOpenSettings = { go(Screen.Settings) }
                )
                Screen.List -> SubscribersScreen(
                    vm,
                    onOpen = { go(Screen.Detail(it)) },
                    onAdd = { go(Screen.Form(null)) }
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
                Screen.Sectors -> SectorsScreen(
                    vm,
                    onOpen = { go(Screen.SectorDetail(it)) },
                    onAdd = { go(Screen.SectorForm(null)) }
                )
                is Screen.SectorDetail -> SectorDetailScreen(
                    vm, s.id,
                    onBack = { go(Screen.Sectors) },
                    onEdit = { go(Screen.SectorForm(s.id)) },
                    onOpenSub = { go(Screen.Detail(it)) }
                )
                is Screen.SectorForm -> SectorFormScreen(
                    vm, s.id,
                    onBack = { go(if (s.id != null) Screen.SectorDetail(s.id) else Screen.Sectors) },
                    onSaved = { go(if (s.id != null) Screen.SectorDetail(s.id) else Screen.Sectors) }
                )
                Screen.Alerts -> AlertsScreen(
                    vm,
                    onOpenSector = { go(Screen.SectorDetail(it)) },
                    onOpenSub = { go(Screen.Detail(it)) },
                    onOpenTools = { go(Screen.Settings) }
                )
                Screen.Payments -> PaymentsScreen(vm, onOpenSub = { go(Screen.Detail(it)) })
                Screen.Ports -> PortsScreen(vm)
                Screen.Settings -> Column2(vm, go)
                Screen.Speeds -> SpeedsScreen(vm, onBack = { go(Screen.Settings) })
                Screen.RouterSettings -> RouterScreen(
                    vm,
                    onConnected = { go(Screen.Home) },
                    onBack = { go(Screen.Settings) }
                )
            }
        }
    }
}

@Composable
private fun Column2(vm: AppViewModel, go: (Screen) -> Unit) {
    androidx.compose.foundation.layout.Column {
        Bar("Settings", onBack = { go(Screen.Home) })
        SettingsScreen(vm, onRouter = { go(Screen.RouterSettings) }, onSpeeds = { go(Screen.Speeds) })
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.TabItem(
    selected: Boolean,
    icon: ImageVector,
    label: String,
    onClick: () -> Unit
) {
    NavigationBarItem(
        selected = selected,
        onClick = onClick,
        icon = { Icon(icon, contentDescription = null) },
        label = { Text(label, fontSize = 10.sp, maxLines = 1) }
    )
}
