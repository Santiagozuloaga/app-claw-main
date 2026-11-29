package com.example.clawcode.core.model

import android.content.Context
import com.example.clawcode.core.storage.ModelStorage
import com.example.clawcode.data.model.OllamaConfig
import com.example.clawcode.engine.OllamaChatReply
import com.example.clawcode.engine.OllamaChatRequest
import com.example.clawcode.engine.OllamaClient
import com.example.clawcode.engine.OllamaModelFootprint
import com.example.clawcode.engine.ProveedorInferencia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

sealed class QwenModelBridgeState {
    object Unloaded : QwenModelBridgeState()
    data class Loading(val progressPercent: Int, val stepMessage: String) : QwenModelBridgeState()
    data class Ready(
        val modelName: String,
        val quantType: String,
        val contextLength: Int,
        val sizeMb: Float,
        val sizeOrigin: String
    ) : QwenModelBridgeState()
    data class Inferring(val currentTokens: Int, val tokensPerSecond: Float) : QwenModelBridgeState()
    data class Error(val message: String) : QwenModelBridgeState()
}

data class QwenTestInferenceResult(
    val outputText: String,
    val latencyMs: Long,
    val tokensPerSecond: Float,
    val memoryMb: Float,
    val memoryOrigin: String,
    val modelVersion: String
)

class QwenModelBridgeService(
    private val context: Context,
    private val provider: ProveedorInferencia = OllamaClient(),
    private val configProvider: () -> OllamaConfig = { OllamaConfig() }
) {

    // La pantalla construye el servicio con Context. El almacenamiento no interviene en la
    // verificación HTTP, pero la firma pública existente lo recibe.
    @Suppress("unused")
    private val modelStorage = ModelStorage(context)

    private val _bridgeState = MutableStateFlow<QwenModelBridgeState>(QwenModelBridgeState.Unloaded)
    val bridgeState: StateFlow<QwenModelBridgeState> = _bridgeState.asStateFlow()

    private val _lastTestResult = MutableStateFlow<QwenTestInferenceResult?>(null)
    val lastTestResult: StateFlow<QwenTestInferenceResult?> = _lastTestResult.asStateFlow()

    private val operationMutex = Mutex()
    private val progressPublications = AtomicInteger()
    internal val progressPublicationCount: Int get() = progressPublications.get()

    var activeModelName: String = "sin verificar"
        private set

    private var activeQuantType: String = ""
    private var activeContextLength: Int = 0
    private var activeSizeMb: Float = 0f
    private var activeSizeOrigin: String = "sin dato del runtime"
    private var activeRuntime: IdentidadRuntimeQwen? = null
    private var estadoRuntime: IdentidadRuntimeQwen? = null

    /**
     * Carga REAL: la app no mapea tensores GGUF en el proceso, delega en el runtime local.
     * Por eso "cargar" significa verificar contra el servidor qué modelo sirve de verdad y
     * reportar su tamaño, cuantización y contexto medidos, en lugar de cifras inventadas.
     */
    suspend fun loadQwenModelAsync(modelDescriptor: ModelDescriptor): Boolean = operationMutex.withLock {
        withContext(Dispatchers.IO) {
            val modeloPrevio = capturarModeloActivo()
            val config = configProvider()
            val identidad = identidadDe(config)
            try {
                if (!esVigente(identidad)) {
                    restaurarTrasInterrupcion(modeloPrevio)
                    return@withContext false
                }
                if (estadoRuntime?.mismoOrigen(identidad) == false) descartarModeloActivo()
                _lastTestResult.value = null
                estadoRuntime = identidad
                _bridgeState.value = QwenModelBridgeState.Loading(
                    20,
                    "Consultando el runtime ${provider.nombre} en ${config.hostUrl}..."
                )

                val catalogue = provider.listCompletionModels(config.hostUrl).getOrElse { error ->
                    if (!esVigente(identidad)) {
                        restaurarTrasInterrupcion(modeloPrevio)
                        return@withContext false
                    }
                    estadoRuntime = identidad
                    _bridgeState.value = QwenModelBridgeState.Error(
                        "No se pudo verificar '${modelDescriptor.name}' en el runtime: " +
                                (error.message ?: error.javaClass.simpleName)
                    )
                    return@withContext false
                }
                if (!esVigente(identidad)) {
                    restaurarTrasInterrupcion(modeloPrevio)
                    return@withContext false
                }
                val localModels = catalogue.filter { !it.isCloudStub }

                estadoRuntime = identidad
                _bridgeState.value = QwenModelBridgeState.Loading(
                    55,
                    "Resolviendo '${modelDescriptor.name}' contra ${localModels.size} modelo(s) local(es) del servidor..."
                )

                val resolved = localModels.firstOrNull { it.name.equals(modelDescriptor.name, ignoreCase = true) }
                    ?: localModels.firstOrNull { it.name.equals(config.modelName, ignoreCase = true) }
                    ?: localModels.firstOrNull()

                if (resolved == null) {
                    if (!esVigente(identidad)) {
                        restaurarTrasInterrupcion(modeloPrevio)
                        return@withContext false
                    }
                    estadoRuntime = identidad
                    _bridgeState.value = QwenModelBridgeState.Error(
                        "El runtime ${config.hostUrl} no expone ningún modelo local descargado " +
                                "(${catalogue.size} entrada(s), todas stub en la nube)."
                    )
                    return@withContext false
                }
                if (!esVigente(identidad)) {
                    restaurarTrasInterrupcion(modeloPrevio)
                    return@withContext false
                }

                estadoRuntime = identidad
                _bridgeState.value = QwenModelBridgeState.Loading(
                    85,
                    "Leyendo peso y cuantización declarados por el runtime para '${resolved.name}'..."
                )
                if (!esVigente(identidad)) {
                    restaurarTrasInterrupcion(modeloPrevio)
                    return@withContext false
                }

                val identidadResuelta = identidad.copy(modelName = resolved.name)
                activeModelName = resolved.name
                activeQuantType = resolved.quantType.ifBlank { "sin dato del runtime" }
                activeContextLength = resolved.contextLength
                activeSizeMb = resolved.sizeBytes / (1024f * 1024f)
                activeSizeOrigin = "peso declarado por ${provider.nombre}"
                activeRuntime = identidadResuelta
                estadoRuntime = identidadResuelta

                _bridgeState.value = QwenModelBridgeState.Ready(
                    modelName = resolved.name,
                    quantType = activeQuantType,
                    contextLength = activeContextLength,
                    sizeMb = activeSizeMb,
                    sizeOrigin = activeSizeOrigin
                )
                true
            } catch (ce: CancellationException) {
                restaurarTrasInterrupcion(modeloPrevio)
                throw ce
            } catch (e: Exception) {
                if (!esVigente(identidad)) {
                    restaurarTrasInterrupcion(modeloPrevio)
                } else {
                    estadoRuntime = identidad
                    _bridgeState.value = QwenModelBridgeState.Error(
                        "Error al verificar el modelo en el runtime local: ${e.message}"
                    )
                }
                false
            }
        }
    }

    /**
     * Prueba de inferencia REAL contra el runtime local configurado (Ollama).
     * Sustituye a la simulación anterior de tokens/latencia: todas las métricas
     * devueltas provienen del servidor de inferencia, no de valores inventados.
     */
    /** Ejecuta el turno contra el proveedor configurado y actualiza el estado con los deltas. */
    suspend fun runTestInference(prompt: String): QwenTestInferenceResult = operationMutex.withLock {
        val modeloPrevio = capturarModeloActivo()
        val config = configProvider()
        val identidad = identidadDe(config)
        var inferenciaConfirmada: OllamaChatReply? = null
        var resultadoPublicado = false

        fun publicarInferencia(
            inference: OllamaChatReply,
            footprint: OllamaModelFootprint?
        ): QwenTestInferenceResult? {
            if (!esVigente(identidad)) {
                restaurarTrasInterrupcion(modeloPrevio)
                return null
            }
            val mismoModelo = modeloPrevio.identidad?.mismoOrigen(identidad) == true &&
                modeloPrevio.modelName == inference.model
            val quantType = footprint?.quantType
                ?.takeIf { it.isNotBlank() && !it.equals("desconocida", ignoreCase = true) }
                ?: if (mismoModelo) modeloPrevio.quantType else "sin dato del runtime"
            val contextLength = footprint?.contextLength?.takeIf { it > 0 }
                ?: if (mismoModelo) modeloPrevio.contextLength else 0
            val sizeMb = footprint?.ramMb
                ?: if (mismoModelo) modeloPrevio.sizeMb else 0f
            val sizeOrigin = when {
                footprint != null -> "RAM declarada por ${provider.nombre}"
                mismoModelo -> modeloPrevio.sizeOrigin
                else -> "sin dato de RAM del runtime"
            }

            activeModelName = inference.model
            activeQuantType = quantType
            activeContextLength = contextLength
            activeSizeMb = sizeMb
            activeSizeOrigin = sizeOrigin
            val identidadInferencia = identidad.copy(modelName = inference.model)
            activeRuntime = identidadInferencia
            estadoRuntime = identidadInferencia

            val result = QwenTestInferenceResult(
                outputText = inference.text,
                latencyMs = inference.latencyMs,
                tokensPerSecond = inference.tokensPerSecond,
                memoryMb = footprint?.ramMb ?: 0f,
                memoryOrigin = if (footprint != null) sizeOrigin else "sin dato del runtime",
                modelVersion = "${inference.model} @ ${config.hostUrl}"
            )
            _lastTestResult.value = result
            _bridgeState.value = QwenModelBridgeState.Ready(
                modelName = inference.model,
                quantType = quantType,
                contextLength = contextLength,
                sizeMb = sizeMb,
                sizeOrigin = sizeOrigin
            )
            return result
        }

        fun resultadoDescartado(): QwenTestInferenceResult {
            restaurarTrasInterrupcion(modeloPrevio)
            return QwenTestInferenceResult(
                outputText = "Resultado descartado: cambió la configuración del runtime durante la inferencia.",
                latencyMs = 0L,
                tokensPerSecond = 0f,
                memoryMb = 0f,
                memoryOrigin = "sin dato del runtime",
                modelVersion = "${config.modelName} @ ${config.hostUrl}"
            )
        }

        try {
            withContext(Dispatchers.IO) {
                val startTime = System.currentTimeMillis()
                val deltas = AtomicInteger(0)
                val firstDeltaAt = AtomicLong(0L)
                var pendingDeltas = 0
                var lastPublishedAt = 0L

                if (!esVigente(identidad)) return@withContext resultadoDescartado()
                if (estadoRuntime?.mismoOrigen(identidad) == false) descartarModeloActivo()
                _lastTestResult.value = null
                estadoRuntime = identidad
                _bridgeState.value = QwenModelBridgeState.Inferring(0, 0f)
                val reply = provider.chat(
                    OllamaChatRequest(
                        hostUrl = config.hostUrl,
                        model = config.modelName,
                        systemPrompt = TEST_SYSTEM_PROMPT,
                        history = emptyList(),
                        userText = prompt,
                        temperature = 0.7f,
                        topP = 0.9f,
                        stopTokens = emptyList(),
                        maxTokens = TEST_MAX_TOKENS
                    )
                ) { delta ->
                    if (!esVigente(identidad)) return@chat
                    val ahora = System.currentTimeMillis()
                    firstDeltaAt.compareAndSet(0L, ahora)
                    val emitidos = deltas.incrementAndGet()
                    pendingDeltas++
                    val ventanaMs = (ahora - firstDeltaAt.get()).coerceAtLeast(1L)
                    if (emitidos == 1 || pendingDeltas >= 8 || ahora - lastPublishedAt >= 32L) {
                        progressPublications.incrementAndGet()
                        _bridgeState.value = QwenModelBridgeState.Inferring(
                            currentTokens = emitidos,
                            tokensPerSecond = emitidos * 1000f / ventanaMs
                        )
                        pendingDeltas = 0
                        lastPublishedAt = ahora
                    }
                }

                reply.fold(
                    onSuccess = { inference ->
                        inferenciaConfirmada = inference
                        if (!esVigente(identidad)) return@fold resultadoDescartado()
                        val footprint = provider.loadedModelFootprint(config.hostUrl, inference.model).getOrNull()
                        publicarInferencia(inference, footprint).also {
                            resultadoPublicado = it != null
                        } ?: resultadoDescartado()
                    },
                    onFailure = { error ->
                        if (!esVigente(identidad)) return@fold resultadoDescartado()
                        val reason = error.message ?: error.javaClass.simpleName
                        estadoRuntime = identidad
                        _bridgeState.value = QwenModelBridgeState.Error("Inferencia real fallida: $reason")
                        val result = QwenTestInferenceResult(
                            outputText = "Sin respuesta del modelo: $reason",
                            latencyMs = System.currentTimeMillis() - startTime,
                            tokensPerSecond = 0f,
                            memoryMb = 0f,
                            memoryOrigin = "sin dato del runtime",
                            modelVersion = "${config.modelName} @ ${config.hostUrl}"
                        )
                        _lastTestResult.value = result
                        result
                    }
                )
            }
        } catch (ce: CancellationException) {
            val inference = inferenciaConfirmada
            when {
                inference == null -> restaurarTrasInterrupcion(modeloPrevio)
                !resultadoPublicado -> publicarInferencia(inference, null)
            }
            throw ce
        }
    }

    /** Descarga real del modelo en el runtime. Cambiar una variable local no libera memoria. */
    suspend fun unloadModelAsync(): Boolean = operationMutex.withLock {
        withContext(Dispatchers.IO) {
            val config = configProvider()
            val identidad = identidadDe(config)
            if (activeModelName == "sin verificar") {
                if (estadoRuntime != identidad) descartarModeloActivo()
                estadoRuntime = identidad
                _bridgeState.value = QwenModelBridgeState.Error(
                    "Nada que descargar: todavía no se verificó un modelo en el runtime."
                )
                return@withContext false
            }

            val runtimeActivo = activeRuntime
            val modeloActivo = activeModelName
            if (runtimeActivo?.mismoOrigen(identidad) != true) {
                descartarModeloActivo()
                estadoRuntime = identidad
                _bridgeState.value = QwenModelBridgeState.Error(
                    "No se descarga '$modeloActivo': el modelo verificado pertenece a otro runtime."
                )
                return@withContext false
            }

            provider.unloadModel(config.hostUrl, modeloActivo).fold(
                onSuccess = {
                    descartarModeloActivo()
                    true
                },
                onFailure = { error ->
                    val origenActual = identidadActual()
                    if (runtimeActivo.mismoOrigen(origenActual)) {
                        if (estadoRuntime != runtimeActivo) _lastTestResult.value = null
                        estadoRuntime = runtimeActivo
                        _bridgeState.value = QwenModelBridgeState.Error(
                            "El runtime no pudo descargar '${activeModelName}': " +
                                    (error.message ?: error.javaClass.simpleName)
                        )
                    } else {
                        descartarModeloActivo()
                        estadoRuntime = origenActual
                        _bridgeState.value = QwenModelBridgeState.Error(
                            "No se pudo confirmar la descarga: cambió el runtime durante la operación."
                        )
                    }
                    false
                }
            )
        }
    }

    private fun capturarModeloActivo() = InstantaneaModeloActivo(
        modelName = activeModelName,
        quantType = activeQuantType,
        contextLength = activeContextLength,
        sizeMb = activeSizeMb,
        sizeOrigin = activeSizeOrigin,
        identidad = activeRuntime,
        origenEstado = estadoRuntime,
        estado = _bridgeState.value,
        resultado = _lastTestResult.value
    )

    private fun restoreAfterCancellation(modelo: InstantaneaModeloActivo) {
        activeModelName = modelo.modelName
        activeQuantType = modelo.quantType
        activeContextLength = modelo.contextLength
        activeSizeMb = modelo.sizeMb
        activeSizeOrigin = modelo.sizeOrigin
        activeRuntime = modelo.identidad
        estadoRuntime = modelo.origenEstado
        _lastTestResult.value = modelo.resultado
        _bridgeState.value = modelo.estado
    }

    private fun restaurarTrasInterrupcion(modelo: InstantaneaModeloActivo) {
        val origenActual = identidadActual()
        val restaurable = modelo.origenEstado?.let { it == origenActual }
            ?: (modelo.estado is QwenModelBridgeState.Unloaded && modelo.resultado == null)
        if (restaurable) {
            restoreAfterCancellation(modelo)
        } else {
            descartarModeloActivo()
        }
    }

    private fun descartarModeloActivo() {
        activeModelName = "sin verificar"
        activeQuantType = ""
        activeContextLength = 0
        activeSizeMb = 0f
        activeSizeOrigin = "sin dato del runtime"
        activeRuntime = null
        estadoRuntime = null
        _lastTestResult.value = null
        _bridgeState.value = QwenModelBridgeState.Unloaded
    }

    private fun identidadDe(config: OllamaConfig) = IdentidadRuntimeQwen(
        backend = provider.nombre,
        proveedor = config.proveedor,
        hostUrl = config.hostUrl,
        modelName = config.modelName,
        apiKey = config.apiKey
    )

    private fun identidadActual(): IdentidadRuntimeQwen = identidadDe(configProvider())

    private fun esVigente(identidad: IdentidadRuntimeQwen): Boolean = identidadActual() == identidad

    private data class InstantaneaModeloActivo(
        val modelName: String,
        val quantType: String,
        val contextLength: Int,
        val sizeMb: Float,
        val sizeOrigin: String,
        val identidad: IdentidadRuntimeQwen?,
        val origenEstado: IdentidadRuntimeQwen?,
        val estado: QwenModelBridgeState,
        val resultado: QwenTestInferenceResult?
    )

    private data class IdentidadRuntimeQwen(
        val backend: String,
        val proveedor: String,
        val hostUrl: String,
        val modelName: String,
        val apiKey: String
    ) {
        fun mismoOrigen(otra: IdentidadRuntimeQwen): Boolean =
            backend == otra.backend && proveedor == otra.proveedor &&
                hostUrl == otra.hostUrl && apiKey == otra.apiKey
    }

    private companion object {
        const val TEST_MAX_TOKENS = 256
        const val TEST_SYSTEM_PROMPT =
            "Eres JARVIS, el agente de pruebas del runtime CLAW. Responde de forma breve y directa."
    }
}
