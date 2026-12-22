package com.ispmanager.app.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// A completed write remains on the original router. Never replay it on the next one.
internal suspend fun <T> routerBatch(items:List<T>, current:()->Boolean,
    write:suspend (T)->Unit, progress:(Int)->Unit = {}) {
    for ((index,item) in items.withIndex()) {
        currentCoroutineContext().ensureActive()
        if(!current())return
        write(item)
        currentCoroutineContext().ensureActive()
        if(!current())return
        progress(index+1)
    }
}

internal suspend fun <T> routerRead(current:()->Boolean, read:suspend ()->T, publish:(T)->Unit) {
    currentCoroutineContext().ensureActive()
    if(!current())return
    val result=read()
    currentCoroutineContext().ensureActive()
    if(current())publish(result)
}
