package com.ispmanager.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachMoney
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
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
    data object Payments : Screen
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

    val isTab = screen is Screen.List || screen is Screen.Sectors || screen is Screen.Payments ||
        screen is Screen.Speeds || screen is Screen.RouterSettings

    BackHandler(enabled = !isTab) {
        screen = when (val s = screen) {
            is Screen.Form -> when {
                s.id != null -> Screen.Detail(s.id)
                s.sector != null -> Screen.Sectors
                else -> Screen.List
            }
            is Screen.SectorForm -> if (s.id != null) Screen.SectorDetail(s.id) else Screen.Sectors
            is Screen.SectorDetail -> Screen.Sectors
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
                        selected = screen is Screen.Payments,
                        onClick = { screen = Screen.Payments },
                        icon = { Icon(Icons.Filled.AttachMoney, contentDescription = null) },
                        label = { Text("Payments") }
                    )
                    NavigationBarItem(
                        selected = screen is Screen.Speeds,
                        onClick = { screen = Screen.Speeds },
                        icon = { Icon(Icons.Filled.Speed, contentDescription = null) },
                        label = { Text("Speeds") }
                    )
                    NavigationBarItem(
                        selected = screen is Screen.RouterSettings,
                        onClick = { screen = Screen.RouterSettings },
                        icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                        label = { Text("Router") }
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
                Screen.Payments -> PaymentsScreen(vm, onOpenSub = { screen = Screen.Detail(it) })
                Screen.Speeds -> SpeedsScreen(vm)
                Screen.RouterSettings -> RouterScreen(vm, onConnected = { screen = Screen.List })
            }
        }
    }
}
