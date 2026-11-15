package com.ispmanager.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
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
    data class Form(val id: String?) : Screen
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

    BackHandler(enabled = screen is Screen.Detail || screen is Screen.Form) {
        val s = screen
        screen = if (s is Screen.Form && s.id != null) Screen.Detail(s.id) else Screen.List
    }

    val showTabs = screen is Screen.List || screen is Screen.Speeds || screen is Screen.RouterSettings

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (showTabs) {
                NavigationBar {
                    NavigationBarItem(
                        selected = screen is Screen.List,
                        onClick = { screen = Screen.List },
                        icon = { Icon(Icons.Filled.Home, contentDescription = null) },
                        label = { Text("Clients") }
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
                    onBack = { screen = if (s.id != null) Screen.Detail(s.id) else Screen.List },
                    onSaved = { screen = if (s.id != null) Screen.Detail(s.id) else Screen.List }
                )
                Screen.Speeds -> SpeedsScreen(vm)
                Screen.RouterSettings -> RouterScreen(vm, onConnected = { screen = Screen.List })
            }
        }
    }
}
