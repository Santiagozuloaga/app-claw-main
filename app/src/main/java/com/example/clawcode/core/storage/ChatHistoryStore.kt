package com.example.clawcode.core.storage

import android.content.Context
import com.example.clawcode.data.model.ChatMessage
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * El historial visible del chat vivía sólo en memoria: al morir el proceso (o al rotar con
 * `configChanges` sin cubrir) la conversación desaparecía y el siguiente turno perdía el
 * contexto real. Se guarda en SharedPreferences, sin añadir una base de datos.
 *
 * Sólo se guardan los turnos de usuario y del agente ([CHAT_SENDERS_CONSERVADOS]); los mensajes de
 * sistema/semilla se regeneran al arrancar, y el límite evita crecer sin fin en un archivo de
 * preferencias. El lector es `ClawEngine.init`, que hace
 * `filter { it.sender == "USER" || it.sender == "JARVIS" }`: un registro con otro remitente escrito
 * aquí sería tirado al leer, o sea espacio que nadie lee. Por eso [save] filtra en el borde de
 * escritura y [load] cuenta lo que no pudo devolver en lugar de descartarlo en silencio
 * (ver [registrosDescartados]).
 */
interface ChatHistoryStore {
    fun load(): List<ChatMessage>
    fun save(messages: List<ChatMessage>)

    /** Quita el historial guardado. Borrar una conversación sin esto dejaría los textos en disco. */
    fun borrar()

    /**
     * Registros que la última [load] no pudo devolver (campo obligatorio ausente, o remitente que el
     * motor no lee). 0 = no se perdió ninguno. Sin este contador un `load()` sobre un blob corrupto
     * se veía exactamente igual que un historial vacío.
     */
    fun registrosDescartados(): Int = 0
}

/** Remitentes que sobreviven a un reinicio porque el motor los vuelve a leer al cargar. */
val CHAT_SENDERS_CONSERVADOS = setOf("USER", "JARVIS")

class InMemoryChatHistoryStore : ChatHistoryStore {

    private var guardado: List<ChatMessage> = emptyList()

    override fun load(): List<ChatMessage> = guardado

    override fun save(messages: List<ChatMessage>) {
        guardado = messages
    }

    override fun borrar() {
        guardado = emptyList()
    }
}

class PrefsChatHistoryStore(
    context: Context,
    // Cada conversación guarda su hilo bajo su propia clave; "mensajes" es la del hilo único de antes.
    private val clave: String = "mensajes"
) : ChatHistoryStore {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private var descartados = 0

    override fun registrosDescartados(): Int = descartados

    override fun borrar() {
        prefs.edit().remove(clave).apply()
    }

    override fun load(): List<ChatMessage> {
        val crudo = prefs.getString(clave, null)
        if (crudo == null || crudo.isBlank()) {
            descartados = 0
            return emptyList()
        }
        val recuperados = mutableListOf<ChatMessage>()
        var perdidos = 0
        crudo.split(CAMPO).forEach { linea ->
            val mensaje = decodificarLinea(linea)
            if (mensaje == null) perdidos++ else recuperados.add(mensaje)
        }
        descartados = perdidos
        return recuperados
    }

    override fun save(messages: List<ChatMessage>) {
        // El recorte de MAX_MENSAJES se aplica DESPUÉS de filtrar. Antes contaba también los turnos
        // de sistema que el motor produce (MODEL_INFERENCE, INTENT_RESOLVER, VOICE_STT_INBOUND,
        // OpenClawBridge, ...), que se escribían y se tiraban al leer: 60 registros guardados podían
        // ser muchos menos turnos recuperables, y la conversación sobrevivía más corta de lo que la
        // pantalla daba a entender.
        val recuperables = messages.filter { it.sender in CHAT_SENDERS_CONSERVADOS }
        val recortado = recuperables.asReversed().take(MAX_MENSAJES).reversed()
        prefs.edit().putString(clave, recortado.joinToString(CAMPO) { codificarLinea(it) }).apply()
    }

    private fun codificarLinea(mensaje: ChatMessage): String = listOf(
        mensaje.id,
        mensaje.sender,
        mensaje.text,
        mensaje.timestamp,
        mensaje.attachedFile.orEmpty(),
        mensaje.attachedImageUri.orEmpty(),
        mensaje.isActionExecuted.toString(),
        mensaje.actionExecutedName.orEmpty()
    ).joinToString(SEPARDOR) { URLEncoder.encode(it, "UTF-8") }

    private fun decodificarLinea(linea: String): ChatMessage? {
        val partes = linea.split(SEPARDOR).map { decodificar(it) }
        // Un registro escrito por [codificarLinea] trae siempre 8 campos, pero exigir los 8 hacía
        // invisible cualquier otro caso: una cola truncada (proceso muerto en mitad del `apply()`) o
        // un blob de otra versión se descartaba sin dejar rastro. Los 4 primeros campos son los
        // únicos obligatorios; los 4 restantes tienen valor por defecto en ChatMessage.
        if (partes.size < CAMPOS_OBLIGATORIOS) return null
        fun campo(indice: Int): String = partes.getOrElse(indice) { "" }
        val mensaje = ChatMessage(
            id = campo(0),
            sender = campo(1),
            text = campo(2),
            timestamp = campo(3),
            attachedFile = campo(4).ifBlank { null },
            attachedImageUri = campo(5).ifBlank { null },
            isActionExecuted = campo(6).toBoolean(),
            actionExecutedName = campo(7).ifBlank { null }
        )
        // Un remitente que el motor no lee es un turno que se perdería al cargar, así que aquí
        // tampoco se devuelve: se cuenta como descartado.
        return if (mensaje.sender in CHAT_SENDERS_CONSERVADOS) mensaje else null
    }

    private fun decodificar(valor: String): String =
        runCatching { URLDecoder.decode(valor, "UTF-8") }.getOrElse { valor }

    private companion object {
        const val PREFS_NAME = "claw_chat_history"
        const val SEPARDOR = "|"
        const val CAMPO = "\u0001"
        const val MAX_MENSAJES = 60

        /** id | sender | text | timestamp: lo mínimo para reconstruir un turno. */
        const val CAMPOS_OBLIGATORIOS = 4
    }
}
