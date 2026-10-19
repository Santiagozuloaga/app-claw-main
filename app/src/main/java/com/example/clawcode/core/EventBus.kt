package com.example.clawcode.core

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Event Bus centralizado. Publica el motor ([com.example.clawcode.engine.ClawEngine]); hoy tiene un
 * unico suscriptor, [WidgetEventBridge], que refresca el widget del launcher.
 *
 * Los demas eventos declarados se emiten pero no los escucha nadie: son puntos de extension, no
 * funcionalidad. Antes de decir que una pantalla "reacciona al bus" hay que comprobar que alguien
 * la colecta (ver `tools/verify-offsdk/VerifyEventBus.kt`).
 */
object EventBus {
    private val _events = MutableSharedFlow<AppEvent>(extraBufferCapacity = 10)
    val events: SharedFlow<AppEvent> = _events.asSharedFlow()

    suspend fun publish(event: AppEvent) {
        _events.emit(event)
    }
    
    fun tryPublish(event: AppEvent) {
        _events.tryEmit(event)
    }
}
