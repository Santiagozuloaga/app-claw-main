package com.example.clawcode.core

/**
 * Regla: un tipo de evento existe sólo si alguien lo publica. Estaban definidos `FileOpened`,
 * `FileParsed`, `ModelDownloadStarted` y `PluginTriggered` sin un solo emisor, y dos de ellos
 * nombraban capacidades que la app no tiene (nadie abre ni analiza el archivo adjunto, no hay
 * plugins). El arnes VerifyEventBus lo comprueba barriendo el árbol de la app.
 */
sealed class AppEvent {
    // Conversacion: los publica ClawEngine en cada turno. Nadie los consume todavia; viajan por
    // el bus y se pierden si no hay suscriptor, igual que el resto.
    data class UserMessageSent(val message: String) : AppEvent()
    data class ClawMessageGenerated(val message: String) : AppEvent()

    // Modelos y sistema: los consume WidgetEventBridge para redibujar el widget del launcher.
    data class ModelChanged(val modelName: String) : AppEvent()
    data class HardwareStatusUpdated(val battery: Int, val isCharging: Boolean) : AppEvent()
}
