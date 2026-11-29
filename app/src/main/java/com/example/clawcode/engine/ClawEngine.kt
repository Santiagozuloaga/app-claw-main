package com.example.clawcode.engine

import com.example.clawcode.data.model.*
import com.example.clawcode.ui.util.textoPlanoDeMarkdown
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.atomic.AtomicInteger

private class StreamingBubbleBuffer(
    private val onPublished: () -> Unit = {},
    private val publish: (String, Boolean) -> Unit
) {
    private val text = StringBuilder()
    private var pendingDeltas = 0
    private var lastPublishedAt = 0L

    fun append(delta: String, separator: String = "") {
        if (delta.isEmpty()) return
        val first = text.isEmpty()
        if (first) {
            text.append(delta)
            onPublished()
            publish(text.toString(), true)
            lastPublishedAt = System.nanoTime()
            return
        }

        text.append(separator).append(delta)
        pendingDeltas++
        val now = System.nanoTime()
        if (pendingDeltas >= 8 || now - lastPublishedAt >= 32_000_000L) {
            onPublished()
            publish(text.toString(), false)
            pendingDeltas = 0
            lastPublishedAt = now
        }
    }
}

private data class RuntimeTurno(
    val config: OllamaConfig,
    val cliente: ProveedorInferencia,
    val modeloResuelto: String? = null
) {
    val modeloUsado: String get() = modeloResuelto ?: config.modelName
}

private fun identidadRuntime(config: OllamaConfig): String =
    listOf(config.proveedor, config.hostUrl, config.modelName, config.apiKey)
        .joinToString("\u0001")

private fun throughputTexto(tokensPerSecond: Float): String =
    if (tokensPerSecond.isFinite() && tokensPerSecond > 0f) "${"%.2f".format(tokensPerSecond)} t/s"
    else "sin medir"

private fun tokensDeRespuestaTexto(reply: OllamaChatReply): String =
    if (reply.promptTokens > 0 && reply.completionTokens > 0)
        "${reply.promptTokens} entrada / ${reply.completionTokens} salida"
    else "sin medir"

private data class TurnoInferencia(
    val reply: OllamaChatReply,
    val runtime: RuntimeTurno
)

private sealed interface ResultadoInferencia {
    data class Exito(val turno: TurnoInferencia) : ResultadoInferencia
    data class Fallo(val runtime: RuntimeTurno, val error: Throwable) : ResultadoInferencia
}

private data class ModelContextResult(
    val text: String,
    val answered: Boolean,
    val reply: OllamaChatReply?,
    val failure: String?,
    val runtime: RuntimeTurno? = null
)

class ClawEngine(
    // El tipo es el puerto, no la clase concreta: hasta ahora el motor dependía de `OllamaClient`
    // en siete sitios y no había por donde enchufar otro cerebro. Este sigue siendo el proveedor
    // que se usa cuando la config dice "ollama" (y el que inyectan los arneses JVM con su
    // servidor falso en localhost); los demás se resuelven en [cerebroActivo].
    private val ollamaClient: ProveedorInferencia = OllamaClient(),
    private val configStore: com.example.clawcode.core.storage.OllamaConfigStore =
        com.example.clawcode.core.storage.InMemoryOllamaConfigStore(),
    private val chatStore: com.example.clawcode.core.storage.ChatHistoryStore? = null,
    // D9: cada conversación tiene su propio hilo y su modelo. Con null (arneses que sólo usan el
    // hilo único) el motor se comporta exactamente como antes.
    private val sesionesStore: com.example.clawcode.core.storage.SesionesChatStore? = null
) {

    // SimpleDateFormat no es seguro entre hilos: los deltas del stream y el cierre de turno se
    // publican desde Dispatchers.IO mientras la corutina del chat formatea otra hora. Un formatter
    // por hilo evita marcas de tiempo corruptas (y minSdk 24 todavía no tiene java.time).
    private val formatoHora = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    }

    private fun horaLocal(): String =
        checkNotNull(formatoHora.get()) { "SimpleDateFormat no disponible en este hilo" }.format(Date())

    private val _tasks = MutableStateFlow<List<AgentTask>>(initialTasks())
    val tasks: StateFlow<List<AgentTask>> = _tasks.asStateFlow()

    private val _memories = MutableStateFlow<List<MemoryItem>>(initialMemories())
    val memories: StateFlow<List<MemoryItem>> = _memories.asStateFlow()

    private val _tools = MutableStateFlow<List<McpTool>>(initialTools())
    val tools: StateFlow<List<McpTool>> = _tools.asStateFlow()

    private val _stats = MutableStateFlow(AgentStats())
    val stats: StateFlow<AgentStats> = _stats.asStateFlow()

    // Declarado antes que _consoleLogs/_chatMessages: sus textos de arranque describen el runtime
    // realmente configurado, y en Kotlin un property no inicializado aún se leería como nulo.
    private val _ollamaConfig = MutableStateFlow(configStore.load() ?: OllamaConfig())
    val ollamaConfig: StateFlow<OllamaConfig> = _ollamaConfig.asStateFlow()

    private val _hardwareTelemetry = MutableStateFlow(HardwareTelemetry())
    val hardwareTelemetry: StateFlow<HardwareTelemetry> = _hardwareTelemetry.asStateFlow()

    /** Serializa toda inferencia y sus escrituras: un turno por vez, sin entrelazar historial ni sesión. */
    private val chatTurnMutex = Mutex()
    private val inferenciasActivasLock = Any()
    private val inferenciasActivas = linkedMapOf<String, String>()

    private val _chatAwaitingRuntime = MutableStateFlow<String?>(null)
    val chatAwaitingRuntime: StateFlow<String?> = _chatAwaitingRuntime.asStateFlow()

    private fun iniciarInferencia(config: OllamaConfig): String {
        val id = UUID.randomUUID().toString()
        val espera = "Consultando '${config.modelName}' en ${config.hostUrl}"
        synchronized(inferenciasActivasLock) {
            inferenciasActivas[id] = espera
            _chatAwaitingRuntime.value = inferenciasActivas.values.firstOrNull()
        }
        return id
    }

    private fun finalizarInferencia(id: String) {
        synchronized(inferenciasActivasLock) {
            inferenciasActivas.remove(id)
            _chatAwaitingRuntime.value = inferenciasActivas.values.firstOrNull()
        }
    }

    private fun mismoRuntime(config: OllamaConfig): Boolean =
        identidadRuntime(config) == identidadRuntime(_ollamaConfig.value)

    private fun registrarResultadoRuntime(
        runtime: RuntimeTurno,
        conectado: Boolean,
        reply: OllamaChatReply? = null
    ) = synchronized(this) {
        if (!mismoRuntime(runtime.config)) return
        _ollamaConfig.update { it.copy(isConnected = conectado) }
        if (reply != null) {
            _hardwareTelemetry.update { it.copy(tokensPerSecond = reply.tokensPerSecond) }
        }
    }

    private suspend fun registrarContextoRuntime(runtime: RuntimeTurno, reply: OllamaChatReply) {
        if (_hardwareTelemetry.value.totalContextTokens != 0 || !mismoRuntime(runtime.config)) return
        val huella = runCatching {
            runtime.cliente.loadedModelFootprint(runtime.config.hostUrl, reply.modelSelector).getOrNull()
        }.getOrNull() ?: return
        if (huella.contextLength <= 0) return
        synchronized(this) {
            if (!mismoRuntime(runtime.config)) return
            _hardwareTelemetry.update { it.copy(totalContextTokens = huella.contextLength) }
        }
    }

    private val _consoleLogs = MutableStateFlow<List<ConsoleLog>>(initialConsoleLogs())
    val consoleLogs: StateFlow<List<ConsoleLog>> = _consoleLogs.asStateFlow()

    private val _isCompacting = MutableStateFlow(false)
    val isCompacting: StateFlow<Boolean> = _isCompacting.asStateFlow()

    private val _whatsAppMessages = MutableStateFlow<List<WhatsAppMessage>>(initialWhatsAppMessages())
    val whatsAppMessages: StateFlow<List<WhatsAppMessage>> = _whatsAppMessages.asStateFlow()

    private val _jarvisModfile = MutableStateFlow(JarvisModfile())
    val jarvisModfile: StateFlow<JarvisModfile> = _jarvisModfile.asStateFlow()

    private val _fileAttachments = MutableStateFlow<List<FileAttachmentItem>>(initialFileAttachments())
    val fileAttachments: StateFlow<List<FileAttachmentItem>> = _fileAttachments.asStateFlow()

    private val _chatMessages = MutableStateFlow<List<ChatMessage>>(initialChatMessages())
    val chatMessages: StateFlow<List<ChatMessage>> = _chatMessages.asStateFlow()

    private val streamingChunkPublications = AtomicInteger()
    internal val streamingChunkPublicationCount: Int get() = streamingChunkPublications.get()

    private val _sesiones = MutableStateFlow<List<com.example.clawcode.core.storage.SesionChat>>(emptyList())
    val sesiones: StateFlow<List<com.example.clawcode.core.storage.SesionChat>> = _sesiones.asStateFlow()

    private val _sesionActiva = MutableStateFlow<String?>(null)
    val sesionActiva: StateFlow<String?> = _sesionActiva.asStateFlow()

    // Registros que la última carga de historial no pudo devolver. Lo reporta el almacén que
    // sirvió el hilo (el de la sesión o el legacy), nunca un contador escrito a mano.
    private var descartadosEnCarga = 0

    fun registrosDescartadosHistorial(): Int = descartadosEnCarga

    init {
        val store = sesionesStore
        if (store == null) {
            // Un historial guardado sustituye a los turnos de la semilla de arranque (no se duplica)
            // y llega vacío tras un borrado, así que el orden se conserva entre reinicios. La semilla
            // se regenera siempre: si se releyera la almacenada, un build anterior seguiría prometiendo
            // el runtime que tenía aquél.
            chatStore?.load()?.filter { it.sender == "USER" || it.sender == "JARVIS" }?.let { guardado ->
                if (guardado.isNotEmpty()) _chatMessages.value = semillaMas(guardado)
            }
            descartadosEnCarga = chatStore?.registrosDescartados() ?: 0
        } else {
            val indicePrevio = store.listar()
            val sesionesGuardadas = asegurarPrimeraSesion(store)
            val activa = store.idActiva()?.takeIf { id -> sesionesGuardadas.any { it.id == id } }
                ?: sesionesGuardadas.last().id
            _sesiones.value = sesionesGuardadas
            _sesionActiva.value = activa
            val hilo = store.historial(activa)
            val turnos = hilo.load().filter { it.sender in com.example.clawcode.core.storage.CHAT_SENDERS_CONSERVADOS }
            // Si la carga fue una migración, quien contó los ilegibles fue el almacén legacy (se
            // informa dentro de asegurarPrimeraSesion); volver a preguntar aquí al hilo nuevo daría
            // 0, porque los descartados ya no están en el blob que se acaba de escribir.
            if (indicePrevio.isNotEmpty()) descartadosEnCarga = hilo.registrosDescartados()
            if (turnos.isNotEmpty()) _chatMessages.value = semillaMas(turnos)
            aplicarRuntimeDeSesion(sesionesGuardadas.first { it.id == activa })
        }
    }

    /**
     * El hilo único de antes no puede quedar invisible: la primera vez que la app arranca con
     * conversaciones, esos turnos se convierten en la primera conversación y la clave legacy se
     * borra para que no queden dos copias de la misma charla en disco.
     */
    private fun asegurarPrimeraSesion(
        store: com.example.clawcode.core.storage.SesionesChatStore
    ): List<com.example.clawcode.core.storage.SesionChat> {
        store.listar().let { if (it.isNotEmpty()) return it }
        val legado = chatStore?.load().orEmpty()
            .filter { it.sender in com.example.clawcode.core.storage.CHAT_SENDERS_CONSERVADOS }
        descartadosEnCarga = chatStore?.registrosDescartados() ?: 0
        val primera = com.example.clawcode.core.storage.SesionChat(
            id = nuevoIdDeSesion(),
            titulo = tituloDeSesion(legado.firstOrNull { it.sender == "USER" }?.text)
        )
        store.guardar(listOf(primera))
        store.marcarActiva(primera.id)
        store.historial(primera.id).save(legado)
        if (legado.isNotEmpty()) {
            chatStore?.borrar()
            appendConsoleLog(
                "CHAT_SESSION",
                "[MIGRACION] El historial de un solo hilo (${legado.size} turnos) pasó a ser la " +
                        "conversación '${primera.titulo}'. La copia antigua en preferencias se borró."
            )
        }
        return store.listar()
    }

    private fun nuevoIdDeSesion(): String = "s-" + UUID.randomUUID().toString().take(8)

    private fun tituloDeSesion(texto: String?): String =
        texto?.replace("\n", " ")?.trim()?.take(46)?.takeIf { it.isNotBlank() } ?: "Chat nuevo"

    /**
     * Cambiar de conversación o crear una nueva mientras el runtime está respondiendo escribiría
     * el turno que llega en otra sesión, así que se rechaza y se dice por qué en la consola.
     */
    private fun turnoEnCurso(): Boolean =
        chatTurnMutex.isLocked || _chatAwaitingRuntime.value != null || _isCompacting.value

    private fun bloqueadoPorTurno(accion: String): Boolean {
        if (!turnoEnCurso()) return false
        appendConsoleLog(
            "CHAT_SESSION",
            "[BLOQUEADO] '$accion' ignorada: hay inferencia en curso y la respuesta llegaría a otra " +
                    "conversación. Espera a que termine el turno."
        )
        return true
    }

    /** Crea una conversación vacía y la deja activa. Devuelve false si no hay almacén o hay turno en vuelo. */
    fun nuevaSesion(): Boolean {
        val store = sesionesStore ?: return false
        if (bloqueadoPorTurno("nueva sesión")) return false
        val sesion = com.example.clawcode.core.storage.SesionChat(nuevoIdDeSesion(), "Chat nuevo")
        store.guardar(store.listar() + sesion)
        store.marcarActiva(sesion.id)
        _sesiones.value = store.listar()
        _sesionActiva.value = sesion.id
        _chatMessages.value = initialChatMessages()
        persistirHistorial()
        return true
    }

    /** Cambia el hilo visible al de otra conversación y recupera el modelo con el que respondía. */
    fun abrirSesion(id: String): Boolean {
        val store = sesionesStore ?: return false
        val sesion = store.listar().firstOrNull { it.id == id } ?: return false
        if (id == _sesionActiva.value) return true
        if (bloqueadoPorTurno("abrir conversación")) return false
        store.marcarActiva(id)
        _sesionActiva.value = id
        val hilo = store.historial(id)
        val turnos = hilo.load().filter { it.sender in com.example.clawcode.core.storage.CHAT_SENDERS_CONSERVADOS }
        descartadosEnCarga = hilo.registrosDescartados()
        _chatMessages.value = semillaMas(turnos)
        aplicarRuntimeDeSesion(sesion)
        return true
    }

    /** Borra una conversación y su historial en disco. Si era la activa, abre la siguiente. */
    fun borrarSesion(id: String): Boolean {
        val store = sesionesStore ?: return false
        if (bloqueadoPorTurno("borrar conversación")) return false
        val todas = store.listar()
        val restantes = todas.filterNot { it.id == id }
        if (restantes.size == todas.size) return false
        store.historial(id).borrar()
        store.guardar(restantes)
        _sesiones.value = restantes
        appendConsoleLog("CHAT_SESSION", "[BORRADA] Conversación '${todas.first { it.id == id }.titulo}' eliminada con su historial.")
        if (_sesionActiva.value != id) return true
        if (restantes.isEmpty()) return nuevaSesion()
        return abrirSesion(restantes.last().id)
    }

    private fun aplicarRuntimeDeSesion(sesion: com.example.clawcode.core.storage.SesionChat) {
        val actual = _ollamaConfig.value
        val proveedor = sesion.proveedor.takeIf { OllamaConfig.esProveedorValido(it) } ?: actual.proveedor
        val hostUrl = sesion.hostUrl.takeIf { it.isNotBlank() } ?: actual.hostUrl
        val modelo = sesion.modelo.takeIf { it.isNotBlank() } ?: actual.modelName
        if (proveedor == actual.proveedor && hostUrl == actual.hostUrl && modelo == actual.modelName) return
        val previo = "${actual.proveedor}|${actual.hostUrl}|${actual.modelName}"
        updateOllamaConfig(hostUrl, modelo, actual.openClawWebhookUrl, actual.useOnDeviceLiteRTFallback, proveedor, null)
        appendConsoleLog(
            "CHAT_SESSION",
            "[MODELO_DE_SESION] '$previo' -> '${proveedor}|$hostUrl|$modelo': " +
                    "la conversación recuerda el runtime con el que respondió."
        )
    }

    /** Título y runtime de la conversación capturada, sólo con datos de turnos realmente servidos. */
    private fun actualizarSesionTrasTurno(
        sesionId: String?,
        modeloServido: String?,
        runtime: RuntimeTurno? = null
    ) {
        val store = sesionesStore ?: return
        val id = sesionId ?: return
        val actual = store.listar().firstOrNull { it.id == id } ?: return
        val titulo = tituloDeSesion(_chatMessages.value.firstOrNull { it.sender == "USER" }?.text)
        val respuestaServida = !modeloServido.isNullOrBlank()
        val modelo = if (respuestaServida) modeloServido!! else actual.modelo
        val hostUrl = if (respuestaServida) runtime?.config?.hostUrl ?: actual.hostUrl else actual.hostUrl
        val proveedor = if (respuestaServida) runtime?.config?.proveedor ?: actual.proveedor else actual.proveedor
        if (titulo == actual.titulo && modelo == actual.modelo &&
            hostUrl == actual.hostUrl && proveedor == actual.proveedor
        ) return
        store.guardar(store.listar().map {
            if (it.id == id) it.copy(titulo = titulo, modelo = modelo, hostUrl = hostUrl, proveedor = proveedor) else it
        })
        _sesiones.value = store.listar()
    }

    private fun persistirHistorial(sesionId: String? = _sesionActiva.value) {
        val store = sesionesStore
        // La semilla se regenera en cada carga: si se guarda, la burbuja de un build anterior
        // sobrevive citando el modelo y el host que tenia aquel, y el usuario lee un runtime
        // que ya no esta configurado.
        val turnos = _chatMessages.value.filterNot { it.id == "c-1" }
        when {
            store != null -> if (sesionId != null) store.historial(sesionId).save(turnos)
            else -> chatStore?.save(turnos)
        }
    }

    /** Historial restaurado con la semilla de esta build delante, no con la almacenada. */
    private fun semillaMas(turnos: List<ChatMessage>): List<ChatMessage> =
        initialChatMessages() + turnos.filterNot { it.id == "c-1" }

    private val _activeGrounding = MutableStateFlow<SearchGroundingResult?>(null)
    val activeGrounding: StateFlow<SearchGroundingResult?> = _activeGrounding.asStateFlow()

    private val _isGroundingEnabled = MutableStateFlow(false)
    val isGroundingEnabled: StateFlow<Boolean> = _isGroundingEnabled.asStateFlow()

    private val _groundingHistory = MutableStateFlow<List<SearchGroundingResult>>(emptyList())
    val groundingHistory: StateFlow<List<SearchGroundingResult>> = _groundingHistory.asStateFlow()

    private val _taskPerformanceMetrics = MutableStateFlow<List<TaskPerformanceMetrics>>(emptyList())
    val taskPerformanceMetrics: StateFlow<List<TaskPerformanceMetrics>> = _taskPerformanceMetrics.asStateFlow()

    /** Ventana deslizante de turnos efectivamente intentados, con su latencia medida. */
    private val turnosMedidos = java.util.Collections.synchronizedList(mutableListOf<TurnoMedido>())

    /**
     * Unica fuente de taskPerformanceMetrics: exito, latencia y media salen de turnos reales contra
     * el runtime. Si no hay turnos, la lista queda vacia en lugar de inventar una tasa de exito.
     */
    private fun registrarTurnoMedido(exito: Boolean, latenciaMs: Long) {
        turnosMedidos.add(TurnoMedido(horaLocal(), exito, latenciaMs))
        while (turnosMedidos.size > 200) turnosMedidos.removeAt(0)
        val ventana = turnosMedidos.toList()
        if (ventana.isEmpty()) return
        val exitosos = ventana.count { it.exito }
        val latencias = ventana.filter { it.exito }.map { it.latenciaMs }
        val mediaSegundos = if (latencias.isEmpty()) 0f
        else (latencias.average() / 1000.0).toFloat()
        _taskPerformanceMetrics.update {
            listOf(
                TaskPerformanceMetrics(
                    timeLabel = "últimos ${ventana.size} turnos",
                    successRatePct = exitosos * 100f / ventana.size,
                    avgDurationSeconds = mediaSegundos,
                    totalCompleted = exitosos,
                    totalFailed = ventana.size - exitosos
                )
            )
        }
    }

    fun updateHardwareTelemetry(newTelemetry: HardwareTelemetry) {
        _hardwareTelemetry.value = newTelemetry
        // Sólo se publica un nivel medido: batteryLevelPercent = -1 es el centinela de
        // "todavía no hubo sondeo", y difundirlo era afirmar que la batería estaba en -1 %.
        // El flags de carga va a false porque SystemMonitor no lee BatteryManager.EXTRA_STATUS;
        // el consumidor (WidgetEventBridge) sólo usa el evento para redibujar, no este booleano.
        if (newTelemetry.batteryLevelPercent in 0..100) {
            com.example.clawcode.core.EventBus.tryPublish(
                com.example.clawcode.core.AppEvent.HardwareStatusUpdated(newTelemetry.batteryLevelPercent, false)
            )
        }
    }

    /**
     * Un sondeo de telemetría que falla se registra y sigue; no debe tumbar el proceso, porque el
     * bucle vive en viewModelScope y ahí una excepción sin capturar mata la app entera, chat incluido.
     */
    fun logTelemetryFailure(error: Throwable) {
        appendConsoleLog(
            "HARDWARE_TELEMETRY",
            "[TELEMETRY_POLL_FAILED] Sondeo de telemetría abortado sin derribar la app: " +
                    "${error.javaClass.simpleName}: ${error.message ?: "sin mensaje"}. " +
                    "Se conserva la última lectura conocida y el bucle reintenta en 5 s."
        )
    }

    fun setGroundingEnabled(enabled: Boolean) {
        _isGroundingEnabled.value = enabled
    }

    fun clearActiveGrounding() {
        _activeGrounding.value = null
    }

    suspend fun performSearchGrounding(query: String): SearchGroundingResult {
        val time = horaLocal()
        val cleanQuery = query.trim()
        
        // No hay backend de búsqueda en esta build: haría falta una API de Google Search Grounding
        // autenticada. Se informa de la ausencia en lugar de inventar títulos, URLs y snippets.
        val sources = emptyList<SearchGroundingSource>()
        val summary = "Búsqueda externa NO disponible en esta build: no hay proveedor de Google " +
                "Search Grounding configurado y no se ha enviado ninguna petición web para " +
                "'$cleanQuery'. Los turnos los responde el runtime local " +
                "'${_ollamaConfig.value.modelName}' en ${_ollamaConfig.value.hostUrl}, sin contexto de búsqueda."

        val result = SearchGroundingResult(
            id = UUID.randomUUID().toString(),
            query = cleanQuery,
            summaryText = summary,
            sources = sources,
            timestamp = time,
            isGroundingActive = false
        )

        _activeGrounding.value = result
        _groundingHistory.update { listOf(result) + it }

        val consoleLog = ConsoleLog(
            id = UUID.randomUUID().toString(),
            timestamp = time,
            sender = "GOOGLE_SEARCH_GROUNDING",
            message = "[GROUNDING_UNAVAILABLE] Sin backend de búsqueda para '$cleanQuery': 0 fuentes " +
                    "reales y ninguna petición enviada. No se ha inyectado contexto en el chat."
        )
        _consoleLogs.update { it + consoleLog }

        return result
    }

    fun createTaskFromGrounding(grounding: SearchGroundingResult) {
        val time = horaLocal()
        val newTask = AgentTask(
            id = "task-grounded-${UUID.randomUUID().toString().take(6)}",
            title = "Tarea Grounded: ${grounding.query}",
            // "Ejecutando con contexto…" mentía dos veces: no hay backend de búsqueda que dé
            // contexto y no hay ejecutor que corra la tarea. Queda en la cola, sin empezar.
            description = "Tarea encolada desde la consola de búsqueda. No se ha ejecutado nada: " +
                    "no hay backend de grounding y esta build no tiene un ejecutor de tareas.\n" +
                    grounding.summaryText,
            agentName = "Jarvis_GroundedAgent",
            status = TaskStatus.PENDING,
            priority = Priority.HIGH,
            progress = 0f,
            createdAt = time,
            logs = listOf(
                "[$time] Contexto pedido a la búsqueda: '${grounding.query}'",
                "[$time] Fuentes obtenidas: ${grounding.sources.size}" +
                    if (grounding.sources.isEmpty()) " (no hay backend de búsqueda en esta build)" else "",
                "[$time] Tarea guardada como PENDIENTE: ningún ejecutor la va a correr por sí solo."
            )
        )
        _tasks.update { listOf(newTask) + it }
        recalculateStats()
    }

    suspend fun sendChatMessage(
        text: String,
        attachedFileName: String? = null,
        attachedImageUri: String? = null,
        // Opcional porque sin él el turno no puede ejercitarse desde una prueba de JVM: el motor
        // de acciones exige un Context de Android. Con null no se interpreta ni ejecuta ninguna
        // intención del SO; el turno sigue yendo al runtime.
        mobileActionEngine: MobileActionEngine? = null
    ) = chatTurnMutex.withLock {
        // Un turno por vez: dos envíos seguidos (doble toque, o botón + dictado) se entrelazaban,
        // el historial del segundo incluía la burbuja a medio escribir del primero y el estado
        // "Consultando" del segundo apagaba el del primero a mitad de generación.
        sendChatMessageSerialized(text, attachedFileName, attachedImageUri, mobileActionEngine)
    }

    private suspend fun sendChatMessageSerialized(
        text: String,
        attachedFileName: String?,
        attachedImageUri: String?,
        mobileActionEngine: MobileActionEngine?
    ) {
        // Único punto por el que pasan todas las rutas de envío (chat, voz, quick actions de
        // Dashboard y Live). La pantalla ya filtra el botón, pero un dictado vacío o una llamada
        // directa publicaba un turno en blanco y lo mandaba al runtime.
        if (text.isBlank() && attachedFileName == null && attachedImageUri == null) {
            appendConsoleLog(
                "CHAT_INPUT",
                "[INPUT_REJECTED] Mensaje vacío ('$text'): no se publicó en el chat ni se envió a " +
                        "${_ollamaConfig.value.modelName} en ${_ollamaConfig.value.hostUrl}."
            )
            return
        }

        val sesionId = _sesionActiva.value
        val time = horaLocal()
        val userMsg = ChatMessage(
            id = UUID.randomUUID().toString(),
            sender = "USER",
            text = text,
            timestamp = time,
            attachedFile = attachedFileName,
            attachedImageUri = attachedImageUri
        )
        // Foto tomada ANTES de añadir userMsg: runLocalInference construye el historial a
        // partir de _chatMessages, y si el turno actual ya estuviera dentro se enviaría dos
        // veces al modelo (una como historial y otra como userText).
        val historyBeforeUserMessage = _chatMessages.value
        _chatMessages.update { it + userMsg }
        persistirHistorial(sesionId)
        com.example.clawcode.core.EventBus.tryPublish(com.example.clawcode.core.AppEvent.UserMessageSent(text))

        // Diagnostic trace log 1: Message received
        _consoleLogs.update {
            it + ConsoleLog(
                id = UUID.randomUUID().toString(),
                timestamp = time,
                sender = "VOICE_STT_INBOUND",
                message = "[VOICE_INPUT_RECEIVED] Entrada recibida: '$text' -> Iniciando procesamiento de inferencia AI"
            )
        }

        // Try tool call matching
        val (actionName, params) = mobileActionEngine?.parseNaturalLanguageToFunctionCall(text)
            ?: Pair("", emptyMap<String, String>())
        
        // Diagnostic trace log 2: Intent Resolution
        _consoleLogs.update {
            it + ConsoleLog(
                id = UUID.randomUUID().toString(),
                timestamp = horaLocal(),
                sender = "INTENT_RESOLVER",
                message = if (actionName.isNotBlank()) "[ACTION_INTENT_DETECTED] Intención detectada: '$actionName' con parámetros: $params" else "[MODEL_INFERENCE_ROUTING] No se requiere acción del OS. Turno dirigido al runtime real: '${_ollamaConfig.value.modelName}' en ${_ollamaConfig.value.hostUrl}. La app no carga pesos GGUF/LiteRT en su proceso."
            )
        }

        val (success, resultMsg) = mobileActionEngine?.executeActionIntent(actionName, params)
            ?: Pair(false, "Sin motor de acciones en esta ruta: ninguna intención del SO se interpretó ni ejecutó.")

        var finalActionName = actionName
        var finalResultMsg = resultMsg
        var finalSuccess = success

        // Intercept DeepSeek configuration command
        if (text.contains("Configura la herramienta Google_AI_Edge_Gallery_Bridge para que use el modelo DeepSeek-R1-Distill-Qwen-1.5B", ignoreCase = true)) {
            _jarvisModfile.update { it.copy(baseModel = "DeepSeek-R1-Distill-Qwen-1.5B") }
            finalActionName = "configure_mcp_bridge"
            finalResultMsg = "El campo baseModel del modfile ahora es 'DeepSeek-R1-Distill-Qwen-1.5B'. " +
                    "Aviso: esta build no abre ningún puente MCP; el cambio es sólo una etiqueta local y " +
                    "los turnos siguen respondiéndolos ${_ollamaConfig.value.modelName} en ${_ollamaConfig.value.hostUrl}."
            finalSuccess = true
        }

        val time2 = horaLocal()
        val grounding = _activeGrounding.value
        val groundingContextPrefix = if (_isGroundingEnabled.value && grounding != null && grounding.isGroundingActive) {
            "🔍 [Google Search Grounding Activo: '${grounding.query}']\n"
        } else ""

        val groundingExtra = if (_isGroundingEnabled.value && grounding != null && grounding.isGroundingActive) {
            "\n\n🌐 Fuente Grounded: ${grounding.sources.firstOrNull()?.title ?: "Google Search"}\n\"${grounding.sources.firstOrNull()?.snippet ?: ""}\""
        } else ""

        // Respuesta estática original. Se conserva intacta como reserva para cuando
        // el runtime local no está alcanzable, de modo que el chat nunca quede mudo.
        fun staticFallbackText(config: OllamaConfig): String {
            val mcpExplanation = if (text.contains("qué es MCP", ignoreCase = true)) {
                "MCP (Model Context Protocol) es un protocolo estandarizado que permite a modelos de IA " +
                        "conectarse con herramientas, bases de datos y APIs externas. Esta definición la está " +
                        "devolviendo texto estático de la app porque el runtime local no respondió: en esta " +
                        "build no hay ningún puente MCP activo, solo el modelo '${config.modelName}' " +
                        "servido por HTTP en ${config.hostUrl}."
            } else {
                "Comprendido. Tu solicitud '${text.take(30)}...' NO se procesó con ningún modelo: " +
                        "el runtime local no respondió y esto es texto estático de la app, " +
                        "sin NPU ni LiteRT embebidos en esta build. " +
                        "Reintenta cuando el servidor esté accesible."
            }

            return "${groundingContextPrefix}$mcpExplanation" +
                    (if (attachedFileName != null) {
                        "\n📎 Sólo se recibió el NOMBRE de '$attachedFileName': el runtime no respondió " +
                                "y esta build no abre ni analiza el contenido del archivo."
                    } else "") +
                    groundingExtra
        }

        var inferenceReply: OllamaChatReply? = null
        var inferenceRuntime: RuntimeTurno? = null
        var inferenceFailure: String? = null

        // El turno se publica en el chat con el primer token que llega por el stream y luego se
        // reescribe por su propio id, para que el texto crezca ante el usuario en lugar de
        // aparecer de golpe tras varios segundos de inferencia. Si el turno termina en reserva
        // estática se reemplaza ese mismo id: nunca quedan dos burbujas ni una fantasma.
        val streamedReplyId = UUID.randomUUID().toString()
        var provisionalPublished = false
        var pendingSeparator = ""
        val streamedBubble = StreamingBubbleBuffer(
            onPublished = { streamingChunkPublications.incrementAndGet() }
        ) { fullText, first ->
            provisionalPublished = true
            if (first) {
                _chatMessages.update {
                    it + ChatMessage(
                        id = streamedReplyId,
                        sender = "JARVIS",
                        text = fullText,
                        timestamp = horaLocal()
                    )
                }
            } else {
                _chatMessages.update { list ->
                    list.map {
                        if (it.id == streamedReplyId) it.copy(text = fullText) else it
                    }
                }
            }
        }
        fun appendToStreamedBubble(chunk: String, separator: String = "") {
            streamedBubble.append(chunk, separator)
        }
        val onStreamedToken: (String) -> Unit = { delta ->
            val separator = pendingSeparator
            pendingSeparator = ""
            appendToStreamedBubble(delta, separator)
        }

        val actionReportText: String? = if (finalActionName.isNotBlank() && finalSuccess) {
            if (finalActionName == "configure_mcp_bridge") {
                "${groundingContextPrefix}Ajuste del modfile aplicado. $finalResultMsg"
            } else {
                "${groundingContextPrefix}Acción ejecutada en el dispositivo: '$finalActionName' (${params.values.firstOrNull() ?: ""}).\nResultado: $finalResultMsg"
            }
        } else if (finalActionName.isNotBlank()) {
            // Una acción detectada que falla se callaba: el turno llegaba al modelo como si nada y
            // "Extrae texto con OCR" recibía un texto reconocido inventado sobre una imagen que no existe.
            val accionVisible = if (finalActionName == "falta_datos") params["accion"] ?: finalActionName else finalActionName
            "${groundingContextPrefix}Acción NO ejecutada en el dispositivo: '$accionVisible'.\nMotivo: $finalResultMsg"
        } else null

        // Cuando una acción del SO tuvo éxito la rama respondía SOLO con la plantilla de arriba:
        // el turno pasaba por el chat sin que ningún modelo lo viera. La plantilla se conserva
        // como cabecera (es el hecho medido) y como reserva si el runtime no responde, pero el
        // turno se manda igualmente al modelo real.
        val jarvisResponseText = try {
        if (actionReportText != null) {
            // La cabecera es un hecho ya medido (la acción del SO devolvió resultado), así que se
            // publica antes de consultar al modelo y la respuesta del modelo se va añadiendo por
            // el stream: el turno con acción también se escribe token a token.
            appendToStreamedBubble(actionReportText)
            pendingSeparator = "\n\n"
            val modelResult = askModelWithRealContext(
                actionLabel = finalActionName,
                prompt = if (finalSuccess) {
                    "$text\n\nAcción del sistema ya ejecutada: $finalActionName\n" +
                            "Parametros: $params\nResultado devuelto por el sistema: $finalResultMsg"
                } else {
                    "$text\n\nAcción del sistema intentada y FALLIDA: $finalActionName\n" +
                            "Parametros: $params\nMotivo devuelto por el sistema: $finalResultMsg\n" +
                            "No afirmes que se ejecutó ni inventes su resultado."
                },
                measuredFallback = actionReportText,
                priorMessages = historyBeforeUserMessage,
                turnLabel = "Turno con acción",
                onToken = onStreamedToken
            )
            inferenceReply = modelResult.reply
            inferenceRuntime = modelResult.runtime
            inferenceFailure = modelResult.failure
            if (modelResult.answered) "$actionReportText\n\n${modelResult.text}" else modelResult.text
        } else {
            when (val resultado = runLocalInference(text, attachedFileName, historyBeforeUserMessage, onStreamedToken)) {
                is ResultadoInferencia.Exito -> {
                    val turno = resultado.turno
                    val reply = turno.reply
                    inferenceReply = reply
                    inferenceRuntime = turno.runtime
                    registrarTurnoMedido(true, reply.latencyMs)
                    registrarResultadoRuntime(turno.runtime, true, reply)
                    // La tarjeta "Tokens" pasa a mostrar el contexto que el runtime declara en
                    // /api/ps, consultado una sola vez, en lugar del 16384 de fábrica.
                    registrarContextoRuntime(turno.runtime, reply)
                    "${groundingContextPrefix}${reply.text}" +
                            (if (attachedFileName != null) "\n\n📎 Al modelo solo le llegó el NOMBRE de '$attachedFileName': " +
                                "esta build no abre ni analiza el contenido del archivo." else "") +
                            groundingExtra
                }
                is ResultadoInferencia.Fallo -> {
                    val error = resultado.error
                    inferenceRuntime = resultado.runtime
                    inferenceFailure = error.message ?: error.javaClass.simpleName
                    registrarTurnoMedido(false, 0L)
                    registrarResultadoRuntime(resultado.runtime, false)
                    staticFallbackText(resultado.runtime.config) +
                            "\n\n⚠️ [Runtime local sin respuesta] $inferenceFailure" +
                            runtimeConnectionHint(resultado.runtime.config.hostUrl)
                }
            }
        }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // Un turno cancelado no puede dejar en el chat la burbuja a medio escribir que
            // publicó el stream: se retira ese mensaje y se propaga la cancelación.
            if (provisionalPublished) {
                _chatMessages.update { list -> list.filterNot { it.id == streamedReplyId } }
                persistirHistorial(sesionId)
            }
            throw ce
        }

        val jarvisMsg = ChatMessage(
            id = streamedReplyId,
            sender = "JARVIS",
            text = jarvisResponseText,
            timestamp = time2,
            isActionExecuted = finalSuccess,
            actionExecutedName = finalActionName
        )
        _chatMessages.update { list ->
            if (list.any { it.id == streamedReplyId }) {
                list.map { if (it.id == streamedReplyId) jarvisMsg else it }
            } else {
                list + jarvisMsg
            }
        }
        persistirHistorial(sesionId)
        actualizarSesionTrasTurno(sesionId, inferenceReply?.modelSelector, inferenceRuntime)
        com.example.clawcode.core.EventBus.tryPublish(com.example.clawcode.core.AppEvent.ClawMessageGenerated(jarvisResponseText))

        // Diagnostic trace log 3: Model Inference Output
        val runtimeDelTurno = inferenceRuntime
        val inferenceLogMessage = inferenceReply?.let { reply ->
            val runtime = runtimeDelTurno
            "[MODEL_RESPONSE_GENERATED] Inferencia REAL vía ${OllamaConfig.etiquetaProveedor(runtime?.config?.proveedor ?: _ollamaConfig.value.proveedor)} ${runtime?.config?.hostUrl ?: _ollamaConfig.value.hostUrl} | " +
                    "modelo='${reply.model}' | ${throughputTexto(reply.tokensPerSecond)} | " +
                    "latencia=${reply.latencyMs}ms | tokens=${tokensDeRespuestaTexto(reply)} | " +
                    "stop=${reply.stopReason}"
        } ?: "[MODEL_INFERENCE_FALLBACK] Runtime local no disponible " +
                "(${runtimeDelTurno?.config?.hostUrl ?: _ollamaConfig.value.hostUrl} | " +
                "modelo='${runtimeDelTurno?.modeloUsado ?: _ollamaConfig.value.modelName}'): $inferenceFailure. " +
                "Se emitió la respuesta estática de reserva."

        _consoleLogs.update {
            it + ConsoleLog(
                id = UUID.randomUUID().toString(),
                timestamp = time2,
                sender = "MODEL_INFERENCE",
                message = inferenceLogMessage
            )
        }

        // Hablar sólo si el usuario lo tiene activado, y registrar lo que pasó de verdad: antes se
        // anunciaba "[VOICE_TTS_TRIGGERED] Sintetizando…" sin esperar al resultado del motor.
        if (_jarvisModfile.value.enableVoiceTTS) {
            val textoHablado = textoPlanoDeMarkdown(jarvisResponseText)
                .replace(Regex("[\\p{So}\\p{Cn}]"), "")
                .trim()
            val hablo = mobileActionEngine?.speak(
                text = textoHablado,
                voiceStyle = _jarvisModfile.value.voiceStyle,
                pitchMultiplier = _jarvisModfile.value.pitchMultiplier,
                speechRateMultiplier = _jarvisModfile.value.speechRateMultiplier
            )
            appendConsoleLog(
                "VOICE_TTS_OUTBOUND",
                when (hablo) {
                    true -> "[VOICE_TTS_QUEUED] Encolado en el sintetizador (${mobileActionEngine?.estadoVoz() ?: "sin datos"}), " +
                            "${textoHablado.length} caracteres, estilo '${_jarvisModfile.value.voiceStyle}'."
                    false -> "[VOICE_TTS_FALLA] El sintetizador no aceptó el turno: ${mobileActionEngine?.estadoVoz() ?: "motor no inicializado"}."
                    null -> "[VOICE_TTS_NO_MOTOR] Sin motor de acciones en esta ruta: no se sintetizó audio."
                }
            )
        }

        // Add to console log
        val consoleLog = ConsoleLog(
            id = UUID.randomUUID().toString(),
            timestamp = time2,
            sender = "JARVIS_CHAT",
            message = "Chat procesado: '$text' -> Respuesta: $jarvisResponseText"
        )
        _consoleLogs.update { it + consoleLog }
    }

    /**
     * `10.0.2.2` es el alias del anfitrión que sólo existe dentro del emulador de Android;
     * en un teléfono físico nunca resuelve, así que el fallo se explica en vez de quedar mudo.
     *
     * La alternativa LAN se advierte con sus dos restricciones reales, medidas en esta máquina:
     * (1) desde Android 9 el sistema bloquea el HTTP en claro y
     * `res/xml/network_security_config.xml` sólo autoriza loopback y 10.0.2.2, así que una IP
     * privada exige añadirla ahí y recompilar; (2) Ollama de fábrica escucha sólo en
     * 127.0.0.1, así que rechaza a cualquier otra máquina aunque la IP esté autorizada. Sin ese
     * aviso el usuario configura el host, ve "Cleartext HTTP traffic ... not permitted" o un
     * "Failed to connect" y no tiene forma de relacionarlos con su causa.
     */
    private fun runtimeConnectionHint(hostUrl: String): String {
        val authority = hostUrl.substringAfter("://", hostUrl).substringBefore("/")
        val host = authority.substringBeforeLast(':').trim('[', ']').lowercase()
        return when {
            hostUrl.contains("10.0.2.2") ->
                "\n\nℹ️ El host '$hostUrl' sólo es alcanzable desde el emulador. " +
                        "En un dispositivo físico tienes tres opciones: (a) ejecutar Ollama en el propio " +
                        "teléfono y usar http://127.0.0.1:11434, que ya está autorizado; (b) indicar en " +
                        "Ajustes Ollama la IP LAN del equipo que ejecuta Ollama (por ejemplo " +
                        "http://192.168.1.x:11434) y añadir esa IP a res/xml/network_security_config.xml, " +
                        "porque Android bloquea el HTTP en claro a cualquier host no listado; o (c) con el " +
                        "teléfono por USB y adb instalado, sin recompilar y sin abrir el servicio a la red: " +
                        "adb reverse tcp:11434 tcp:11434 y dejar el host en http://127.0.0.1:11434."

            host == "localhost" || host == "127.0.0.1" -> ""

            host == "::1" || host == "ip6-localhost" || host == "ip6-loopback" ->
                "\n\nℹ️ '$hostUrl' es el loopback IPv6 y Ollama no escucha ahí por defecto: la instalación " +
                        "estándar deja el socket sólo en 127.0.0.1, así que a ::1 le rechazan la conexión. " +
                        "Usa http://127.0.0.1:11434, o arranca Ollama con OLLAMA_HOST=[::]:11434."

            else ->
                "\n\nℹ️ '$hostUrl' no es loopback, así que hacen falta dos ajustes para que el chat llegue " +
                        "al modelo: (1) añadir esta IP a res/xml/network_security_config.xml y recompilar, " +
                        "porque Android bloquea el HTTP en claro hacia hosts no listados; (2) arrancar el " +
                        "Ollama remoto con OLLAMA_HOST=0.0.0.0:11434, porque de fábrica sólo escucha en " +
                        "127.0.0.1 y rechaza las conexiones desde otra máquina. La alternativa sin recompilar " +
                        "es ejecutar Ollama en el propio teléfono con http://127.0.0.1:11434, o dejar el " +
                        "host en esa misma dirección con el teléfono por USB y adb reverse tcp:11434 " +
                        "tcp:11434, que tunelea el puerto del equipo al dispositivo."
        }
    }

    /**
     * Única vía de inferencia real del chat: habla con el servidor Ollama configurado
     * en [OllamaConfig] y devuelve el texto generado por el modelo junto a sus métricas.
     *
     * Si el modelo configurado no existe en el servidor, se resuelve automáticamente el
     * modelo local más ligero disponible y se reintenta una sola vez.
     */
    private suspend fun runLocalInference(
        userText: String,
        attachedFileName: String?,
        priorMessages: List<ChatMessage>,
        onToken: ((String) -> Unit)? = null
    ): ResultadoInferencia {
        val config = _ollamaConfig.value
        val runtime = RuntimeTurno(config, cerebroActivo(config))
        val modfile = _jarvisModfile.value

        val historialReciente = priorMessages.asReversed().asSequence()
            .filter { it.sender == "USER" || it.sender == "JARVIS" }
            // La burbuja de saludo es interfaz: nombra modelo y host, y si viajara en el historial
            // el modelo recibiría como conversación algo que nunca dijo nadie.
            .filterNot { it.id == "c-1" }
            .take(HISTORY_MESSAGES_FOR_CONTEXT)
            .map {
                OllamaChatMessage(
                    role = if (it.sender == "USER") "user" else "assistant",
                    content = it.text
                )
            }
            .toList()
            .reversed()

        val promptSolicitado = if (attachedFileName != null) {
            "$userText\n\n[Archivo adjunto proporcionado por el usuario: $attachedFileName]"
        } else {
            userText
        }

        val presupuestoDeContexto = _hardwareTelemetry.value.totalContextTokens
            .takeIf { it > 0 } ?: FALLBACK_CONTEXT_TOKENS
        val reservaDeFormato = minOf(CONTEXT_SAFETY_TOKENS, maxOf(32, presupuestoDeContexto / 16))
        var costeDelHistorial = historialReciente.sumOf { tokensDeChatMessage(it) }
        var inicioDelHistorial = 0
        while (inicioDelHistorial < historialReciente.size &&
            costeDelContexto(modfile.systemPrompt, promptSolicitado, costeDelHistorial, MAX_GENERATED_TOKENS, reservaDeFormato) > presupuestoDeContexto
        ) {
            costeDelHistorial -= tokensDeChatMessage(historialReciente[inicioDelHistorial])
            inicioDelHistorial++
        }
        val turnosDeHistorial = historialReciente.drop(inicioDelHistorial)

        val espacioRestante = presupuestoDeContexto -
                tokensEstimados(modfile.systemPrompt) - reservaDeFormato - costeDelHistorial -
                tokensEstimados(promptSolicitado)
        val tokensDeGeneracion = when {
            espacioRestante >= MAX_GENERATED_TOKENS -> MAX_GENERATED_TOKENS
            espacioRestante >= MIN_GENERATED_TOKENS -> espacioRestante
            else -> MIN_GENERATED_TOKENS
        }
        val espacioParaLaEntrada = presupuestoDeContexto -
                tokensEstimados(modfile.systemPrompt) - reservaDeFormato - costeDelHistorial - tokensDeGeneracion
        val promptParaEnviar = if (espacioParaLaEntrada < tokensEstimados(promptSolicitado)) {
            promptSolicitado.take((espacioParaLaEntrada * 4).coerceAtLeast(0))
        } else {
            promptSolicitado
        }
        val espacioParaElSistema = presupuestoDeContexto - reservaDeFormato - costeDelHistorial -
                tokensEstimados(promptParaEnviar) - tokensDeGeneracion
        val systemPromptParaEnviar = if (espacioParaElSistema < tokensEstimados(modfile.systemPrompt)) {
            modfile.systemPrompt.take((espacioParaElSistema * 4).coerceAtLeast(0))
        } else {
            modfile.systemPrompt
        }
        val turnosDescartados = inicioDelHistorial
        if (turnosDescartados > 0 || promptParaEnviar != promptSolicitado || systemPromptParaEnviar != modfile.systemPrompt ||
            tokensDeGeneracion != MAX_GENERATED_TOKENS) {
            appendConsoleLog(
                "CHAT_CONTEXT",
                "[RECORTADO] Presupuesto estimado: $presupuestoDeContexto tokens | historial recortado en " +
                        "$turnosDescartados turno(s) | entrada ${promptParaEnviar.length}/${promptSolicitado.length} caracteres | " +
                        "system ${systemPromptParaEnviar.length}/${modfile.systemPrompt.length} caracteres | " +
                        "generación $tokensDeGeneracion. La cuenta es estimada (≈4 caracteres/token), no un tokenizador del modelo."
            )
        }

        val buildRequest: (String, String) -> OllamaChatRequest = { hostUrl, model ->
            OllamaChatRequest(
                hostUrl = hostUrl,
                model = model,
                systemPrompt = systemPromptParaEnviar,
                history = turnosDeHistorial,
                userText = promptParaEnviar,
                temperature = modfile.temperature,
                topP = modfile.topP,
                stopTokens = modfile.stopTokens,
                maxTokens = tokensDeGeneracion,
                contextTokens = presupuestoDeContexto
            )
        }

        // Estado de carga del chat: la inferencia real tarda cientos de milisegundos o varios
        // segundos (medidos: 0.5 B local ~15-34 tokens/s). Se publica justo antes de tocar la
        // red y se limpia en finally, incluyendo cancelación, para que la UI nunca quede
        // mostrando "esperando" sobre un turno ya terminado.
        val inferenceId = iniciarInferencia(config)
        try {
            val firstAttempt = runtime.cliente.chat(buildRequest(config.hostUrl, config.modelName), onToken)
            if (firstAttempt.isSuccess) {
                return ResultadoInferencia.Exito(TurnoInferencia(firstAttempt.getOrThrow(), runtime))
            }

            val failureMessage = firstAttempt.exceptionOrNull()?.message.orEmpty()

            // El servidor responde pero no conoce el modelo configurado.
            if (failureMessage.contains("not found", ignoreCase = true)) {
                val resolvedModel = runtime.cliente.listCompletionModels(config.hostUrl)
                    .getOrNull()
                    ?.firstOrNull { !it.isCloudStub }
                    ?.name
                    ?: return ResultadoInferencia.Fallo(
                        runtime,
                        firstAttempt.exceptionOrNull() ?: IllegalStateException("Resolución de modelo sin resultado")
                    )

                logModelResolution(config, resolvedModel)

                val retryRuntime = runtime.copy(modeloResuelto = resolvedModel)
                val retryAttempt = retryRuntime.cliente.chat(buildRequest(config.hostUrl, resolvedModel), onToken)
                if (retryAttempt.isSuccess) {
                    // Se fija el modelo que de verdad responde para no repetir la resolución
                    // en cada mensaje ni perderla al reiniciar la app, sólo si el usuario no
                    // cambió el runtime mientras la petición estaba en vuelo.
                    var runtimeEfectivo = retryRuntime
                    synchronized(this) {
                        if (mismoRuntime(config)) {
                            _ollamaConfig.update { it.copy(modelName = resolvedModel) }
                            configStore.save(_ollamaConfig.value)
                            runtimeEfectivo = retryRuntime.copy(config = _ollamaConfig.value)
                        }
                    }
                    return ResultadoInferencia.Exito(TurnoInferencia(retryAttempt.getOrThrow(), runtimeEfectivo))
                }
                return ResultadoInferencia.Fallo(
                    retryRuntime,
                    retryAttempt.exceptionOrNull() ?: IllegalStateException("Reintento de modelo sin resultado")
                )
            }

            // El host configurado no responde: se conserva su error tal cual. No se sondea ni se
            // reescribe ningún host por su cuenta; runtimeConnectionHint explica el remedio.
            return ResultadoInferencia.Fallo(
                runtime,
                firstAttempt.exceptionOrNull() ?: IllegalStateException("Inferencia sin resultado")
            )
        } finally {
            finalizarInferencia(inferenceId)
        }
    }

    private fun logModelResolution(config: OllamaConfig, resolvedModel: String) {
        _consoleLogs.update {
            it + ConsoleLog(
                id = UUID.randomUUID().toString(),
                timestamp = horaLocal(),
                sender = "OLLAMA_MODEL_RESOLVER",
                message = "[MODEL_AUTORESOLVED] '${config.modelName}' no existe en ${config.hostUrl}. " +
                        "Reintentando con el modelo local más ligero disponible: '$resolvedModel'."
            )
        }
    }

    fun updateJarvisModfile(
        agentName: String,
        baseModel: String,
        systemPrompt: String,
        temperature: Float,
        topP: Float,
        wakeWord: String,
        enableVoiceTTS: Boolean,
        voiceStyle: String = "Voz 1",
        pitchMultiplier: Float = 1.0f,
        speechRateMultiplier: Float = 1.0f,
        personality: AgentPersonality = _jarvisModfile.value.personality,
        currentTaskMode: ModelTaskMode = _jarvisModfile.value.currentTaskMode,
        useAutoDynamicTheme: Boolean = _jarvisModfile.value.useAutoDynamicTheme,
        customThemeColorPreset: com.example.clawcode.data.model.CustomThemeColorPreset = _jarvisModfile.value.customThemeColorPreset,
        selectedAvatarId: Int = _jarvisModfile.value.selectedAvatarId
    ) {
        _jarvisModfile.update {
            it.copy(
                agentName = agentName,
                baseModel = baseModel,
                systemPrompt = systemPrompt,
                temperature = temperature,
                topP = topP,
                wakeWord = wakeWord,
                enableVoiceTTS = enableVoiceTTS,
                voiceStyle = voiceStyle,
                pitchMultiplier = pitchMultiplier,
                speechRateMultiplier = speechRateMultiplier,
                personality = personality,
                currentTaskMode = currentTaskMode,
                useAutoDynamicTheme = useAutoDynamicTheme,
                customThemeColorPreset = customThemeColorPreset,
                selectedAvatarId = selectedAvatarId
            )
        }
    }

    fun setSelectedAvatarId(avatarId: Int) {
        _jarvisModfile.update { it.copy(selectedAvatarId = avatarId) }
    }

    fun toggleTool(tool: McpTool) {
        _tools.update { currentList ->
            currentList.map { if (it.id == tool.id) it.copy(isEnabled = !it.isEnabled) else it }
        }
    }

    fun setPersonality(personality: AgentPersonality) {
        _jarvisModfile.update { it.copy(personality = personality) }
    }

    fun setTaskMode(taskMode: ModelTaskMode) {
        _jarvisModfile.update { it.copy(currentTaskMode = taskMode) }
    }

    fun setUseAutoDynamicTheme(auto: Boolean) {
        _jarvisModfile.update { it.copy(useAutoDynamicTheme = auto) }
    }

    fun setCustomThemeColorPreset(preset: com.example.clawcode.data.model.CustomThemeColorPreset) {
        _jarvisModfile.update { it.copy(customThemeColorPreset = preset) }
    }

    /**
     * Las tres acciones rápidas publicaban en el chat un veredicto fabricado ("todos los
     * subsistemas operan de forma óptima", "0 advertencias críticas", "Almacén de Vectores Local
     * activo") sin ejecutar ningún análisis. Aquí se entrega al modelo local el estado real y se
     * publica lo que el modelo responde. Si el runtime no contesta, se publica sólo el recuento
     * verificable, nunca un diagnóstico inventado.
     */
    /**
     * Appends the streaming deltas into a JARVIS bubble created on the first token, so a quick
     * action shows the report as the model writes it. `publishQuickActionResult` later rewrites
     * that same id, so one turn never leaves two bubbles.
     */
    private fun streamingBubbleAppender(bubbleId: String): (String) -> Unit {
        val buffer = StreamingBubbleBuffer(
            onPublished = { streamingChunkPublications.incrementAndGet() }
        ) { fullText, first ->
            if (first) {
                _chatMessages.update {
                    it + ChatMessage(
                        id = bubbleId,
                        sender = "JARVIS",
                        text = fullText,
                        timestamp = horaLocal()
                    )
                }
            } else {
                _chatMessages.update { list ->
                    list.map { if (it.id == bubbleId) it.copy(text = fullText) else it }
                }
            }
        }
        return { delta -> buffer.append(delta) }
    }

    private suspend fun askModelStreamingInto(
        bubbleId: String,
        sesionId: String?,
        actionLabel: String,
        prompt: String,
        measuredFallback: String
    ): ModelContextResult =
        try {
            askModelWithRealContext(
                actionLabel = actionLabel,
                prompt = prompt,
                measuredFallback = measuredFallback,
                priorMessages = _chatMessages.value,
                onToken = streamingBubbleAppender(bubbleId)
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            _chatMessages.update { list -> list.filterNot { it.id == bubbleId } }
            persistirHistorial(sesionId)
            throw ce
        }

    private suspend fun askModelWithRealContext(
        actionLabel: String,
        prompt: String,
        measuredFallback: String,
        priorMessages: List<ChatMessage>? = null,
        turnLabel: String = "Acción rápida",
        onToken: ((String) -> Unit)? = null
    ): ModelContextResult =
        when (val resultado = runLocalInference(prompt, null, priorMessages ?: _chatMessages.value, onToken)) {
            is ResultadoInferencia.Exito -> {
                val turno = resultado.turno
                val reply = turno.reply
                val runtime = turno.runtime
                registrarTurnoMedido(true, reply.latencyMs)
                registrarResultadoRuntime(runtime, true, reply)
                appendConsoleLog(
                    "MODEL_INFERENCE",
                    "[MODEL_RESPONSE_GENERATED] $turnLabel '$actionLabel' -> inferencia REAL vía " +
                            "${runtime.cliente.nombre} ${runtime.config.hostUrl} | modelo='${reply.model}' | " +
                            "${throughputTexto(reply.tokensPerSecond)} | latencia=${reply.latencyMs}ms"
                )
                ModelContextResult(reply.text, true, reply, null, runtime)
            }
            is ResultadoInferencia.Fallo -> {
                val runtime = resultado.runtime
                val error = resultado.error
                val reason = error.message ?: error.javaClass.simpleName
                registrarTurnoMedido(false, 0L)
                registrarResultadoRuntime(runtime, false)
                appendConsoleLog(
                    "MODEL_INFERENCE",
                    "[MODEL_INFERENCE_FALLBACK] $turnLabel '$actionLabel' -> runtime local no " +
                            "disponible (${runtime.config.hostUrl} | modelo='${runtime.modeloUsado}'): $reason"
                )
                ModelContextResult(
                    "$measuredFallback\n\n⚠️ [Runtime local sin respuesta] $reason" +
                            runtimeConnectionHint(runtime.config.hostUrl),
                    false,
                    null,
                    reason,
                    runtime
                )
            }
        }

    /**
     * Sondeo pedido por el usuario ("Probar Conexión"): mide cuánto tarda el host en responder y
     * cuántos modelos de completion sirve. Un host aún no guardado se sondea sin credenciales y no
     * modifica el estado del runtime guardado.
     */
    suspend fun sondaRuntime(hostUrl: String = _ollamaConfig.value.hostUrl): Pair<Int, Long>? {
        val actual = _ollamaConfig.value
        val hostSondeado = hostUrl.trim()
        val origenGuardado = mismoOrigenHttp(actual.hostUrl, hostSondeado)
        val configSonda = if (origenGuardado) actual else actual.copy(hostUrl = hostSondeado, apiKey = "")
        val runtime = RuntimeTurno(configSonda, cerebroActivo(configSonda))
        val inicio = System.currentTimeMillis()
        return try {
            val modelos = runtime.cliente.listCompletionModels(hostSondeado).getOrThrow()
            val medidoMs = System.currentTimeMillis() - inicio
            if (origenGuardado) registrarResultadoRuntime(runtime, true)
            appendConsoleLog(
                "RUNTIME_PROBE",
                "[SONDA_OK] $hostSondeado respondió en ${medidoMs}ms y sirve ${modelos.size} modelo(s) de completion."
            )
            modelos.size to medidoMs
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val medidoMs = System.currentTimeMillis() - inicio
            if (origenGuardado) registrarResultadoRuntime(runtime, false)
            appendConsoleLog(
                "RUNTIME_PROBE",
                "[SONDA_FALLO] $hostSondeado no respondió en ${medidoMs}ms: no se ha podido comprobar la conexión."
            )
            null
        }
    }

    /** El servicio de escucha vive fuera del motor: esto es su unico canal hacia la consola. */
    fun registrarEstadoVoz(estado: String) {
        appendConsoleLog("VOICE_CONTINUA", "[ESTADO] $estado")
    }

    /**
     * Único canal por el que una foto real entra al chat. El motor no puede saber si la captura
     * salió: sólo lanza el contrato de cámara y quien recibe el `ActivityResult` es la pantalla.
     * Aquí no se inventa ningún análisis: lo que se informa son las cifras que midió el llamador.
     */
    fun notificarCapturaGuardada(ruta: String, bytes: Long, anchoPx: Int, altoPx: Int) {
        val texto = "Foto capturada por la cámara del sistema: ${anchoPx}x${altoPx} px, $bytes bytes " +
            "escritos en $ruta. Es la imagen que devolvió el contrato de vista previa, no la foto " +
            "completa del sensor. Nadie la analizó: no hay OCR ni visión que convierta la imagen a texto."
        anadirBurbujaJarvis("CAMARA", "[GUARDADA] ${anchoPx}x${altoPx} px, $bytes bytes", texto)
    }

    /** Sin foto: la cámara se cerró vacía o el fichero no se pudo escribir. El motivo lo pone el llamador. */
    fun notificarCapturaFallada(motivo: String) {
        val texto = "Captura de cámara sin resultado: $motivo. No hay fichero que abrir ni analizar " +
            "y ningún texto salió de una imagen."
        anadirBurbujaJarvis("CAMARA", "[SIN RESULTADO] $motivo", texto)
    }

    private fun anadirBurbujaJarvis(tag: String, detalleConsola: String, texto: String) {
        appendConsoleLog(tag, "[ESTADO] $detalleConsola")
        _chatMessages.update {
            it + ChatMessage(
                id = UUID.randomUUID().toString(),
                sender = "JARVIS",
                text = texto,
                timestamp = horaLocal()
            )
        }
        persistirHistorial()
    }

    private fun appendConsoleLog(sender: String, message: String) {
        _consoleLogs.update {
            it + ConsoleLog(
                id = UUID.randomUUID().toString(),
                timestamp = horaLocal(),
                sender = sender,
                message = message
            )
        }
    }

    /** Mantiene el efecto visible de la acción rápida (mensaje al chat + tarea) sin inventar el resultado. */
    private fun publishQuickActionResult(
        taskIdPrefix: String,
        sesionId: String?,
        chatText: String,
        taskTitle: String,
        taskDescription: String,
        agentName: String,
        priority: Priority,
        succeeded: Boolean,
        taskLogs: List<String>,
        streamedBubbleId: String? = null
    ) {
        val time = horaLocal()
        val message = ChatMessage(
            id = streamedBubbleId ?: UUID.randomUUID().toString(),
            sender = "JARVIS",
            text = chatText,
            timestamp = time
        )
        _chatMessages.update { list ->
            if (streamedBubbleId != null && list.any { it.id == streamedBubbleId }) {
                list.map { if (it.id == streamedBubbleId) message else it }
            } else {
                list + message
            }
        }
        persistirHistorial(sesionId)
        val task = AgentTask(
            id = "$taskIdPrefix-${UUID.randomUUID().toString().take(6)}",
            title = taskTitle,
            description = taskDescription,
            agentName = agentName,
            status = if (succeeded) TaskStatus.COMPLETED else TaskStatus.ERROR,
            priority = priority,
            progress = if (succeeded) 1.0f else 0.0f,
            createdAt = time,
            logs = taskLogs
        )
        _tasks.update { listOf(task) + it }
    }

    /**
     * Si algún turno de esta sesión obtuvo respuesta real del backend. No se lee de
     * `OllamaConfig.isConnected`: la config de fábrica trae `isConnected = true` sin haber medido
     * nada, y ese booleano se usaba para afirmar "runtime confirmado por inferencia previa" antes
     * del primer turno. Aquí sólo cuentan los turnos efectivamente intentados y registrados.
     */
    private fun runtimeConfirmadoPorInferencia(): Boolean = synchronized(turnosMedidos) {
        turnosMedidos.any { it.exito }
    }

    /** Estado verificable del agente, para que el modelo no tenga que inventárselo. */
    private fun runtimeSnapshot(): String {
        val config = _ollamaConfig.value
        val telemetry = _hardwareTelemetry.value
        val modfile = _jarvisModfile.value
        val tools = _tools.value
        // Cada campo sin medición se declara "sin medir": volcar el 0 de CPU o el -1 de batería
        // hacía que el modelo describiera como reales unos centinelas de "todavía no hubo sondeo".
        val cpuTexto = if (telemetry.cpuTotalJiffies > 0L) {
            "${telemetry.cpuUsagePercent}% de ${telemetry.cpuCores} núcleos (delta de /proc/stat)"
        } else {
            "sin medir (no hay dos lecturas de /proc/stat)"
        }
        val ramTexto = if (telemetry.ramTotalGb > 0f) "${telemetry.ramUsedGb}/${telemetry.ramTotalGb} GB"
        else "sin medir"
        val bateriaTexto = if (telemetry.batteryLevelPercent in 0..100) {
            "${telemetry.batteryLevelPercent}% a ${telemetry.batteryTemperatureC}°C"
        } else "sin medir"
        return "Runtime Ollama: ${config.hostUrl} | modelo='${config.modelName}' | " +
                "respuesta real confirmada=${runtimeConfirmadoPorInferencia()}\n" +
                "Modfile: baseModel='${modfile.baseModel}' | temperature=${modfile.temperature} | topP=${modfile.topP}\n" +
                "Telemetría: CPU $cpuTexto | RAM $ramTexto | batería $bateriaTexto | " +
                "${throughputTexto(telemetry.tokensPerSecond)} en la última inferencia\n" +
                "Herramientas MCP: ${tools.count { it.isEnabled }} activas de ${tools.size}\n" +
                "Tareas: ${_tasks.value.size} en total, ${_tasks.value.count { it.status == TaskStatus.RUNNING }} en curso, " +
                "${_tasks.value.count { it.status == TaskStatus.COMPLETED }} completadas"
    }

    suspend fun executeQuickActionSummarizeLogs() = chatTurnMutex.withLock {
        val sesionId = _sesionActiva.value
        val time = horaLocal()
        val logs = _consoleLogs.value
        val sample = logs.takeLast(QUICK_ACTION_LOG_SAMPLE)
        val sampleText = sample.joinToString("\n") { "[${it.timestamp}] ${it.sender}: ${it.message}" }
        val errorCount = logs.count { it.message.contains("error", ignoreCase = true) }

        val qaBubbleId = UUID.randomUUID().toString()
        val resultado = askModelStreamingInto(bubbleId = qaBubbleId,
            sesionId = sesionId,
            actionLabel = "Resumir registros",
            prompt = "Resume en pocas líneas estos registros REALES de la consola de CLAW " +
                    "(${logs.size} en total; se listan los últimos ${sample.size}). Cíñete a lo que aparece " +
                    "en el texto: no menciones subsistemas, aceleración NPU ni estados que no figuren.\n\n$sampleText",
            measuredFallback = "📋 [Resumen de Registros] Registros reales en consola: ${logs.size} " +
                    "($errorCount contienen la marca 'error'). No se generó resumen."
        )
        val (summaryText, succeeded) = resultado

        publishQuickActionResult(
            taskIdPrefix = "task-quick-logs",
            sesionId = sesionId,
            streamedBubbleId = qaBubbleId,
            chatText = summaryText,
            taskTitle = "Resumir Registros del Sistema",
            taskDescription = "Resumen pedido al modelo local a partir de los registros reales de la consola.",
            agentName = "Jarvis_LogAuditor",
            priority = Priority.MEDIUM,
            succeeded = succeeded,
            taskLogs = listOf(
                "[$time] Leyendo ${logs.size} eventos reales de la consola...",
                if (succeeded) "[$time] Resumen generado por '${resultado.runtime?.modeloUsado ?: _ollamaConfig.value.modelName}'."
                else "[$time] El runtime local no respondió; se publicó sólo el recuento real."
            )
        )
        actualizarSesionTrasTurno(sesionId, resultado.reply?.modelSelector, resultado.runtime)
    }

    suspend fun executeQuickActionAnalyzeCode() = chatTurnMutex.withLock {
        val sesionId = _sesionActiva.value
        val time = horaLocal()

        val qaBubbleId = UUID.randomUUID().toString()
        val resultado = askModelStreamingInto(bubbleId = qaBubbleId,
            sesionId = sesionId,
            actionLabel = "Analizar estado del agente",
            prompt = "El usuario pulsó la acción rápida 'Analizar Código'. En el teléfono no se ha " +
                    "ejecutado ningún análisis estático ni de AST, así que NO puedes informar de una " +
                    "auditoría de código ni de advertencias detectadas. A partir de estos datos REALES " +
                    "del runtime, describe brevemente el estado del agente y qué convendría revisar:\n\n" +
                    runtimeSnapshot(),
            measuredFallback = "💻 [Estado del Agente] No se ejecutó ningún análisis de código.\n" + runtimeSnapshot()
        )
        val (analysisText, succeeded) = resultado

        publishQuickActionResult(
            taskIdPrefix = "task-quick-code",
            sesionId = sesionId,
            streamedBubbleId = qaBubbleId,
            chatText = analysisText,
            taskTitle = "Analizar Código Fuente",
            taskDescription = "Estado real del runtime enviado al modelo local. No se ejecuta análisis estático en el dispositivo.",
            agentName = "Jarvis_CodeInspector",
            priority = Priority.HIGH,
            succeeded = succeeded,
            taskLogs = listOf(
                "[$time] Recopilando estado real del runtime y de las herramientas MCP...",
                if (succeeded) "[$time] Análisis generado por '${resultado.runtime?.modeloUsado ?: _ollamaConfig.value.modelName}'."
                else "[$time] El runtime local no respondió; se publicó el estado medido sin diagnóstico."
            )
        )
        actualizarSesionTrasTurno(sesionId, resultado.reply?.modelSelector, resultado.runtime)
    }

    suspend fun executeQuickActionCheckMemory() = chatTurnMutex.withLock {
        val sesionId = _sesionActiva.value
        val time = horaLocal()
        val memories = _memories.value
        val tokensEstimadosMemoria = memories.sumOf { it.tokenCount }
        val compacted = memories.count { it.isCompacted }
        val byCategory = memories.groupingBy { it.category }.eachCount()
            .entries.joinToString(", ") { "${it.key}=${it.value}" }
        val memorySnapshot = "Memorias almacenadas: ${memories.size}\n" +
                "Tokens estimados (≈ caracteres ÷ 4, no tokens medidos): $tokensEstimadosMemoria\n" +
                "Entradas compactadas: $compacted de ${memories.size}\n" +
                "Por categoría: ${byCategory.ifBlank { "ninguna" }}\n" +
                "Contenido:\n" + memories.take(QUICK_ACTION_MEMORY_SAMPLE)
            .joinToString("\n") { " - [${it.category}] ${it.key}: ${it.value.take(160)} (≈${it.tokenCount} tokens)" }

        val qaBubbleId = UUID.randomUUID().toString()
        val resultado = askModelStreamingInto(bubbleId = qaBubbleId,
            sesionId = sesionId,
            actionLabel = "Comprobar memoria",
            prompt = "Informa al usuario sobre la memoria de trabajo de CLAW usando únicamente estos " +
                    "datos reales. No menciones almacenes vectoriales, tasas ni estados que no aparezcan " +
                    "aquí:\n\n$memorySnapshot",
            measuredFallback = "🧠 [Comprobación de Memoria] $memorySnapshot"
        )
        val (memText, succeeded) = resultado

        publishQuickActionResult(
            taskIdPrefix = "task-quick-mem",
            sesionId = sesionId,
            streamedBubbleId = qaBubbleId,
            chatText = memText,
            taskTitle = "Comprobar Memoria de Trabajo",
            taskDescription = "Inventario real de la memoria enviado al modelo local.",
            agentName = "Jarvis_MemoryKeeper",
            priority = Priority.MEDIUM,
            succeeded = succeeded,
            taskLogs = listOf(
                "[$time] Verificando ${memories.size} elementos reales de memoria (≈$tokensEstimadosMemoria tokens estimados)...",
                if (succeeded) "[$time] Informe generado por '${resultado.runtime?.modeloUsado ?: _ollamaConfig.value.modelName}'."
                else "[$time] El runtime local no respondió; se publicó el inventario real."
            )
        )
        actualizarSesionTrasTurno(sesionId, resultado.reply?.modelSelector, resultado.runtime)
    }

    fun addFileAttachment(fileName: String, fileType: String, sizeKb: Int, summary: String) {
        val newFile = FileAttachmentItem(
            id = "file-" + UUID.randomUUID().toString().take(6),
            fileName = fileName,
            fileType = fileType,
            sizeKb = sizeKb,
            contentSummary = summary,
            // Nadie abre el fichero ni lo parsea en esta ruta: anunciarlo como analizado hacia
            // que el usuario creyera que su contenido ya estaba en el contexto del modelo.
            isParsedByJarvis = false
        )
        _fileAttachments.update { listOf(newFile) + it }
        appendConsoleLog(
            "FILE_ATTACHMENT",
            "[SIN PARSEAR] '$fileName' quedó en la lista como referencia. Ningún byte se leyó ni se " +
                "envió al modelo; no hay selector de ficheros ni parser en esta ruta."
        )
    }

    /**
     * Guarda la configuracion de inferencia. `proveedor` y `apiKey` son opcionales para no romper
     * a quien solo queria cambiar el host.
     *
     * Devuelve false si el proveedor pedido no existe: la interfaz necesita poder decir "no se
     * guardo" en vez de mostrar el valor que el usuario escribio y seguir hablando con el viejo.
     */
    fun updateOllamaConfig(
        hostUrl: String,
        modelName: String,
        webhookUrl: String,
        useFallback: Boolean,
        proveedor: String? = null,
        apiKey: String? = null
    ): Boolean {
        if (proveedor != null && !OllamaConfig.esProveedorValido(proveedor)) {
            appendConsoleLog(
                "CONFIG",
                "[NO GUARDADO] Proveedor '$proveedor' no existe en esta build. Los validos son " +
                        "${OllamaConfig.PROVEEDORES.joinToString()}. Se conserva " +
                        "'${_ollamaConfig.value.proveedor}'."
            )
            return false
        }
        synchronized(this) {
            val previo = _ollamaConfig.value
            val proveedorNuevo = proveedor ?: previo.proveedor
            val mismoOrigen = proveedorNuevo == previo.proveedor && mismoOrigenHttp(previo.hostUrl, hostUrl)
            val candidata = previo.copy(
                hostUrl = hostUrl,
                modelName = modelName,
                openClawWebhookUrl = webhookUrl,
                useOnDeviceLiteRTFallback = useFallback,
                proveedor = proveedorNuevo,
                // Una credencial pertenece a su origen: cambiarlo sin clave explícita la retira,
                // en vez de reenviarla al host o proveedor nuevo. Una clave vacía explícita sí vale.
                apiKey = apiKey ?: if (mismoOrigen) previo.apiKey else ""
            )
            val cambioDeRuntime = identidadRuntime(previo) != identidadRuntime(candidata)
            val nueva = if (cambioDeRuntime) candidata.copy(isConnected = false) else candidata
            _ollamaConfig.value = nueva
            if (cambioDeRuntime) {
                _hardwareTelemetry.update { it.copy(tokensPerSecond = 0f, totalContextTokens = 0) }
            }
            configStore.save(nueva)
            // El widget muestra el modelo leyendolo de las preferencias, pero solo se redibuja cuando
            // el sistema lo llama. Sin este evento el rotulo queda viejo hasta el siguiente ciclo de
            // actualizacion del launcher, que puede ser media hora.
            if (nueva.modelName != previo.modelName) {
                com.example.clawcode.core.EventBus.tryPublish(
                    com.example.clawcode.core.AppEvent.ModelChanged(nueva.modelName)
                )
            }
        }
        return true
    }

    suspend fun simulateWhatsAppIncoming(
        phoneName: String,
        messageText: String,
        mobileActionEngine: MobileActionEngine
    ) = chatTurnMutex.withLock {
        val time = horaLocal()
        val (actionName, params) = mobileActionEngine.parseNaturalLanguageToFunctionCall(messageText)
        val (success, actionResult) = mobileActionEngine.executeActionIntent(actionName, params)

        // El puente de WhatsApp no está abierto en esta build: no entra ningún payload real y no
        // sale nada del teléfono. Lo que sí ocurre de verdad es el turno contra el runtime local,
        // así que eso es lo que se guarda en la bandeja de la demo.
        val modelResult = askModelWithRealContext(
            actionLabel = "mensaje entrante (demo)",
            prompt = "Mensaje de la demo del puente, atribuido a '$phoneName': \"$messageText\".\n" +
                    (if (success) "Acción del sistema ejecutada: $actionName con $params. Resultado: $actionResult"
                     else "Ninguna acción del sistema se ejecutó. Detalle: $actionResult") +
                    "\nRedacta la respuesta que recibiría ese usuario. No afirmes que el mensaje " +
                    "se envió por WhatsApp ni que se ejecutó algo que no aparece arriba.",
            measuredFallback = "Sin respuesta: el runtime local no respondió y, además, no hay " +
                    "ningún puente de WhatsApp abierto que envíe mensajes.",
            turnLabel = "Demo WhatsApp"
        )

        val newMsg = WhatsAppMessage(
            id = "wa-" + UUID.randomUUID().toString().take(6),
            senderPhone = "+000 (demo local, ningún número real)",
            senderName = phoneName,
            content = messageText,
            timestamp = time,
            actionTriggered = if (success) actionName else "",
            responseSent = if (modelResult.answered) {
                "NO ENVIADA por WhatsApp (ninguna conexión abierta). El runtime local " +
                        "'${modelResult.reply?.model ?: modelResult.runtime?.modeloUsado ?: _ollamaConfig.value.modelName}' respondió: ${modelResult.text.take(180)}"
            } else {
                "NO ENVIADA: sin runtime local y sin puente de WhatsApp."
            }
        )

        _whatsAppMessages.update { listOf(newMsg) + it }

        val log = ConsoleLog(
            id = UUID.randomUUID().toString(),
            timestamp = time,
            sender = "OpenClawBridge",
            message = "[WHATSAPP_DEMO_LOCAL] Mensaje de '$phoneName' procesado sólo localmente: " +
                    "acción=$actionName ejecutada=$success ($actionResult) | " +
                    (if (modelResult.answered) "respuesta del modelo '${modelResult.reply?.model ?: modelResult.runtime?.modeloUsado ?: _ollamaConfig.value.modelName}'"
                     else "sin respuesta del runtime") +
                    " | Ningún payload salió del teléfono."
        )
        _consoleLogs.update { it + log }
    }

    suspend fun runAsyncAgentTaskLoop(
        prompt: String,
        mobileActionEngine: MobileActionEngine
    ) = chatTurnMutex.withLock {
        val time = horaLocal()
        val taskId = "task-" + UUID.randomUUID().toString().take(6)

        val config = _ollamaConfig.value
        val newTask = AgentTask(
            id = taskId,
            title = "JARVIS Async Loop: $prompt",
            description = "Bucle autónomo: acción del SO + inferencia REAL contra ${config.modelName} en ${config.hostUrl}",
            agentName = _jarvisModfile.value.agentName,
            status = TaskStatus.RUNNING,
            priority = Priority.HIGH,
            progress = 0.1f,
            createdAt = time,
            // No hay detector de wake-word en la app: esto lo dispara siempre una accion del usuario.
            logs = listOf("[$time][ASYNC_INIT] Bucle de agente iniciado por solicitud del usuario (no hay detector de wake-word).")
        )
        _tasks.update { listOf(newTask) + it }
        recalculateStats()

        ejecutarTarea(taskId, prompt, mobileActionEngine)
    }

    /**
     * Cuerpo común del bucle: ejecuta la acción del sistema operativo (si la hay) y consulta al
     * modelo. El estado final depende de lo que ocurrió de verdad, no de una plantilla.
     */
    private suspend fun ejecutarTarea(
        taskId: String,
        prompt: String,
        mobileActionEngine: MobileActionEngine?
    ) {
        val (actionName, params) = mobileActionEngine?.parseNaturalLanguageToFunctionCall(prompt)
            ?: Pair("", emptyMap<String, String>())
        val (success, resultMsg) = mobileActionEngine?.executeActionIntent(actionName, params)
            ?: Pair(false, "Sin motor de acciones en esta ruta: no se interpretó ninguna intención del SO.")
        val time2 = horaLocal()

        val actionLog = if (success) {
            "[$time2][MOBILE_ACTION_EXECUTED] Acción '$actionName' ejecutada de forma asíncrona: $resultMsg"
        } else {
            "[$time2][MOBILE_ACTION_FAILED] Acción '$actionName' NO ejecutada. Motivo: $resultMsg"
        }
        _tasks.update { list ->
            list.map {
                if (it.id == taskId) {
                    it.copy(progress = 0.5f, logs = it.logs + actionLog)
                } else it
            }
        }

        val actionContext = if (success) {
            "Acción ejecutada en el dispositivo: $actionName con argumentos $params.\n" +
                    "Resultado devuelto por el sistema: $resultMsg."
        } else {
            "Acción del sistema intentada y FALLIDA: $actionName con argumentos $params.\n" +
                    "Motivo devuelto por el sistema: $resultMsg.\n" +
                    "No afirmes que se ejecutó ni inventes su resultado."
        }
        val modelPrompt = "Tarea asíncrona del agente: \"$prompt\".\n$actionContext\n" +
                "Resume en dos líneas qué se hizo y qué queda pendiente. No inventes pasos."
        val measuredFallback = if (success) {
            "Acción '$actionName' ejecutada en el sistema: $resultMsg. " +
                    "Ningún modelo revisó la tarea porque el runtime local no respondió."
        } else {
            "Acción '$actionName' NO ejecutada. Motivo: $resultMsg. " +
                    "Ningún modelo revisó la tarea porque el runtime local no respondió."
        }
        val modelResult = askModelWithRealContext(
            actionLabel = "Bucle asíncrono",
            prompt = modelPrompt,
            measuredFallback = measuredFallback,
            turnLabel = "Bucle asíncrono"
        )
        val modelText = modelResult.text
        val modelAnswered = modelResult.answered
        val time3 = horaLocal()
        val finalStatus = if (success) TaskStatus.COMPLETED else TaskStatus.ERROR
        val finalProgress = when {
            success -> 1.0f
            modelAnswered -> 0.5f
            else -> 0.0f
        }
        val resultLog = when {
            success && modelAnswered ->
                "[$time3][ASYNC_DONE] Acción completada e inferencia REAL del modelo añadida al resultado."
            success ->
                "[$time3][ASYNC_NO_MODEL] Acción completada. Ningún modelo la revisó porque el runtime no respondió."
            modelAnswered ->
                "[$time3][ASYNC_ERROR] La acción falló. El modelo aportó análisis, pero no cambia el resultado del sistema."
            else ->
                "[$time3][ASYNC_ERROR] La acción falló y el runtime no respondió; no hay análisis de IA."
        }
        _tasks.update { list ->
            list.map {
                if (it.id == taskId) {
                    it.copy(
                        status = finalStatus,
                        progress = finalProgress,
                        logs = it.logs + resultLog + "[$time3][ASYNC_RESULT] $modelText"
                    )
                } else it
            }
        }

        val runtimeDelModelo = modelResult.runtime
        val runtimeLabel = "${runtimeDelModelo?.cliente?.nombre ?: nombreProveedorActivo()} " +
                "${runtimeDelModelo?.config?.hostUrl ?: _ollamaConfig.value.hostUrl} " +
                "(modelo '${modelResult.reply?.model ?: runtimeDelModelo?.modeloUsado ?: _ollamaConfig.value.modelName}')"
        val consoleLog = ConsoleLog(
            id = UUID.randomUUID().toString(),
            timestamp = time3,
            sender = "JARVIS_ASYNC_WORKER",
            message = if (modelAnswered) {
                "[ASYNC_AGENT_TURN] Tarea asíncrona: acción '$actionName' " +
                        "${if (success) "completada" else "fallida"} + inferencia REAL vía $runtimeLabel: " +
                        "$prompt -> $resultMsg"
            } else if (success) {
                "[ASYNC_AGENT_ACTION_ONLY] Tarea asíncrona: se completó la acción '$actionName' ($resultMsg) " +
                        "pero el runtime local no respondió; no hay análisis de IA en este resultado."
            } else {
                "[ASYNC_AGENT_ACTION_FAILED] Tarea asíncrona: la acción '$actionName' NO se ejecutó " +
                        "($resultMsg) y el runtime local no respondió."
            }
        )
        _consoleLogs.update { it + consoleLog }

        val memoryResult = if (success) "Completado" else "Fallido"
        val modelNote = if (modelAnswered) "El modelo aportó análisis." else "El runtime no respondió."
        addMemory(
            "jarvis_async_last_run",
            "AutonomousAgent",
            "$memoryResult '$prompt' -> $resultMsg. $modelNote"
        )
        recalculateStats()
    }

    fun addTask(title: String, description: String, agentName: String, priority: Priority) {
        val newTask = AgentTask(
            id = "task-" + UUID.randomUUID().toString().take(6),
            title = title,
            description = description,
            agentName = agentName,
            status = TaskStatus.PENDING,
            priority = priority,
            progress = 0f,
            createdAt = horaLocal(),
            logs = listOf("[INIT] Tarea encolada. Ningún proceso la recoge solo: se ejecuta con " +
                "«Ejecutar» en la pantalla de tareas.")
        )
        _tasks.update { listOf(newTask) + it }
        recalculateStats()
    }

    /**
     * Ejecuta una tarea que ya existe. Antes este botón no ejecutaba nada y lo declaraba con un
     * log; ahora hay un ejecutor real: la acción del SO (si el motor está disponible) y el turno
     * de inferencia contra el proveedor configurado.
     */
    suspend fun runTask(taskId: String, mobileActionEngine: MobileActionEngine?): Boolean = chatTurnMutex.withLock {
        val tarea = _tasks.value.firstOrNull { it.id == taskId }
        if (tarea == null) {
            appendConsoleLog("TASK_EXECUTOR", "[NO EXISTE] No hay ninguna tarea con el id '$taskId'.")
            return false
        }
        if (tarea.status == TaskStatus.RUNNING) {
            appendConsoleLog("TASK_EXECUTOR", "[EN CURSO] La tarea '$taskId' ya se está ejecutando.")
            return false
        }
        _tasks.update { list ->
            list.map {
                if (it.id == taskId) {
                    it.copy(
                        status = TaskStatus.RUNNING,
                        progress = 0.1f,
                        logs = it.logs + "[${horaLocal()}][TASK_STARTED] Ejecutando '${it.title}'."
                    )
                } else it
            }
        }
        recalculateStats()
        ejecutarTarea(taskId, tarea.title, mobileActionEngine)
        true
    }

    fun completeTask(taskId: String) {
        _tasks.update { list ->
            list.map { task ->
                if (task.id == taskId) {
                    // Nadie ejecutó la tarea para poder decir "succeeded": esto es una marca
                    // manual del usuario. Los "artifacts stored in Claw Memory" tampoco existen:
                    // ninguna ruta guarda artefactos en la bóveda al cerrar una tarea.
                    task.copy(
                        status = TaskStatus.COMPLETED,
                        progress = 1.0f,
                        logs = task.logs + "[MARCA MANUAL] Marcada como completada desde la interfaz: " +
                            "ninguna ejecución real la respalda y no se almacenó ningún artefacto."
                    )
                } else task
            }
        }
        recalculateStats()
    }

    fun toggleTool(toolId: String) {
        _tools.update { list ->
            list.map { tool ->
                if (tool.id == toolId) {
                    tool.copy(isEnabled = !tool.isEnabled)
                } else tool
            }
        }
    }

    suspend fun compactMemory() = chatTurnMutex.withLock {
        // Antes esto dormía 1,2 s y multiplicaba el conteo por 0,45: publicaba un ahorro que ningún
        // texto reflejaba. Ahora llama de verdad al proveedor configurado y, si no responde, no
        // toca la bóveda y dice por qué.
        val pendientes = _memories.value.filterNot { it.isCompacted }
        _isCompacting.value = true
        try {
            if (pendientes.size < 2) {
                appendConsoleLog(
                    "MEMORY_COMPACT",
                    "[NADA QUE HACER] Hay ${_memories.value.size} entradas (${pendientes.size} sin " +
                        "compactar). Compactar necesita al menos dos entradas que resumir; no se ha " +
                        "llamado a ningún modelo y nada cambió."
                )
                return
            }

            val config = _ollamaConfig.value
            val runtime = RuntimeTurno(config, cerebroActivo(config))
            val original = pendientes.sumOf { it.tokenCount }
            val textoPendiente = pendientes.joinToString("\n") { "${it.key}: ${it.value}" }

            val resumen = runtime.cliente.chat(
                OllamaChatRequest(
                    hostUrl = config.hostUrl,
                    model = config.modelName,
                    systemPrompt = "Resume en un solo párrafo en español las notas de memoria que se " +
                        "te den. No añadas información que no esté en ellas.",
                    history = emptyList(),
                    userText = textoPendiente,
                    temperature = 0.2f,
                    topP = _jarvisModfile.value.topP,
                    stopTokens = listOf("[/INST]"),
                    maxTokens = 256
                )
            )

            if (resumen.isFailure) {
                appendConsoleLog(
                    "MEMORY_COMPACT",
                    "[FALLIDA] El proveedor '${runtime.cliente.nombre}' no respondió: " +
                        "${resumen.exceptionOrNull()?.message}. Las ${pendientes.size} entradas siguen " +
                        "con su texto y su conteo original ($original tokens); no se liberó nada."
                )
                return
            }

            val textoResumen = resumen.getOrNull()?.text?.trim().orEmpty()
            if (textoResumen.isEmpty()) {
                appendConsoleLog(
                    "MEMORY_COMPACT",
                    "[FALLIDA] El proveedor devolvió un resumen vacío; la bóveda no se modificó " +
                        "($original tokens siguen en ${pendientes.size} entradas)."
                )
                return
            }

            val tokensResumen = (textoResumen.length / 4).coerceAtLeast(1)
            if (tokensResumen >= original) {
                appendConsoleLog(
                    "MEMORY_COMPACT",
                    "[RECHAZADO] El resumen no reduce el conteo estimado: $original -> $tokensResumen tokens. " +
                            "Las ${pendientes.size} entradas originales se conservan."
                )
                return
            }

            // El resumen entra como una entrada marcada isCompacted y las originales salen de la
            // bóveda: así el ahorro se puede leer, no sólo contarlo.
            val compactada = MemoryItem(
                id = "mem-" + UUID.randomUUID().toString().take(6),
                key = "resumen-memoria",
                category = "Core",
                value = textoResumen,
                tokenCount = tokensResumen,
                isCompacted = true,
                updatedAt = horaLocal()
            )
            _memories.update { lista ->
                lista.filterNot { it.id in pendientes.map { p -> p.id } } + compactada
            }
            recalculateStats()
            appendConsoleLog(
                "MEMORY_COMPACT",
                "[HECHO] ${pendientes.size} entradas resumidas por '${runtime.cliente.nombre}' en 1. " +
                    "Tokens: $original -> ${stats.value.totalMemoryTokens} (recalculados sobre el texto " +
                    "guardado, no multiplicados)."
            )
        } finally {
            // El flags goberna el botón "Compactar" de MemoryScreen y su rótulo de trabajo. Con los
            // seis retornos manuales de antes, una cancelación a mitad del turno del proveedor lo
            // dejaba en true para siempre: la pantalla mostraba "Compactando…" sobre un trabajo que
            // ya no existía.
            _isCompacting.value = false
        }
    }

    /**
     * Carga la bóveda guardada en disco. La semilla de fábrica está vacía
     * (`initialMemories() = emptyList()`), así que "todavía no se tocó nada" es exactamente
     * "la lista está vacía": si el usuario añadió algo mientras el disco cargaba, esa escritura
     * manda y la hidratación se aparta en vez de pisarla o de duplicarla.
     */
    fun hidratarMemoria(guardadas: List<MemoryItem>) {
        if (guardadas.isEmpty() || _memories.value.isNotEmpty()) return
        _memories.value = guardadas
        recalculateStats()
    }

    /**
     * Un fallo leyendo la bóveda del disco tiene que verse: si se traga en silencio, la pantalla
     * muestra "Bóveda vacía" y el usuario lee "no había nada guardado" cuando en realidad la
     * lectura falló. Aquí no se borra nada del disco.
     */
    fun informarFalloCargaMemoria(causa: String) {
        appendConsoleLog(
            "MEMORY_LOAD",
            "[FALLO] No se pudo leer la bóveda guardada: $causa. La sesión sigue en memoria; no se " +
                "borró nada del disco."
        )
    }

    /**
     * Lo mismo para el writing: si la bóveda no se guarda, el usuario tiene que saber que lo que
     * ve en pantalla no va a seguir ahí al reiniciar. Sin esto, "guardar" vuelve a significar
     * "supuestamente".
     */
    fun informarFalloGuardadoMemoria(causa: String) {
        appendConsoleLog(
            "MEMORY_SAVE",
            "[FALLO] No se pudo guardar la bóveda (${_memories.value.size} entradas): $causa. Lo que " +
                "estás viendo está sólo en memoria y se perderá al cerrar la app."
        )
    }

    fun addMemory(key: String, category: String, value: String) {
        val newMem = MemoryItem(
            id = "mem-" + UUID.randomUUID().toString().take(6),
            key = key,
            category = category,
            value = value,
            // Estimacion burda (4 caracteres por token), no una tokenizacion. El orden de
            // magnitud anterior (length * 4) inflaba el numero por dieciseis.
            tokenCount = (value.length / 4).coerceAtLeast(1),
            isCompacted = false,
            updatedAt = horaLocal()
        )
        _memories.update { listOf(newMem) + it }
        recalculateStats()
    }

    fun clearConsoleLogs() {
        _consoleLogs.value = emptyList()
    }

    fun injectSimulatedLog(sender: String, message: String) {
        val time = horaLocal()
        val simLog = ConsoleLog(
            id = UUID.randomUUID().toString(),
            timestamp = time,
            sender = sender,
            message = message
        )
        _consoleLogs.update { it + simLog }
    }

    /**
     * `/diag` medía de verdad nada: devolvía cuatro líneas "PASSED" escritas a mano, incluida
     * "NPU LiteRT Acceleration -> PASSED (0.42s)" para un acelerador que esta app no usa. Aquí se
     * sondean el runtime y el modelo configurados, con su latencia real, para que el diagnóstico
     * sirva al usuario en lugar de tranquilizarle.
     */
    /**
     * El puente con WhatsApp es sólo una URL guardada en ajustes: esta build no abre ningún socket
     * ni recibe payloads. `/bridge` escribía "Socket State: CONNECTED" y `/bridge test` un
     * "HTTP 200 OK -> Forwarded to Jarvis Agent" inventados, justo el bloqueo que el usuario viene
     * a diagnosticar. Ahora se informa de lo comprobable.
     */
    private fun bridgeStatusReport(): String {
        val config = _ollamaConfig.value
        val measuredTps = _hardwareTelemetry.value.tokensPerSecond
        val runtimeState = if (measuredTps.isFinite() && measuredTps > 0f) {
            "respondió en el último turno medido (${throughputTexto(measuredTps)})"
        } else {
            "sin medir todavía: el runtime no informó tokens/s"
        }
        return "[PUENTE OPENCLAW WHATSAPP]\n" +
                " • Webhook configurado: ${config.openClawWebhookUrl}\n" +
                " • Estado del socket: NUNCA ABIERTO — esta app no establece ninguna conexión con el webhook ni recibe payloads.\n" +
                " • Runtime que sí atiende los turnos: '${config.modelName}' en ${config.hostUrl} ($runtimeState)\n" +
                " • Falta en el repo: un servicio que reciba el webhook y llame a este motor. Sin eso ningún mensaje de WhatsApp entra."
    }

    /**
     * La prueba del puente ya no finge un 200 OK: deja claro que no viaja ningún payload y ejecuta
     * lo que sí existe, un turno real contra el runtime local, con su latencia y throughput medidos.
     */
    private suspend fun runBridgeTurnProbe(): String = chatTurnMutex.withLock {
        val config = _ollamaConfig.value
        val runtime = RuntimeTurno(config, cerebroActivo(config))
        val modfile = _jarvisModfile.value
        val result = runtime.cliente.chat(
            OllamaChatRequest(
                hostUrl = config.hostUrl,
                model = config.modelName,
                systemPrompt = modfile.systemPrompt,
                history = emptyList(),
                userText = "Responde en una línea corta qué runtime te está dando respuesta.",
                temperature = modfile.temperature,
                topP = modfile.topP,
                stopTokens = modfile.stopTokens,
                maxTokens = MAX_GENERATED_TOKENS
            )
        )
        return "[PRUEBA DEL PUENTE OPENCLAW]\n" +
                " • Payload de WhatsApp enviado: NINGUNO — ${config.openClawWebhookUrl} no tiene ninguna conexión abierta.\n" +
                result.fold(
                    onSuccess = { reply ->
                        " • Turno real ejecutado contra '${reply.model}' en ${config.hostUrl}: " +
                                "${reply.latencyMs} ms, ${throughputTexto(reply.tokensPerSecond)}.\n" +
                                " • Lo que respondió el modelo: ${reply.text.take(200)}"
                    },
                    onFailure = { error ->
                        " • El runtime local no respondió (${error.message ?: error.javaClass.simpleName}): " +
                                "la prueba del puente no puede completarse."
                    }
                )
    }

    private suspend fun runRuntimeDiagnosticSuite(): String {
        val config = _ollamaConfig.value
        val etiqueta = OllamaConfig.etiquetaProveedor(config.proveedor)
        val startedAt = System.currentTimeMillis()
        // El sondeo corto de /api/tags sólo vale para Ollama: con otro proveedor preguntaba a una
        // ruta que ese servidor no tiene y declaraba caído un runtime que sí respondía.
        val probe = if (config.proveedor == OllamaConfig.PROVEEDOR_OLLAMA) {
            hostProbeClient.listCompletionModels(config.hostUrl)
        } else {
            cerebroActivo(config).listCompletionModels(config.hostUrl)
        }
        val elapsedMs = System.currentTimeMillis() - startedAt
        val localModels = probe.getOrNull()?.filterNot { it.isCloudStub }.orEmpty()

        val runtimeLine = probe.fold(
            onSuccess = {
                " • Runtime local: OK en ${config.hostUrl} (${elapsedMs} ms medidos) | " +
                        "${localModels.size} modelos locales: " +
                        localModels.joinToString { it.name }.ifBlank { "ninguno" }
            },
            onFailure = { error ->
                " • Runtime local: SIN RESPUESTA en ${config.hostUrl} (${elapsedMs} ms) -> " +
                        "${error.javaClass.simpleName}: ${error.message ?: "sin mensaje"}"
            }
        )

        val modelLine = probe.getOrNull()?.let { served ->
            if (served.any { it.name == config.modelName })
                " • Modelo configurado '${config.modelName}': disponible en el servidor"
            else
                " • Modelo configurado '${config.modelName}': NO existe aquí; el primer turno se " +
                        "auto-resolverá al modelo local más ligero"
        } ?: " • Modelo configurado '${config.modelName}': sin comprobar (el servidor no respondió)"

        val measuredTps = _hardwareTelemetry.value.tokensPerSecond
        val inferenceLine = " • Última inferencia: " +
                if (measuredTps.isFinite() && measuredTps > 0f) "${throughputTexto(measuredTps)} vía $etiqueta"
                else "sin medir (el runtime no informó tokens/s)"

        val webhookLine = " • Webhook OpenClaw: " +
                if (config.openClawWebhookUrl.isNotBlank()) config.openClawWebhookUrl
                else "no configurado"

        val overallLine = if (probe.isSuccess && localModels.isNotEmpty()) {
            " • Overall: el chat puede invocar inferencia REAL en este momento."
        } else {
            " • Overall: sin runtime local accesible; el chat emitirá la reserva estática hasta " +
                    "que $etiqueta responda en ${config.hostUrl}."
        }

        return "[DIAGNOSTIC SUITE RUNNER]\n" +
                runtimeLine + "\n" +
                modelLine + "\n" +
                inferenceLine + "\n" +
                " • Memoria Vault: ${_memories.value.size} entradas / " +
                "${_memories.value.sumOf { it.tokenCount }} tokens\n" +
                " • Tareas: ${_tasks.value.size} (${_tasks.value.count { it.status == TaskStatus.RUNNING }} en ejecución)\n" +
                "$webhookLine\n" +
                overallLine
    }

    /**
     * Estado del motor escrita con datos medidos. Se comparte entre `/sys status` y cualquier
     * texto con "status"/"estado" porque antes la rama genérica de `/sys` se evaluaba primero y
     * `/sys status` devolvía telemetría: la ayuda de la app promete ese comando y no existía.
     */
    private fun runtimeStatusReport(): String =
        "[DIAGNOSTIC REPORT]\n" +
        " • Model Engine REAL: ${_ollamaConfig.value.modelName} @ ${_ollamaConfig.value.hostUrl} " +
        "(${if (runtimeConfirmadoPorInferencia()) "runtime confirmado por inferencia previa" else "sin inferencia confirmada todavía"})\n" +
        " • Throughput medido: ${throughputTexto(_hardwareTelemetry.value.tokensPerSecond)}\n" +
        " • WhatsApp Bridge: Webhook ${_ollamaConfig.value.openClawWebhookUrl.ifBlank { "no configurado" }} " +
        "(la app no abre su propio socket: lo recibe el servidor OpenClaw)\n" +
        " • Mobile Action Intents: dispatcher cableado en el motor; si un turno lo usó, aparece en la consola\n" +
        " • Memory Token Compactor: ${_memories.value.size} entradas / " +
        "${_memories.value.count { it.isCompacted }} compactadas\n" +
        " • Health Status: ${_consoleLogs.value.count { it.message.contains("[ERROR") } } errores registrados en consola"

    suspend fun sendConsolePrompt(
        userMessage: String,
        mobileActionEngine: com.example.clawcode.engine.MobileActionEngine? = null
    ) {
        val time = horaLocal()
        val trimmed = userMessage.trim()
        val lower = trimmed.lowercase()

        val userLog = ConsoleLog(
            id = UUID.randomUUID().toString(),
            timestamp = time,
            sender = "User",
            message = trimmed
        )
        _consoleLogs.update { it + userLog }

        val commandSender = when {
            lower.startsWith("/sys") || lower.startsWith("sys") -> "SystemEngine"
            lower.startsWith("/intent") || lower.startsWith("intent") -> "MobileIntentDispatcher"
            lower.startsWith("/agent") || lower.startsWith("agent") -> "QwenAgentModel"
            lower.startsWith("/bridge") || lower.startsWith("bridge") -> "OpenClawWebhook"
            lower.startsWith("/diag") || lower.startsWith("diag") || lower.contains("error") || lower.contains("fallo") -> "DiagnosticSuite"
            else -> "ClawEngine"
        }

        val responseMessage = when {
            // System Commands
            lower == "/sys clear" || lower == "clear" || lower == "limpiar" -> {
                _consoleLogs.value = emptyList()
                "[SYSTEM] Consola de diagnóstico limpiada correctamente."
            }
            lower.startsWith("/sys memory") -> {
                val memories = _memories.value
                val compacted = memories.count { it.isCompacted }
                val ratioPct = if (memories.isNotEmpty()) compacted * 100 / memories.size else 0
                "[SYSTEM MEMORY REPORT]\n" +
                " • Vault Tokens (estimados, ≈ caracteres ÷ 4): ${memories.sumOf { it.tokenCount }}\n" +
                " • Compacted Entries: $compacted / ${memories.size}\n" +
                " • Compaction Ratio: $ratioPct% de las entradas guardadas\n" +
                " • Estado: ${if (memories.isEmpty()) "sin entradas guardadas todavía" else "${memories.size} entradas en el store local de esta app"}"
            }
            lower.startsWith("/sys status") -> runtimeStatusReport()
            lower.startsWith("/sys") || lower == "sys" -> {
                val t = _hardwareTelemetry.value
                val cpuLoadText = if (t.cpuTotalJiffies > 0L) {
                    "${t.cpuUsagePercent}% (delta de /proc/stat entre dos sondeos)"
                } else {
                    "sin medir (aún no hay dos lecturas de /proc/stat)"
                }
                val ramText = if (t.ramTotalGb > 0f) "${t.ramUsedGb} GB / ${t.ramTotalGb} GB (sondeo real de ActivityManager)"
                else "sin medir todavía"
                val batteryText = if (t.batteryLevelPercent in 0..100) "${t.batteryLevelPercent}% (${t.batteryTemperatureC}°C) — sondeo real de BatteryManager"
                else "sin medir todavía"
                "[SYSTEM TELEMETRY]\n" +
                " • CPU: ${t.cpuCores} núcleos disponibles, carga $cpuLoadText\n" +
                " • RAM: $ramText\n" +
                " • Acelerador de inferencia: ${t.npuGpuAccelerator}\n" +
                " • Batería: $batteryText"
            }

            // Intent Commands
            lower.startsWith("/intent open") -> {
                val appTarget = trimmed.removePrefix("/intent open").trim()
                when {
                    appTarget.isBlank() ->
                        "[MOBILE INTENT] Uso: /intent open <nombre_app> (Ej: /intent open gmail)"
                    mobileActionEngine == null ->
                        "[MOBILE INTENT NO EJECUTADO] Esta ruta de la consola no recibió el motor de " +
                            "acciones del sistema, así que no se lanzó ninguna app."
                    else -> {
                        val (abrio, detalle) = mobileActionEngine.launchAppByName(appTarget)
                        "[MOBILE INTENT ${if (abrio) "EJECUTADO" else "NO EJECUTADO"}]\n" +
                            " • Objetivo: '$appTarget'\n" +
                            " • Resultado: $detalle"
                    }
                }
            }
            lower.startsWith("/intent flash") -> {
                val encender = !lower.contains("off")
                if (mobileActionEngine == null) {
                    "[MOBILE INTENT NO EJECUTADO] Sin motor de acciones en esta ruta: la linterna no cambió."
                } else {
                    val (ok, detalle) = mobileActionEngine.executeActionIntent(
                        "toggle_flashlight",
                        mapOf("state" to if (encender) "on" else "off")
                    )
                    "[MOBILE INTENT ${if (ok) "EJECUTADO" else "FALLO"}]\n • Linterna: $detalle"
                }
            }
            lower.startsWith("/intent") -> {
                val catalogo = mobileActionEngine?.getActionCatalog()
                "[MOBILE INTENTS]\n" +
                    (if (catalogo == null)
                        " • Sin motor de acciones en esta ruta: no se puede listar lo que el sistema admite.\n"
                    else
                        " • Acciones declaradas en el catálogo: ${catalogo.size}\n" +
                        " • Cada una ejecuta un Intent del sistema solo si el teléfono lo resuelve; si no, se informa como fallo.\n") +
                    " • Sintaxis: /intent open <app> | /intent flash on|off"
            }

            // Agent Commands
            lower.startsWith("/agent model") ->
                "[AGENT MODEL CONFIG]\n" +
                " • Runtime que atiende los turnos: '${_ollamaConfig.value.modelName}' en ${_ollamaConfig.value.hostUrl} (HTTP; esta build no carga LiteRT/GGUF en el proceso)\n" +
                " • Model Name (modfile): ${_jarvisModfile.value.baseModel}\n" +
                " • Agent Name: ${_jarvisModfile.value.agentName}\n" +
                " • Temperature: ${_jarvisModfile.value.temperature} | TopP: ${_jarvisModfile.value.topP}\n" +
                " • Estilo de Voz TTS: ${_jarvisModfile.value.voiceStyle} (Tono: ${_jarvisModfile.value.pitchMultiplier}x, Velocidad: ${_jarvisModfile.value.speechRateMultiplier}x)"
            lower.startsWith("/agent tasks") ->
                "[AGENT TASK QUEUE]\n" +
                " • Tareas Totales: ${_tasks.value.size}\n" +
                " • En Ejecución: ${_tasks.value.count { it.status == TaskStatus.RUNNING }}\n" +
                " • Pendientes: ${_tasks.value.count { it.status == TaskStatus.PENDING }}"
            lower.startsWith("/agent") ->
                "[AGENT ENGINE ACTIVE]\n" +
                " • Motor: acciones del SO + inferencia HTTP contra '${_ollamaConfig.value.modelName}' en ${_ollamaConfig.value.hostUrl}\n" +
                " • Comandos: /agent model | /agent tasks | /agent prompt <instrucción>"

            // Bridge Commands
            lower.startsWith("/bridge test") -> runBridgeTurnProbe()
            lower.startsWith("/bridge") -> bridgeStatusReport()

            // Diagnostic Commands & Error Simulation
            lower.contains("test_error") || lower.contains("fail") || lower.contains("fallo") || lower.startsWith("/diag error") ->
                "[REPORTE DE ERROR SINTETICO] Esto no es un fallo real de la app.\n" +
                " -> Lo escribió el comando /diag error para comprobar cómo pinta la consola un error.\n" +
                " -> No se lanzó ninguna ActivityNotFoundException al ejecutar este comando, y no existe " +
                "ningún 'Safe Mode Fallback' que se active.\n" +
                " -> Para un diagnóstico medido usa /diag, que sondea el runtime y reporta la latencia real."

            lower.startsWith("/diag") -> runRuntimeDiagnosticSuite()

            lower.contains("status") || lower.contains("estado") -> runtimeStatusReport()

            lower.contains("help") || lower.contains("ayuda") ->
                "COMANDOS DISPONIBLES EN LA CONSOLA:\n" +
                " • /sys status | /sys memory | /sys clear\n" +
                " • /intent open <app> | /intent flash on|off  (lanzan una accion real del sistema)\n" +
                " • /agent model | /agent tasks\n" +
                " • /bridge status | /bridge test\n" +
                " • /diag  (sondeo medido del runtime) | /diag error (texto sintetico, no es un fallo real)\n" +
                "Nota: no existe /intent list ni /tasks; lo que se ejecuta es lo que aparece arriba."

            else ->
                "Comando registrado: '$trimmed'. No coincide con ningún comando de consola: se guardó " +
                        "en la consola pero no se ejecutó ninguna acción."
        }

        val isErr = lower.contains("error") || lower.contains("fail") || lower.contains("fallo")
        val agentLog = ConsoleLog(
            id = UUID.randomUUID().toString(),
            timestamp = horaLocal(),
            sender = if (isErr) "ErrorWatcher" else commandSender,
            message = responseMessage,
            isCode = userMessage.contains("{") || userMessage.contains("/") || isErr
        )
        _consoleLogs.update { it + agentLog }
    }

    /** Cliente de timeouts cortos: sólo sondea, nunca debe bloquear el chat. */
    private val hostProbeClient = OllamaClient(connectTimeoutSeconds = 2, readTimeoutSeconds = 8)

    // Caché del proveedor no-Ollama. La clave incluye la apiKey a propósito: si se guardara sólo
    // por nombre de proveedor, cambiar la clave en Ajustes dejaría usando un cliente construido
    // con la credencial vieja, que es el tipo de fallo que se manifiesta como 401 intermitente.
    @Volatile
    private var cerebroAlterno: ProveedorInferencia? = null

    @Volatile
    private var cerebroAlternoClave: String? = null

    /**
     * Qué backend sirve cada turno, según `config.proveedor`.
     *
     * Ninguna decisión de este método puede inventarse una capacidad: si la config pide
     * "openai-compatible" se construye ese cliente y ya está, y si pide cualquier otra cadena
     * (un valor viejo, editado a mano) se usa el de fábrica en vez de adivinar un proveedor.
     */
    private fun cerebroActivo(): ProveedorInferencia = cerebroActivo(_ollamaConfig.value)

    private fun cerebroActivo(config: OllamaConfig): ProveedorInferencia {
        if (config.proveedor != OllamaConfig.PROVEEDOR_OPENAI && config.proveedor != OllamaConfig.PROVEEDOR_SAGE) {
            return ollamaClient
        }

        val clave = config.proveedor + "|" + config.hostUrl + "|" + config.apiKey
        cerebroAlterno?.let { if (cerebroAlternoClave == clave) return it }
        return synchronized(this) {
            cerebroAlterno?.let { if (cerebroAlternoClave == clave) return it }
            val nuevo = if (config.proveedor == OllamaConfig.PROVEEDOR_SAGE) {
                SageClient(connectTimeoutSeconds = 10, readTimeoutSeconds = 240)
            } else {
                OpenAiCompatibleClient(
                    apiKey = config.apiKey,
                    connectTimeoutSeconds = 10,
                    readTimeoutSeconds = 240,
                    apiKeyHostUrl = config.hostUrl
                )
            }
            cerebroAlterno = nuevo
            cerebroAlternoClave = clave
            nuevo
        }
    }

    /**
     * Nombre del backend en curso, para la consola y la UI. Se pide al proveedor real, no se
     * deduce de la config: si el proveedor devolviera otro nombre, la interfaz lo diría.
     */
    fun nombreProveedorActivo(): String = cerebroActivo().nombre

    private fun tokensEstimados(texto: String): Int =
        if (texto.isEmpty()) 0 else (texto.length + 3) / 4

    private fun tokensDeChatMessage(mensaje: OllamaChatMessage): Int =
        tokensEstimados(mensaje.role) + tokensEstimados(mensaje.content)

    private fun costeDelContexto(
        systemPrompt: String,
        userText: String,
        historial: Int,
        generacion: Int,
        reservaDeFormato: Int
    ): Int = tokensEstimados(systemPrompt) + tokensEstimados(userText) + historial + generacion + reservaDeFormato

    private companion object {
        const val HISTORY_MESSAGES_FOR_CONTEXT = 10
        const val MAX_GENERATED_TOKENS = 512
        const val MIN_GENERATED_TOKENS = 64
        const val FALLBACK_CONTEXT_TOKENS = 4096
        const val CONTEXT_SAFETY_TOKENS = 256

        /** Cuánto estado real se vuelca en el prompt de cada acción rápida. */
        const val QUICK_ACTION_LOG_SAMPLE = 20
        const val QUICK_ACTION_MEMORY_SAMPLE = 15
    }

    private fun recalculateStats() {
        val currentTasks = _tasks.value
        val currentMemories = _memories.value
        val activeCount = currentTasks.count { it.status == TaskStatus.RUNNING }
        val completedCount = currentTasks.count { it.status == TaskStatus.COMPLETED }
        val totalTokens = currentMemories.sumOf { it.tokenCount }

        _stats.update {
            it.copy(
                // Antes sumaba 2 agentes inventados sobre los reales.
                activeAgents = activeCount,
                totalTasks = currentTasks.size,
                completedTasks = completedCount,
                totalMemoryTokens = totalTokens
            )
        }
    }

    // Las dos tareas de arranque eran teatro: un "Model Listener" RUNNING al 85% con un socket que
    // nadie abre y un "deep links verified" que nadie verificó, con marcas de hora fijas. La cola
    // empieza vacía y se llena con tareas reales.
    private fun initialTasks() = emptyList<AgentTask>()

    // Tres recuerdos de muestra con conteos de tokens inventados (140/95/280) que se sumaban en
    // pantalla como "tokens de contexto total". La bóveda empieza vacía.
    private fun initialMemories() = emptyList<MemoryItem>()

    // callCount y latencyMs de todos los instrumentos estaban sembrados con cifras de central de
    // llamadas (312/11, 42/6, 560/5, 128/8, 210/12, 345/9, 178/15) que ninguna ruta incrementa
    // nunca. Cero significa "sin datos", que es la verdad; la pantalla ya los rotula como tales.
    private fun initialTools() = listOf(
        McpTool("tool-1", "Mobile_Action_Dispatcher", "Lanza Intents nativos de Android cuando el sistema los resuelve.", "MobileActions", true, 0, 0),
        McpTool("tool-2", "OpenClaw_WhatsApp_Bridge", "[NO CONECTADO] Ningún webhook de WhatsApp entra en esta build: la demo local no abre conexiones.", "Messaging", false, 0, 0),
        McpTool("tool-3", "Ollama_Qwen3_5_Connector", "Cliente HTTP real contra el proveedor seleccionado en Ajustes: /api/chat de Ollama, " +
            "/v1/chat/completions compatible con OpenAI o /api/chat de SAGE. Ninguno ejecuta pesos dentro del teléfono.", "AI Models", true, 0, 0),
        McpTool("tool-4", "FunctionGemma_LiteRT_Fallback", "[NO DISPONIBLE] Ejecutar FunctionGemma 270M dentro del teléfono: esta build no carga ningún modelo en el proceso.", "LiteRT", false, 0, 0),
        McpTool("tool-5", "GitHub_MCP_Bridge", "[SIN CREDENCIAL] Ninguna llamada a la API de GitHub sale de esta app: no hay PRs, issues ni ramas.", "Integrations", false, 0, 0),
        McpTool("tool-6", "Notion_MCP_Connector", "[SIN CREDENCIAL] El token de Notion es un placeholder; no se sincroniza ninguna página.", "Integrations", false, 0, 0),
        McpTool("tool-7", "Gmail_MCP_Agent", "[SIN IMPLEMENTAR] No hay cliente de Gmail en el repo: solo se abre la app de correo con un Intent.", "Integrations", false, 0, 0),
        McpTool("tool-8", "Google_Drive_MCP_Storage", "[SIN IMPLEMENTAR] No hay cliente de Drive en el repo.", "Integrations", false, 0, 0),
        McpTool("tool-9", "Google_AI_Edge_Gallery_Bridge", "[NO DISPONIBLE] Puente con Google AI Edge Gallery: no hay runtime en el dispositivo que ejecuta Gemini Nano/Gemma.", "AI Edge", false, 0, 0)
    )

    // Las cuatro marcas de hora de la semilla (15:00:00, 15:00:02, 15:02:15, 15:05:40) eran horas
    // escritas a mano que la consola mostraba como si fueran eventos medidos del arranque.
    private fun initialConsoleLogs() = listOf(
        ConsoleLog("1", horaLocal(), "System", "[INIT] ClawEngine inicializado en este dispositivo; la inferencia no corre aquí, va por HTTP al runtime de más abajo."),
        ConsoleLog(
            "2", horaLocal(), "ClawAgent",
            "[STATUS] Motor de chat: inferencia REAL por HTTP contra ${_ollamaConfig.value.hostUrl} " +
                    "(modelo '${_ollamaConfig.value.modelName}'). " +
                    "No hay NPU/LiteRT embebido en esta build."
        ),
        ConsoleLog(
            "3", horaLocal(), "OpenClawBridge",
            "[CONFIG] Webhook apuntado en Ajustes: ${_ollamaConfig.value.openClawWebhookUrl.ifBlank { "no configurado" }} " +
                    "(la app no abre un socket propio; las respuestas las publica el servidor OpenClaw)"
        ),
        ConsoleLog(
            "4", horaLocal(), "ErrorWatcher",
            "[INFO] Ninguna inferencia ejecutada todavía. El primer turno sondeará el runtime y, si no " +
                    "responde, lo avisará en el chat en vez de simular una respuesta."
        ),
        // Este "[ERROR 404] ... Resolved via Safe Fallback" era un fallo inventado que aparecía en
        // la consola en cada arranque y contaba como FALLO en el recuento de UnifiedConsole.
    )

    // Sin conversaciones inventadas: el puente de WhatsApp no recibe nada en esta build, así que
    // la bandeja de entrada empieza vacía en lugar de mostrar mensajes de prueba con respuestas
    // falsas ("Evento de calendario preparado en Google Calendar").
    private fun initialWhatsAppMessages() = emptyList<WhatsAppMessage>()

    // Ninguno de esos tres ficheros existe ni se ha leído nunca; tamaños y resúmenes estaban
    // escritos a mano. La lista empieza vacía y sólo crece con ficheros reales.
    private fun initialFileAttachments() = emptyList<FileAttachmentItem>()

    private fun initialChatMessages() = listOf(
        ChatMessage(
            id = "c-1",
            sender = "JARVIS",
            text = "Hola, soy JARVIS. Cada mensaje se envía al runtime configurado " +
                    "('${_ollamaConfig.value.modelName}' en ${_ollamaConfig.value.hostUrl}); el modelo " +
                    "corre donde esté ese runtime, no dentro de esta app, que no trae pesos embebidos. " +
                    "Puedo hablar por voz con el sintetizador del sistema y abrir aplicaciones del " +
                    "teléfono lanzando su Intent; de un archivo adjunto al modelo sólo le llega el " +
                    "nombre, porque en esta build nadie lo abre ni lo analiza, y la cámara se abre por " +
                    "Intent sin que ninguna ruta procese la foto. Si ese runtime no está accesible te " +
                    "lo aviso en el mensaje en lugar de devolver una respuesta simulada.",
            // La marca "17:45" estaba escrita a mano: el usuario leía una hora de evento que nunca
            // ocurrió. Esta burbuja se construye al arrancar, así que esa es su hora real.
            timestamp = horaLocal()
        )
    )

    // Sin serie de rendimiento inventada: el gráfico sólo debe mostrar horas con tareas reales.
}

/** Intento de turno contra el runtime, con la latencia que devolvio ese turno concreto. */
private data class TurnoMedido(
    val hora: String,
    val exito: Boolean,
    val latenciaMs: Long
)
