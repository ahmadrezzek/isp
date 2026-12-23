package com.ispmanager.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

/** Only for display polling. User-initiated writes and the background monitor have their own lifetime. */
@Composable
internal fun VisibleUpdates(vararg keys:Any?, block:suspend ()->Unit){
    val owner=LocalLifecycleOwner.current
    LaunchedEffect(owner,*keys){
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED){ block() }
    }
}
