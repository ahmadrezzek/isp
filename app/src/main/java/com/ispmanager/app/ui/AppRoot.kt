package com.ispmanager.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachMoney
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

sealed interface Screen {
    data object List : Screen
    data class Detail(val id: String) : Screen
    data class Form(val id: String?, val sector: Int? = null) : Screen
    data object Sectors : Screen
    data class SectorDetail(val id: String) : Screen
    data class SectorForm(val id: String?) : Screen
    data object Alerts : Screen
    data object Payments : Screen
    data object More : Screen
    data object Ports : Screen
    data object Tools : Screen
    data object Speeds : Screen
    data object RouterSettings : Screen
}

@Composable
fun AppRoot(vm: AppViewModel = viewModel()) {
    val connections by vm.connections.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    var screen by remember {
        mutableStateOf<Screen>(if (connections.isEmpty()) Screen.RouterSettings else Screen.List)
    }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            vm.message.value = null
        }
    }

    val isTab = screen is Screen.List || screen is Screen.Sectors || screen is Screen.Alerts ||
        screen is Screen.Payments || screen is Screen.More

    BackHandler(enabled = !isTab) {
        screen = when (val s = screen) {
            is Screen.Form -> when {
                s.id != null -> Screen.Detail(s.id)
                s.sector != null -> Screen.Sectors
                else -> Screen.List
            }
            is Screen.SectorForm -> if (s.id != null) Screen.SectorDetail(s.id) else Screen.Sectors
            is Screen.SectorDetail -> Screen.Sectors
            Screen.Ports, Screen.Tools, Screen.Speeds, Screen.RouterSettings -> Screen.More
            else -> Screen.List
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (isTab) {
                NavigationBar {
                    NavigationBarItem(
                        selected = screen is Screen.List,
                        onClick = { screen = Screen.List },
                        icon = { Icon(Icons.Filled.Home, contentDescription = null) },
                        label = { Text("Clients") }
                    )
                    NavigationBarItem(
                        selected = screen is Screen.Sectors,
                        onClick = { screen = Screen.Sectors },
                        icon = { Icon(Icons.Filled.Wifi, contentDescription = null) },
                        label = { Text("Sectors") }
                    )
                    NavigationBarItem(
                        selected = screen is Screen.Alerts,
                        onClick = {
                            vm.refreshEvents()
                            screen = Screen.Alerts
                        },
                        icon = { Icon(Icons.Filled.Notifications, contentDescription = null) },
                        label = { Text("Alerts") }
                    )
                    NavigationBarItem(
                        selected = screen is Screen.Payments,
                        onClick = { screen = Screen.Payments },
                        icon = { Icon(Icons.Filled.AttachMoney, contentDescription = null) },
                        label = { Text("Payments") }
                    )
                    NavigationBarItem(
                        selected = screen is Screen.More,
                        onClick = { screen = Screen.More },
                        icon = { Icon(Icons.Filled.MoreHoriz, contentDescription = null) },
                        label = { Text("More") }
                    )
                }
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding)) {
            when (val s = screen) {
                Screen.List -> SubscribersScreen(
                    vm,
                    onOpen = { screen = Screen.Detail(it) },
                    onAdd = { screen = Screen.Form(null) }
                )
                is Screen.Detail -> DetailScreen(
                    vm, s.id,
                    onBack = { screen = Screen.List },
                    onEdit = { screen = Screen.Form(s.id) }
                )
                is Screen.Form -> FormScreen(
                    vm, s.id,
                    onBack = {
                        screen = when {
                            s.id != null -> Screen.Detail(s.id)
                            s.sector != null -> Screen.Sectors
                            else -> Screen.List
                        }
                    },
                    onSaved = {
                        screen = when {
                            s.id != null -> Screen.Detail(s.id)
                            s.sector != null -> Screen.Sectors
                            else -> Screen.List
                        }
                    },
                    presetSector = s.sector
                )
                Screen.Sectors -> SectorsScreen(
                    vm,
                    onOpen = { screen = Screen.SectorDetail(it) },
                    onAdd = { screen = Screen.SectorForm(null) }
                )
                is Screen.SectorDetail -> SectorDetailScreen(
                    vm, s.id,
                    onBack = { screen = Screen.Sectors },
                    onEdit = { screen = Screen.SectorForm(s.id) },
                    onOpenSub = { screen = Screen.Detail(it) },
                    onAddSub = { screen = Screen.Form(null, it) }
                )
                is Screen.SectorForm -> SectorFormScreen(
                    vm, s.id,
                    onBack = { screen = if (s.id != null) Screen.SectorDetail(s.id) else Screen.Sectors },
                    onSaved = { screen = if (s.id != null) Screen.SectorDetail(s.id) else Screen.Sectors }
                )
                Screen.Alerts -> AlertsScreen(
                    vm,
                    onOpenSector = { screen = Screen.SectorDetail(it) },
                    onOpenSub = { screen = Screen.Detail(it) },
                    onOpenTools = { screen = Screen.Tools }
                )
                Screen.Payments -> PaymentsScreen(vm, onOpenSub = { screen = Screen.Detail(it) })
                Screen.More -> MoreScreen(
                    onPorts = { screen = Screen.Ports },
                    onSpeeds = { screen = Screen.Speeds },
                    onRouter = { screen = Screen.RouterSettings },
                    onTools = { screen = Screen.Tools }
                )
                Screen.Ports -> PortsScreen(vm, onBack = { screen = Screen.More })
                Screen.Tools -> ToolsScreen(vm, onBack = { screen = Screen.More })
                Screen.Speeds -> SpeedsScreen(vm, onBack = { screen = Screen.More })
                Screen.RouterSettings -> RouterScreen(
                    vm,
                    onConnected = { screen = Screen.List },
                    onBack = { screen = Screen.More }
                )
            }
        }
    }
}
