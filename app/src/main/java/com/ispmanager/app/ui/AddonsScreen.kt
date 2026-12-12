package com.ispmanager.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Add-ons: extra rules the app can put on the router, each one switched on and off on its own.
 * "Open speed for everyone" works now. The others are listed so the section shows what is coming,
 * and they stay inactive until they are built and tested on a real router.
 */
@Composable
fun AddonsScreen(vm: AppViewModel) {
    Column(Modifier.fillMaxSize()) {
        Bar("Add-ons")
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            FreeAllCard(vm)
            SectionCard("Exempt WhatsApp from the speed limit") {
                Text("Coming soon", color = Ui.Warn, fontSize = 12.sp)
                Text("WhatsApp traffic will not count against the package speed.", color = Ui.Muted, fontSize = 12.sp)
            }
            SectionCard("Exempt PUBG Mobile from the speed limit") {
                Text("Coming soon", color = Ui.Warn, fontSize = 12.sp)
                Text("PUBG Mobile traffic will not count against the package speed.", color = Ui.Muted, fontSize = 12.sp)
            }
            SectionCard("Block internet sharing from the hotspot") {
                Text("Coming soon", color = Ui.Warn, fontSize = 12.sp)
                Text("Stops a phone from sharing a hotspot card with other devices.", color = Ui.Muted, fontSize = 12.sp)
            }
        }
    }
}
