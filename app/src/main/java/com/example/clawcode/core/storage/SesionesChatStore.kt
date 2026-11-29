package com.example.clawcode.core.storage

import android.content.Context
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Una conversación de la pantalla de chat. `modelo` es el selector que el runtime usó en el
 * último turno realmente servido: se guarda por sesión porque D9 pide modelo por conversación,
 * y escribirlo sin haber servido un turno sería inventarlo. Host y proveedor permiten reabrir
 * sesiones de SAGE sin interpretar su etiqueta compuesta como un proveedor.
 */
data class SesionChat(
    val id: String,
    val titulo: String,
    val modelo: String = "",
    val hostUrl: String = "",
    val proveedor: String = ""
)

/**
 * Índice de conversaciones e historial de cada una. Sustituye al hilo único que ocupaba una sola
 * clave de preferencias: [historial] devuelve un almacén por sesión, así que borrar o cambiar de
 * conversación no puede tocar los turnos de las demás.
 */
interface SesionesChatStore {
    fun listar(): List<SesionChat>
    fun guardar(sesiones: List<SesionChat>)
    fun idActiva(): String?
    fun marcarActiva(id: String)
    fun historial(id: String): ChatHistoryStore

    /** Borra el historial de la sesión. Sin esto, cerrar una conversación deja los textos en disco. */
    fun borrarHistorial(id: String)}

class InMemorySesionesChatStore : SesionesChatStore {

    private var sesiones = mutableListOf<SesionChat>()
    private var activa: String? = null
    private val hilos = mutableMapOf<String, InMemoryChatHistoryStore>()

    override fun listar(): List<SesionChat> = sesiones.toList()

    override fun guardar(sesiones: List<SesionChat>) {
        this.sesiones = sesiones.toMutableList()
        // Guardar el índice no puede cambiar la conversación activa: sólo se repara si la guardada
        // ya no existe (la borraron), igual que hace la implementación en preferencias.
        if (activa != null && sesiones.none { it.id == activa }) activa = sesiones.lastOrNull()?.id
    }

    override fun idActiva(): String? = activa

    override fun marcarActiva(id: String) {
        activa = id
    }

    override fun historial(id: String): ChatHistoryStore = hilos.getOrPut(id) { InMemoryChatHistoryStore() }

    override fun borrarHistorial(id: String) {
        hilos.remove(id)
    }
}

class PrefsSesionesChatStore(context: Context) : SesionesChatStore {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun listar(): List<SesionChat> =
        prefs.getString(KEY_INDEX, null).orEmpty()
            .split(SEP)
            .filter { it.isNotBlank() }
            .mapNotNull { linea ->
                val partes = linea.split(SUB).map { decodificar(it) }
                val id = partes.getOrElse(0) { "" }
                if (id.isBlank()) null else SesionChat(
                    id = id,
                    titulo = partes.getOrElse(1) { "" },
                    modelo = partes.getOrElse(2) { "" },
                    hostUrl = partes.getOrElse(3) { "" },
                    proveedor = partes.getOrElse(4) { "" }
                )
            }

    override fun guardar(sesiones: List<SesionChat>) {
        val indice = sesiones.joinToString(SEP) { sesion ->
            listOf(sesion.id, sesion.titulo, sesion.modelo, sesion.hostUrl, sesion.proveedor)
                .joinToString(SUB) { URLEncoder.encode(it, "UTF-8") }
        }
        prefs.edit().putString(KEY_INDEX, indice).apply()
    }

    override fun idActiva(): String? = prefs.getString(KEY_ACTIVA, null)?.takeIf { it.isNotBlank() }

    override fun marcarActiva(id: String) {
        prefs.edit().putString(KEY_ACTIVA, id).apply()
    }

    override fun historial(id: String): ChatHistoryStore = PrefsChatHistoryStore(appContext, claveHilo(id))

    override fun borrarHistorial(id: String) {
        historial(id).borrar()
    }

    private fun decodificar(valor: String): String =
        runCatching { URLDecoder.decode(valor, "UTF-8") }.getOrElse { valor }

    companion object {
        /** Clave del hilo de una conversación, distinta de la del historial único de antes. */
        fun claveHilo(id: String): String = "hilo_$id"

        private const val PREFS_NAME = "claw_chat_history"
        private const val KEY_INDEX = "sesiones"
        private const val KEY_ACTIVA = "sesion_activa"

        // El separador de registros es un control que no puede aparecer en un id, un título o un
        // nombre de modelo; el de campos tampoco aparece en un id generado con UUID.
        private const val SEP = "\u0001"
        private const val SUB = "\u0002"
    }
}
