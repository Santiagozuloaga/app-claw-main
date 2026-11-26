package com.example.clawcode.core.model

import android.content.Context
import com.example.clawcode.core.storage.ModelStorage
import com.example.clawcode.data.model.OllamaConfig
import com.example.clawcode.engine.OllamaChatRequest
import com.example.clawcode.engine.OllamaClient
import com.example.clawcode.engine.ProveedorInferencia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    var activeModelName: String = "sin verificar"
        private set

    private var activeQuantType: String = ""
    private var activeContextLength: Int = 0
    private var activeSizeMb: Float = 0f
    private var activeSizeOrigin: String = "sin dato del runtime"

    /**
     * Carga REAL: la app no mapea tensores GGUF en el proceso, delega en el runtime local.
     * Por eso "cargar" significa verificar contra el servidor qué modelo sirve de verdad y
     * reportar su tamaño, cuantización y contexto medidos, en lugar de cifras inventadas.
     */
    suspend fun loadQwenModelAsync(modelDescriptor: ModelDescriptor): Boolean = withContext(Dispatchers.IO) {
        val config = configProvider()
        try {
            _bridgeState.value = QwenModelBridgeState.Loading(
                20,
                "Consultando el runtime ${provider.nombre} en ${config.hostUrl}..."
            )

            val catalogue = provider.listCompletionModels(config.hostUrl).getOrElse { error ->
                _bridgeState.value = QwenModelBridgeState.Error(
                    "No se pudo verificar '${modelDescriptor.name}' en el runtime: " +
                            (error.message ?: error.javaClass.simpleName)
                )
                return@withContext false
            }
            val localModels = catalogue.filter { !it.isCloudStub }

            _bridgeState.value = QwenModelBridgeState.Loading(
                55,
                "Resolviendo '${modelDescriptor.name}' contra ${localModels.size} modelo(s) local(es) del servidor..."
            )

            val resolved = localModels.firstOrNull { it.name.equals(modelDescriptor.name, ignoreCase = true) }
                ?: localModels.firstOrNull { it.name.equals(config.modelName, ignoreCase = true) }
                ?: localModels.firstOrNull()

            if (resolved == null) {
                _bridgeState.value = QwenModelBridgeState.Error(
                    "El runtime ${config.hostUrl} no expone ningún modelo local descargado " +
                            "(${catalogue.size} entrada(s), todas stub en la nube)."
                )
                return@withContext false
            }

            _bridgeState.value = QwenModelBridgeState.Loading(
                85,
                "Leyendo peso y cuantización declarados por el runtime para '${resolved.name}'..."
            )

            activeModelName = resolved.name
            activeQuantType = resolved.quantType.ifBlank { "sin dato del runtime" }
            activeContextLength = resolved.contextLength
            activeSizeMb = resolved.sizeBytes / (1024f * 1024f)
            activeSizeOrigin = "peso declarado por ${provider.nombre}"

            _bridgeState.value = QwenModelBridgeState.Ready(
                modelName = resolved.name,
                quantType = activeQuantType,
                contextLength = activeContextLength,
                sizeMb = activeSizeMb,
                sizeOrigin = activeSizeOrigin
            )
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            _bridgeState.value = QwenModelBridgeState.Error(
                "Error al verificar el modelo en el runtime local: ${e.message}"
            )
            false
        }
    }

    /**
     * Prueba de inferencia REAL contra el runtime local configurado (Ollama).
     * Sustituye a la simulación anterior de tokens/latencia: todas las métricas
     * devueltas provienen del servidor de inferencia, no de valores inventados.
     */
    /** Ejecuta el turno contra el proveedor configurado y actualiza el estado con los deltas. */
    suspend fun runTestInference(prompt: String): QwenTestInferenceResult =
        withContext(Dispatchers.IO) {
            val startTime = System.currentTimeMillis()
            val deltas = AtomicInteger(0)
            val firstDeltaAt = AtomicLong(0L)

            _bridgeState.value = QwenModelBridgeState.Inferring(0, 0f)
            val config = configProvider()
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
                val ahora = System.currentTimeMillis()
                firstDeltaAt.compareAndSet(0L, ahora)
                val emitidos = deltas.incrementAndGet()
                val ventanaMs = (ahora - firstDeltaAt.get()).coerceAtLeast(1L)
                _bridgeState.value = QwenModelBridgeState.Inferring(
                    currentTokens = emitidos,
                    tokensPerSecond = emitidos * 1000f / ventanaMs
                )
            }

            reply.fold(
                onSuccess = { inference ->
                    activeModelName = inference.model
                    val footprint = provider.loadedModelFootprint(config.hostUrl, inference.model).getOrNull()
                    if (footprint != null) {
                        activeQuantType = footprint.quantType.ifBlank { "sin dato del runtime" }
                        if (footprint.contextLength > 0) activeContextLength = footprint.contextLength
                        activeSizeMb = footprint.ramMb
                        activeSizeOrigin = "RAM declarada por ${provider.nombre}"
                    } else {
                        activeSizeMb = 0f
                        activeSizeOrigin = "sin dato de RAM del runtime"
                    }

                    val result = QwenTestInferenceResult(
                        outputText = inference.text,
                        latencyMs = inference.latencyMs,
                        tokensPerSecond = inference.tokensPerSecond,
                        memoryMb = footprint?.ramMb ?: 0f,
                        memoryOrigin = if (footprint != null) "RAM declarada por ${provider.nombre}" else "sin dato del runtime",
                        modelVersion = "${inference.model} @ ${config.hostUrl}"
                    )
                    _lastTestResult.value = result
                    _bridgeState.value = QwenModelBridgeState.Ready(
                        modelName = inference.model,
                        quantType = activeQuantType,
                        contextLength = activeContextLength,
                        sizeMb = activeSizeMb,
                        sizeOrigin = activeSizeOrigin
                    )
                    result
                },
                onFailure = { error ->
                    val reason = error.message ?: error.javaClass.simpleName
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

    /** Descarga real del modelo en el runtime. Cambiar una variable local no libera memoria. */
    suspend fun unloadModelAsync(): Boolean = withContext(Dispatchers.IO) {
        if (activeModelName == "sin verificar") {
            _bridgeState.value = QwenModelBridgeState.Error(
                "Nada que descargar: todavía no se verificó un modelo en el runtime."
            )
            return@withContext false
        }

        val config = configProvider()
        provider.unloadModel(config.hostUrl, activeModelName).fold(
            onSuccess = {
                activeModelName = "sin verificar"
                activeQuantType = ""
                activeContextLength = 0
                activeSizeMb = 0f
                activeSizeOrigin = "sin dato del runtime"
                _lastTestResult.value = null
                _bridgeState.value = QwenModelBridgeState.Unloaded
                true
            },
            onFailure = { error ->
                _bridgeState.value = QwenModelBridgeState.Error(
                    "El runtime no pudo descargar '${activeModelName}': " +
                            (error.message ?: error.javaClass.simpleName)
                )
                false
            }
        )
    }

    private companion object {
        const val TEST_MAX_TOKENS = 256
        const val TEST_SYSTEM_PROMPT =
            "Eres JARVIS, el agente de pruebas del runtime CLAW. Responde de forma breve y directa."
    }
}
