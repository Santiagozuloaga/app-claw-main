package verify

import android.content.Context
import com.example.clawcode.core.model.QwenModelBridgeState
import com.example.clawcode.core.model.QwenModelBridgeService
import com.example.clawcode.core.storage.ChatHistoryStore
import com.example.clawcode.core.storage.InMemoryChatHistoryStore
import com.example.clawcode.core.storage.InMemoryOllamaConfigStore
import com.example.clawcode.data.model.ChatMessage
import com.example.clawcode.data.model.OllamaConfig
import com.example.clawcode.engine.ClawEngine
import com.example.clawcode.engine.OllamaChatMessage
import com.example.clawcode.engine.OllamaChatReply
import com.example.clawcode.engine.OllamaChatRequest
import com.example.clawcode.engine.OllamaClient
import com.example.clawcode.engine.OllamaModelFootprint
import com.example.clawcode.engine.OllamaModelInfo
import com.example.clawcode.engine.ProveedorInferencia
import com.sun.net.httpserver.HttpServer
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private var optimizationFailures = 0

private fun optimizationCheck(name: String, condition: Boolean, detail: String) {
    if (condition) println("  PASS  $name -> $detail")
    else {
        optimizationFailures++
        println("  FAIL  $name -> $detail")
    }
}

private fun optimizationMetric(name: String, value: Number, unit: String) {
    println("  METRICA  $name=$value $unit")
}

private const val OPT_MODEL = "modelo-falso:1"
private const val OPT_HISTORY_SIZE = 20_000
private const val OPT_STREAM_DELTAS = 200

private data class OptimizationRequestSnapshot(
    val arrivalMs: Long,
    val history: List<OllamaChatMessage>,
    val userText: String,
    val contextTokens: Int
)

private class OptimizationFakeProvider(
    private val deltas: List<String>,
    private val gateAfterFirst: CountDownLatch? = null,
    private val firstObserved: CountDownLatch? = null,
    private val footprint: OllamaModelFootprint? = null
) : ProveedorInferencia {
    override val nombre: String = "proveedor-falso"
    val requests = CopyOnWriteArrayList<OptimizationRequestSnapshot>()
    @Volatile var turnStartedNanos: Long = 0L

    override suspend fun chat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): Result<OllamaChatReply> {
        val arrivalMs = if (turnStartedNanos > 0L) {
            (System.nanoTime() - turnStartedNanos) / 1_000_000L
        } else -1L
        requests += OptimizationRequestSnapshot(
            arrivalMs = arrivalMs,
            history = request.history.toList(),
            userText = request.userText,
            contextTokens = request.contextTokens
        )
        deltas.forEachIndexed { index, delta ->
            if (delta.isNotEmpty()) onToken?.invoke(delta)
            if (index == 0) {
                firstObserved?.countDown()
                gateAfterFirst?.await(5, TimeUnit.SECONDS)
            }
        }
        return Result.success(
            OllamaChatReply(
                text = deltas.joinToString("").trim(),
                model = request.model,
                thinking = "",
                promptTokens = 12,
                completionTokens = deltas.size,
                tokensPerSecond = 100f,
                latencyMs = 1L,
                stopReason = "stop"
            )
        )
    }

    override suspend fun listCompletionModels(hostUrl: String): Result<List<OllamaModelInfo>> =
        Result.success(
            listOf(OllamaModelInfo(OPT_MODEL, 1_000_000L, false, "Q4_K_M", 4096))
        )

    override suspend fun loadedModelFootprint(hostUrl: String, model: String): Result<OllamaModelFootprint> =
        footprint?.let { Result.success(it) }
            ?: Result.failure(UnsupportedOperationException("el proveedor falso no declara RAM"))
}

private fun optimizationEngine(
    provider: ProveedorInferencia,
    chatStore: ChatHistoryStore? = null
): ClawEngine {
    val engine = ClawEngine(
        ollamaClient = provider,
        configStore = InMemoryOllamaConfigStore(),
        chatStore = chatStore
    )
    engine.updateOllamaConfig("http://127.0.0.1:11434", OPT_MODEL, "", false)
    return engine
}

private fun optimizationHistory(): List<ChatMessage> = List(OPT_HISTORY_SIZE) { index ->
    ChatMessage(
        id = "hist-$index",
        sender = if (index % 2 == 0) "USER" else "JARVIS",
        text = "mensaje-$index-" + "x".repeat(80),
        timestamp = "12:00:00"
    )
}

private fun optimizationHistoryStore(): InMemoryChatHistoryStore =
    InMemoryChatHistoryStore().apply { save(optimizationHistory()) }

private val optimizationThreadMx =
    ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean

private fun optimizationAllocatedBytes(): Long? {
    val bean = optimizationThreadMx ?: return null
    if (!bean.isThreadAllocatedMemorySupported) return null
    if (!bean.isThreadAllocatedMemoryEnabled) {
        runCatching { bean.setThreadAllocatedMemoryEnabled(true) }
    }
    if (!bean.isThreadAllocatedMemoryEnabled) return null
    return runCatching { bean.totalThreadAllocatedBytes }.getOrNull()?.takeIf { it >= 0L }
}

private class OptimizationPayloadServer {
    val bodies = CopyOnWriteArrayList<ByteArray>()
    private val executor = java.util.concurrent.Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable).apply { isDaemon = true }
    }

    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/chat") { exchange ->
            bodies += exchange.requestBody.readBytes()
            val terminal = """{"model":"$OPT_MODEL","message":{"role":"assistant","content":"OK"},"done":true,"done_reason":"stop","prompt_eval_count":12,"eval_count":1,"eval_duration":1000000}"""
            val bytes = (terminal + "\n").toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/x-ndjson")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(bytes) }
        }
        createContext("/api/ps") { exchange ->
            val body = """{"models":[{"name":"$OPT_MODEL","size":1000000,"size_vram":0,"context_length":4096,"details":{"quantization_level":"Q4_K_M"}}]}"""
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        setExecutor(executor)
        start()
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"
    fun stop() {
        server.stop(0)
        executor.shutdownNow()
    }
}

fun main() = runBlocking<Unit> {
    System.setProperty("sun.net.httpserver.nodelay", "true")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    println("=== OPT-1: una petición por turno y sin espera artificial antes del proveedor ===")
    val latencyProvider = OptimizationFakeProvider(listOf("OK"))
    val latencyEngine = optimizationEngine(latencyProvider)
    latencyEngine.sendChatMessage("calentamiento", null, null, null)
    latencyProvider.requests.clear()
    val arrivalSamples = mutableListOf<Long>()
    repeat(15) { index ->
        latencyProvider.turnStartedNanos = System.nanoTime()
        latencyEngine.sendChatMessage("turno $index", null, null, null)
        arrivalSamples += latencyProvider.requests.last().arrivalMs
    }
    val medianArrivalMs = arrivalSamples.sorted()[arrivalSamples.size / 2]
    optimizationMetric("latencia_mediana_hasta_proveedor", medianArrivalMs, "ms")
    optimizationMetric("peticiones_por_turno", latencyProvider.requests.size / arrivalSamples.size, "peticiones")
    optimizationCheck(
        "el proveedor recibe exactamente una petición por turno",
        latencyProvider.requests.size == arrivalSamples.size,
        "turnos=${arrivalSamples.size} peticiones=${latencyProvider.requests.size}"
    )
    optimizationCheck(
        "no hay una espera fija de cientos de milisegundos antes del proveedor",
        medianArrivalMs < 200,
        "mediana=${medianArrivalMs}ms umbral=200ms"
    )

    println()
    println("=== OPT-2: historial grande -> sólo los últimos diez turnos entran al payload ===")
    val historyProvider = OptimizationFakeProvider(listOf("OK"))
    optimizationEngine(historyProvider, optimizationHistoryStore())
        .sendChatMessage("calentamiento de historial", null, null, null)

    val measuredHistoryStore = optimizationHistoryStore()
    val measuredHistoryProvider = OptimizationFakeProvider(listOf("OK"))
    val measuredHistoryEngine = optimizationEngine(measuredHistoryProvider, measuredHistoryStore)
    val allocatedBefore = optimizationAllocatedBytes()
    measuredHistoryEngine.sendChatMessage("turno medido", null, null, null)
    val allocatedAfter = optimizationAllocatedBytes()
    val allocatedDelta = if (allocatedBefore != null && allocatedAfter != null &&
        allocatedBefore >= 0L && allocatedAfter >= 0L && allocatedAfter >= allocatedBefore
    ) {
        allocatedAfter - allocatedBefore
    } else null
    val historyRequest = measuredHistoryProvider.requests.single()
    val expectedHistory = optimizationHistory()
        .filter { it.sender == "USER" || it.sender == "JARVIS" }
        .filterNot { it.id == "c-1" }
        .takeLast(10)
        .map { OllamaChatMessage(if (it.sender == "USER") "user" else "assistant", it.text) }

    optimizationMetric("historial_previo_en_memoria", OPT_HISTORY_SIZE, "mensajes")
    optimizationMetric("historial_enviado", historyRequest.history.size, "mensajes")
    optimizationMetric("bytes_asignados_turno_historial_grande", allocatedDelta ?: -1L, "bytes")
    optimizationMetric("caracteres_de_historial_enviado", historyRequest.history.sumOf { it.content.length }, "caracteres")
    optimizationCheck(
        "el payload conserva exactamente los últimos diez turnos válidos",
        historyRequest.history == expectedHistory,
        "enviados=${historyRequest.history.size} primero='${historyRequest.history.firstOrNull()?.content?.take(24)}'"
    )
    optimizationCheck(
        "el contexto estimado se sigue transmitiendo al runtime",
        historyRequest.contextTokens == 4096,
        "num_ctx=${historyRequest.contextTokens}"
    )
    optimizationCheck(
        "la JVM mide allocations con valores no negativos",
        allocatedDelta != null,
        "antes=$allocatedBefore despues=$allocatedAfter delta=$allocatedDelta"
    )
    optimizationCheck(
        "el turno no asigna objetos por los 19 990 mensajes que no enviará",
        allocatedDelta != null && allocatedDelta < 1_200_000,
        "asignados=$allocatedDelta bytes maximo=1200000"
    )

    println()
    println("=== OPT-3: una ráfaga de 200 deltas no obliga a 200 reescrituras de la burbuja ===")
    val streamDeltas = List(OPT_STREAM_DELTAS) { "t$it" }
    val releaseStream = CountDownLatch(1)
    val firstStreamObserved = CountDownLatch(1)
    val streamProvider = OptimizationFakeProvider(streamDeltas, releaseStream, firstStreamObserved)
    val streamEngine = optimizationEngine(streamProvider)
    val publicationsBefore = streamEngine.streamingChunkPublicationCount
    val baselineIds = streamEngine.chatMessages.value.map { it.id }.toSet()
    val streamSnapshots = CopyOnWriteArrayList<String>()
    val streamWatcher = scope.launch {
        streamEngine.chatMessages.collect { list ->
            list.lastOrNull { it.sender == "JARVIS" && it.id !in baselineIds }
                ?.let { streamSnapshots += it.text }
        }
    }
    val streamTurn = scope.async(Dispatchers.Default) {
        streamEngine.sendChatMessage("stream rápido", null, null, null)
    }
    var firstSeenBeforeRelease = false
    var firstSnapshotBeforeRelease: String? = null
    var streamTurnCompleted = false
    try {
        firstSeenBeforeRelease = firstStreamObserved.await(5, TimeUnit.SECONDS)
        firstSnapshotBeforeRelease = streamSnapshots.firstOrNull()
        releaseStream.countDown()
        streamTurnCompleted = withTimeoutOrNull(5_000L) {
            streamTurn.await()
            true
        } == true
        delay(30)
    } finally {
        releaseStream.countDown()
        streamWatcher.cancel()
        if (!streamTurnCompleted) streamTurn.cancel()
    }

    val finalStreamText = streamDeltas.joinToString("")
    val streamPublicationCount = streamEngine.streamingChunkPublicationCount - publicationsBefore
    val finalBubbleText = streamEngine.chatMessages.value
        .lastOrNull { it.sender == "JARVIS" && it.id !in baselineIds }?.text
    optimizationMetric("publicaciones_burbuja_por_rafaga", streamPublicationCount, "actualizaciones")
    optimizationMetric("deltas_recibidos", streamDeltas.size, "deltas")
    optimizationCheck(
        "el turno de streaming termina dentro del límite de la prueba",
        streamTurnCompleted,
        "completado=$streamTurnCompleted limite=5000ms"
    )
    optimizationCheck(
        "el primer delta se publica antes de soltar el resto de la ráfaga",
        firstSeenBeforeRelease && firstSnapshotBeforeRelease == streamDeltas.first(),
        "observado=$firstSeenBeforeRelease texto='$firstSnapshotBeforeRelease'"
    )
    optimizationCheck(
        "la ráfaga no produce una reescritura por cada delta",
        streamPublicationCount <= 40,
        "actualizaciones=$streamPublicationCount maximo=40"
    )
    optimizationCheck(
        "el texto final sigue siendo la concatenación exacta de todos los deltas",
        finalBubbleText == finalStreamText,
        "chars=${finalBubbleText?.length} esperados=${finalStreamText.length}"
    )
    optimizationCheck(
        "el turno deja una sola burbuja JARVIS y apaga la espera",
        streamEngine.chatMessages.value.count { it.sender == "JARVIS" && it.id !in baselineIds } == 1 &&
            streamEngine.chatAwaitingRuntime.value == null,
        "burbujas=${streamEngine.chatMessages.value.count { it.sender == "JARVIS" && it.id !in baselineIds }} espera=${streamEngine.chatAwaitingRuntime.value}"
    )

    println()
    println("=== OPT-4: el progreso del puente Qwen tampoco publica por cada delta ===")
    val qwenProvider = OptimizationFakeProvider(
        streamDeltas,
        footprint = OllamaModelFootprint(OPT_MODEL, 128f, 0f, 4096, "Q4_K_M")
    )
    val qwenBridge = QwenModelBridgeService(
        context = Context(),
        provider = qwenProvider,
        configProvider = { OllamaConfig(hostUrl = "http://127.0.0.1:11434", modelName = OPT_MODEL) }
    )
    val qwenStates = CopyOnWriteArrayList<QwenModelBridgeState>()
    val qwenWatcher = scope.launch {
        qwenBridge.bridgeState.collect { qwenStates += it }
    }
    val qwenResult = try {
        qwenBridge.runTestInference("stream rápido")
    } finally {
        try {
            delay(30)
        } finally {
            qwenWatcher.cancel()
        }
    }
    val qwenInferring = qwenStates.filterIsInstance<QwenModelBridgeState.Inferring>()
    val qwenPublicationCount = qwenBridge.progressPublicationCount

    optimizationMetric("publicaciones_progreso_qwen", qwenPublicationCount, "actualizaciones")
    optimizationCheck(
        "el puente limita las publicaciones de progreso durante la ráfaga",
        qwenPublicationCount <= 40,
        "actualizaciones=$qwenPublicationCount maximo=40"
    )
    optimizationCheck(
        "el primer token sigue publicando progreso inmediato",
        qwenInferring.firstOrNull { it.currentTokens > 0 }?.currentTokens == 1,
        "primero=${qwenInferring.firstOrNull { it.currentTokens > 0 }}"
    )
    optimizationCheck(
        "el resultado final es el texto completo y el estado termina en Ready",
        qwenResult.outputText == finalStreamText && qwenBridge.bridgeState.value is QwenModelBridgeState.Ready,
        "chars=${qwenResult.outputText.length} estado=${qwenBridge.bridgeState.value}"
    )

    println()
    println("=== OPT-5: el serializador real mide bytes y mensajes del payload ===")
    val payloadServer = OptimizationPayloadServer()
    try {
        val payloadEngine = ClawEngine(
            ollamaClient = OllamaClient(),
            configStore = InMemoryOllamaConfigStore(),
            chatStore = optimizationHistoryStore()
        )
        payloadEngine.updateOllamaConfig(payloadServer.baseUrl, OPT_MODEL, "", false)
        payloadEngine.sendChatMessage("payload medido", null, null, null)
        val payloadBytes = payloadServer.bodies.single()
        val root = Json.parseToJsonElement(payloadBytes.decodeToString()).jsonObject
        val messages = root.getValue("messages").jsonArray
        val options = root.getValue("options").jsonObject
        val contextTokens = options.getValue("num_ctx").jsonPrimitive.content.toInt()
        val sentHistory = messages.drop(1).dropLast(1).map {
            OllamaChatMessage(
                role = it.jsonObject.getValue("role").jsonPrimitive.content,
                content = it.jsonObject.getValue("content").jsonPrimitive.content
            )
        }

        optimizationMetric("bytes_payload_ollama", payloadBytes.size, "bytes")
        optimizationMetric("mensajes_payload_ollama", messages.size, "mensajes")
        optimizationCheck(
            "el payload real contiene sistema + diez turnos + usuario",
            messages.size == 12 && sentHistory == expectedHistory,
            "mensajes=${messages.size} historial=${sentHistory.size}"
        )
        optimizationCheck(
            "el payload real declara la ventana de contexto estimada",
            contextTokens == 4096,
            "num_ctx=$contextTokens"
        )
    } finally {
        payloadServer.stop()
    }

    scope.cancel()
    println()
    if (optimizationFailures == 0) println("RESULTADO OPTIMIZACIÓN: 0 FAIL")
    else println("RESULTADO OPTIMIZACIÓN: $optimizationFailures FAIL")
    if (optimizationFailures != 0) throw AssertionError("$optimizationFailures aserción(es) de optimización fallaron")
}
