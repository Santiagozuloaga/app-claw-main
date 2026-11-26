package com.example.clawcode.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.clawcode.data.model.Priority
import com.example.clawcode.engine.ClawEngine
import com.example.clawcode.engine.MobileActionEngine
import com.example.clawcode.engine.HardwareTelemetryUtils
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class ClawViewModel(application: Application) : AndroidViewModel(application) {

    // Declarado antes que `engine`: ClawEngine carga el historial en su `init`, y el número de
    // registros descartados en ESA lectura es lo que se consulta más abajo. Si el store se creara
    // dentro de la llamada, no habría forma de leer el informe de esa carga.
    private val chatStore = com.example.clawcode.core.storage.PrefsChatHistoryStore(application)

    // Declarado antes que `engine`: el motor migra el hilo único a la primera conversación en su
    // `init`, y necesita el almacén puesto en el constructor para poder hacerlo.
    private val sesionesStore = com.example.clawcode.core.storage.PrefsSesionesChatStore(application)

    val engine = ClawEngine(
        configStore = com.example.clawcode.core.storage.PrefsOllamaConfigStore(application),
        chatStore = chatStore,
        sesionesStore = sesionesStore
    )
    val mobileActionEngine = MobileActionEngine(application.applicationContext)

    // Bóveda de memoria en disco. Room bloquea durante la llamada, así que este ViewModel es el
    // único que la toca y siempre desde Dispatchers.IO: el motor no persiste por su cuenta, porque
    // addMemory() se invoca desde el hilo de la interfaz.
    private val memoryStore = com.example.clawcode.core.memory.memoryStorePara(application)

    val tasks = engine.tasks.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val memories = engine.memories.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val tools = engine.tools.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val stats = engine.stats.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        engine.stats.value
    )

    val consoleLogs = engine.consoleLogs.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val isCompacting = engine.isCompacting.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        false
    )

    val ollamaConfig = engine.ollamaConfig.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        engine.ollamaConfig.value
    )

    val whatsAppMessages = engine.whatsAppMessages.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val jarvisModfile = engine.jarvisModfile.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        engine.jarvisModfile.value
    )

    val fileAttachments = engine.fileAttachments.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val chatMessages = engine.chatMessages.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val chatAwaitingRuntime = engine.chatAwaitingRuntime.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        null
    )

    val sesiones = engine.sesiones.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        engine.sesiones.value
    )

    val sesionActiva = engine.sesionActiva.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        engine.sesionActiva.value
    )

    /** false = el motor rechazó el cambio (hay inferencia en vuelo) o no hay almacén de sesiones. */
    fun nuevaSesion(): Boolean = engine.nuevaSesion()

    fun abrirSesion(id: String): Boolean = engine.abrirSesion(id)

    fun borrarSesion(id: String): Boolean = engine.borrarSesion(id)

    val hardwareTelemetry = engine.hardwareTelemetry.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        engine.hardwareTelemetry.value
    )

    val activeGrounding = engine.activeGrounding.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        engine.activeGrounding.value
    )

    val isGroundingEnabled = engine.isGroundingEnabled.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        engine.isGroundingEnabled.value
    )

    val groundingHistory = engine.groundingHistory.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val taskPerformanceMetrics = engine.taskPerformanceMetrics.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        engine.taskPerformanceMetrics.value
    )

    init {
        // 1) Cargar la bóveda guardada. Si la lectura falla se informa en consola: sin eso, la
        // pantalla mostraría "Bóveda vacía" y eso se leería como "no había nada guardado".
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                engine.hidratarMemoria(memoryStore.load())
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                engine.informarFalloCargaMemoria(error.message ?: error.javaClass.simpleName)
            }
        }

        // 2) Guardar cada vez que cambia la bóveda (añadir, compactar). El collector corre en IO
        // porque el adaptador de Room bloquea. Se suscribe después de la carga, así que el primer
        // evento suele reescribir lo recién leído: es inocuo y mantiene un único camino de escritura.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            engine.memories.collect { actuales ->
                try {
                    memoryStore.saveAll(actuales)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    engine.informarFalloGuardadoMemoria(error.message ?: error.javaClass.simpleName)
                }
            }
        }

        // 3) El historial: si la lectura que hizo el motor al construirse descartó registros, se
        // dice en la consola. Sin esto, un blob corrupto y un chat sin historial se veían idénticos
        // en pantalla (ver PrefsChatHistoryStore.registrosDescartados).
        informarDescartesDeHistorial()

        // Start periodic telemetry updates
        viewModelScope.launch {
            while (isActive) {
                try {
                    engine.updateHardwareTelemetry(
                        HardwareTelemetryUtils.getRealTelemetry(
                            application.applicationContext,
                            engine.hardwareTelemetry.value
                        )
                    )
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    // La cancelación del viewModelScope debe propagarse; no es un fallo.
                    throw cancelled
                } catch (error: Exception) {
                    // El sondeo usa APIs de plataforma (registerReceiver, getMemoryInfo) que pueden
                    // lanzar: un SecurityException o un dispositivo con restricciones en segundo
                    // plano lo dispararía aquí dentro. Sin capturar, la excepción mata el proceso
                    // cada 5 s y se lleva por delante el chat. La telemetría es informativa, así
                    // que se registra el fallo y el bucle sigue intentándolo.
                    engine.logTelemetryFailure(error)
                }
                kotlinx.coroutines.delay(5000)
            }
        }
    }

    /**
     * Añade una línea medida a la consola. `appendConsoleLog` del motor es privado y este es el
     * único punto público que tiene; el nombre del método del motor viene de los logs de
     * demostración, pero el texto que se escribe aquí no está simulado: el número lo contó el
     * propio almacén de historial al decodificar el blob real de `claw_chat_history`.
     */
    private fun informarDescartesDeHistorial() {
        // Con conversaciones, el hilo que se leyó es el de la sesión activa, no la clave legacy:
        // preguntar por chatStore daría 0 justo cuando sí se perdió algo.
        val descartados = engine.registrosDescartadosHistorial()
        if (descartados > 0) {
            engine.injectSimulatedLog(
                "HISTORY_LOAD",
                "[AVISO] El historial guardado tenía $descartados registro(s) ilegibles o de un " +
                    "remitente que el motor no lee y no se devolvieron; el resto de los turnos se " +
                    "restauró."
            )
        }
    }

    fun performSearchGrounding(query: String) {
        viewModelScope.launch {
            engine.performSearchGrounding(query)
        }
    }

    fun clearActiveGrounding() {
        engine.clearActiveGrounding()
    }

    fun setGroundingEnabled(enabled: Boolean) {
        engine.setGroundingEnabled(enabled)
    }

    fun createTaskFromGrounding(grounding: com.example.clawcode.data.model.SearchGroundingResult) {
        engine.createTaskFromGrounding(grounding)
    }


    fun sendChatMessage(text: String, attachedFile: String? = null, attachedImageUri: String? = null) {
        viewModelScope.launch {
            engine.sendChatMessage(text, attachedFile, attachedImageUri, mobileActionEngine)
        }
    }

    /**
     * Único consumidor del `ActivityResult` de la cámara. Escribe el PNG en el almacén externo de la
     * app y le informa al chat los píxeles y los bytes que salieron del fichero; si no hubo imagen
     * o la escritura falló, dice cuál de los dos pasó. No intenta analizar la foto: no hay OCR.
     */
    fun recibirCapturaDeCamara(bitmap: android.graphics.Bitmap?) {
        if (bitmap == null) {
            engine.notificarCapturaFallada("la pantalla de cámara se cerró sin devolver imagen")
            return
        }
        val ancho = bitmap.width
        val alto = bitmap.height
        val directorio = getApplication<Application>().getExternalFilesDir(
            android.os.Environment.DIRECTORY_PICTURES
        )
        if (directorio == null) {
            bitmap.recycle()
            engine.notificarCapturaFallada("el almacén externo de la app no está disponible en este dispositivo")
            return
        }
        val fichero = java.io.File(directorio, "captura-${System.currentTimeMillis()}.png")
        val escrita = runCatching {
            java.io.FileOutputStream(fichero).use { salida ->
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, salida)
            }
        }
        bitmap.recycle()
        val fallo = escrita.exceptionOrNull()
        if (fallo != null || !escrita.getOrDefault(false)) {
            fichero.delete()
            engine.notificarCapturaFallada(
                "la cámara devolvió ${ancho}x${alto} px pero el PNG no se pudo escribir en " +
                    "${fichero.absolutePath}: ${fallo?.message ?: "compress() devolvió false"}"
            )
            return
        }
        engine.notificarCapturaGuardada(fichero.absolutePath, fichero.length(), ancho, alto)
    }

    fun setSelectedAvatarId(avatarId: Int) {
        engine.setSelectedAvatarId(avatarId)
    }

    fun toggleTool(tool: com.example.clawcode.data.model.McpTool) {
        engine.toggleTool(tool)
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
        personality: com.example.clawcode.data.model.AgentPersonality = jarvisModfile.value.personality,
        currentTaskMode: com.example.clawcode.data.model.ModelTaskMode = jarvisModfile.value.currentTaskMode,
        useAutoDynamicTheme: Boolean = jarvisModfile.value.useAutoDynamicTheme,
        customThemeColorPreset: com.example.clawcode.data.model.CustomThemeColorPreset = jarvisModfile.value.customThemeColorPreset,
        selectedAvatarId: Int = jarvisModfile.value.selectedAvatarId
    ) {
        engine.updateJarvisModfile(
            agentName, baseModel, systemPrompt, temperature, topP, wakeWord,
            enableVoiceTTS, voiceStyle, pitchMultiplier, speechRateMultiplier,
            personality, currentTaskMode, useAutoDynamicTheme, customThemeColorPreset,
            selectedAvatarId
        )
    }

    fun setPersonality(personality: com.example.clawcode.data.model.AgentPersonality) {
        engine.setPersonality(personality)
    }

    fun setTaskMode(taskMode: com.example.clawcode.data.model.ModelTaskMode) {
        engine.setTaskMode(taskMode)
    }

    fun setUseAutoDynamicTheme(auto: Boolean) {
        engine.setUseAutoDynamicTheme(auto)
    }

    fun setCustomThemeColorPreset(preset: com.example.clawcode.data.model.CustomThemeColorPreset) {
        engine.setCustomThemeColorPreset(preset)
    }

    fun executeQuickActionSummarizeLogs() {
        viewModelScope.launch {
            engine.executeQuickActionSummarizeLogs()
        }
    }

    fun executeQuickActionAnalyzeCode() {
        viewModelScope.launch {
            engine.executeQuickActionAnalyzeCode()
        }
    }

    fun executeQuickActionCheckMemory() {
        viewModelScope.launch {
            engine.executeQuickActionCheckMemory()
        }
    }

    fun addFileAttachment(fileName: String, fileType: String, sizeKb: Int, summary: String) {
        engine.addFileAttachment(fileName, fileType, sizeKb, summary)
    }

    fun getInstalledApps() = mobileActionEngine.getInstalledApps()

    fun launchAppByName(appName: String) = mobileActionEngine.launchAppByName(appName)

    fun speakVoice(
        text: String,
        voiceStyle: String = jarvisModfile.value.voiceStyle,
        pitchMultiplier: Float = jarvisModfile.value.pitchMultiplier,
        speechRateMultiplier: Float = jarvisModfile.value.speechRateMultiplier
    ) = mobileActionEngine.speak(text, voiceStyle, pitchMultiplier, speechRateMultiplier)

    fun runAsyncAgentTaskLoop(prompt: String) {
        viewModelScope.launch {
            engine.runAsyncAgentTaskLoop(prompt, mobileActionEngine)
        }
    }

    fun executeMobileAction(actionName: String, params: Map<String, String>): Pair<Boolean, String> {
        return mobileActionEngine.executeActionIntent(actionName, params)
    }

    fun parseAndExecuteNaturalLanguageAction(prompt: String): Pair<String, Pair<Boolean, String>> {
        val (actionName, params) = mobileActionEngine.parseNaturalLanguageToFunctionCall(prompt)
        val result = mobileActionEngine.executeActionIntent(actionName, params)
        return Pair(actionName, result)
    }

    fun updateOllamaConfig(
        hostUrl: String,
        modelName: String,
        webhookUrl: String,
        useFallback: Boolean,
        proveedor: String? = null,
        apiKey: String? = null
    ): Boolean =
        engine.updateOllamaConfig(hostUrl, modelName, webhookUrl, useFallback, proveedor, apiKey)

    fun simulateWhatsAppIncoming(phoneName: String, messageText: String) {
        viewModelScope.launch {
            engine.simulateWhatsAppIncoming(phoneName, messageText, mobileActionEngine)
        }
    }

    fun createNewTask(title: String, description: String, agentName: String, priority: Priority) {
        engine.addTask(title, description, agentName, priority)
    }

    /** Lanza el ejecutor real de la tarea: acción del SO (si la hay) y turno de inferencia. */
    fun runTask(taskId: String) {
        viewModelScope.launch {
            engine.runTask(taskId, mobileActionEngine)
        }
    }

    /** Marca manual: no ejecuta nada y no guarda artefactos. El motor lo declara así. */
    fun completeTask(taskId: String) {
        engine.completeTask(taskId)
    }

    fun toggleTool(toolId: String) {
        engine.toggleTool(toolId)
    }

    fun compactMemory() {
        viewModelScope.launch {
            engine.compactMemory()
        }
    }

    fun addMemory(key: String, category: String, value: String) {
        engine.addMemory(key, category, value)
    }

    fun registrarEstadoVoz(estado: String) = engine.registrarEstadoVoz(estado)

    suspend fun sondaRuntime(hostUrl: String): Pair<Int, Long>? = engine.sondaRuntime(hostUrl)

    fun sendConsolePrompt(prompt: String) {
        viewModelScope.launch {
            engine.sendConsolePrompt(prompt, mobileActionEngine)
        }
    }

    fun clearConsoleLogs() {
        engine.clearConsoleLogs()
    }

    fun injectSimulatedLog(sender: String, message: String) {
        engine.injectSimulatedLog(sender, message)
    }
}
