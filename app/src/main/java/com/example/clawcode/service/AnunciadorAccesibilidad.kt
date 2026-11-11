package com.example.clawcode.service

import com.example.clawcode.data.model.ChatMessage

/**
 * Regla de qué se anuncia por accesibilidad (tarea #52), separada de la pantalla para que el arnés
 * la pueda ejecutar en vez de sólo leerla.
 *
 * Por qué no hay un AccessibilityService: `announceForAccessibility` está en `android.view.View`, no
 * en `android.accessibilityservice.AccessibilityService` (medido con javap sobre el android.jar de
 * API 35: 0 coincidencias en el servicio, 1 en View). Anunciar contenido propio no necesita servicio,
 * ni permiso, que el usuario habilite nada en Ajustes. Un servicio de accesibilidad aquí sólo
 * serviría para leer o controlar OTRAS aplicaciones, y eso quedó fuera del alcance aprobado.
 *
 * Quién lo oye: sólo un lector de pantalla ya activo (TalkBack u otro). Sin ninguno puesto,
 * `announceForAccessibility` no hace nada y la app no puede decir que "se leyó en voz alta".
 */
object AnunciadorAccesibilidad {

    /**
     * Devuelve `(id, texto)` de la burbuja a anunciar, o null si no toca. Dos reglas que salen del
     * propio comportamiento del chat con stream:
     *  - mientras el runtime está respondiendo (`turnoEnCurso != null`) la burbuja se está escribiendo
     *    token a token: anunciarla daría media respuesta;
     *  - una burbuja se anuncia una sola vez (`ultimoIdAnunciado`), y un texto vacío no es un aviso.
     */
    fun siguienteAnuncio(
        mensajes: List<ChatMessage>,
        turnoEnCurso: Any?,
        ultimoIdAnunciado: String?
    ): Pair<String, String>? {
        if (turnoEnCurso != null) return null
        val ultimo = mensajes.lastOrNull { it.sender == "JARVIS" && it.text.isNotBlank() } ?: return null
        if (ultimo.id == ultimoIdAnunciado) return null
        return ultimo.id to ultimo.text
    }
}
