package com.example.clawcode.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Primer consumidor real del [EventBus]. El bus llevaba desde el prototipo publicando eventos que
 * nadie escuchaba: `tryPublish` rellenaba un bufer de 10 y lo vaciaba por falta de suscriptores.
 *
 * Aqui se decide que le interesa a cada modulo. El widget del launcher muestra el modelo y el
 * estado del equipo, y hasta ahora solo se redibujaba cuando el sistema lo pedia. Con esto, un
 * cambio de modelo o un nuevo sondeo de telemetria lo actualizan al momento.
 *
 * La accion entra como parametro para que el puente sea comprobable sin Context ni AppWidgetManager.
 */
object WidgetEventBridge {

    fun suscribir(scope: CoroutineScope, refrescarWidget: () -> Unit): Job =
        scope.launch {
            EventBus.events.collect { evento ->
                when (evento) {
                    is AppEvent.HardwareStatusUpdated, is AppEvent.ModelChanged -> refrescarWidget()
                    else -> Unit
                }
            }
        }
}
