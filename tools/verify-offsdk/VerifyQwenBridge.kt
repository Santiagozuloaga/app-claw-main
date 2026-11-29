package verify

import android.content.Context
import com.example.clawcode.core.model.ModelDescriptor
import com.example.clawcode.core.model.QwenModelBridgeService
import com.example.clawcode.core.model.QwenModelBridgeState
import com.example.clawcode.data.model.OllamaConfig
import com.example.clawcode.engine.OllamaChatReply
import com.example.clawcode.engine.OllamaChatRequest
import com.example.clawcode.engine.OllamaClient
import com.example.clawcode.engine.OllamaModelFootprint
import com.example.clawcode.engine.OllamaModelInfo
import com.example.clawcode.engine.ProveedorInferencia
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

private var failures = 0

private fun check(name: String, condition: Boolean, detail: String) {
    if (condition) println("  PASS  $name -> $detail")
    else { failures++; println("  FAIL  $name -> $detail") }
}

private fun descriptorQwen(nombre: String = "modelo-previo") = ModelDescriptor(
    id = nombre,
    name = nombre,
    version = "",
    sizeBytes = 397_458_432L,
    sha256 = "",
    downloadUrl = ""
)

private const val HOST = "http://127.0.0.1:11434"

/** Runtime de pega: registra la petición de descarga para comprobar el contrato con Ollama. */
private class RuntimeDePega {
    val descargas = CopyOnWriteArrayList<String>()

    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/tags") { exchange ->
            exchange.respond(
                """{"models":[{"name":"qwen2.5:0.5b","size":397458432,"details":{"quantization_level":"Q4_K_M","context_length":4096},"capabilities":["completion"]}]}"""
            )
        }
        createContext("/api/ps") { exchange ->
            exchange.respond(
                """{"models":[{"name":"qwen2.5:0.5b","size":397458432,"size_vram":0,"context_length":4096,"details":{"quantization_level":"Q4_K_M"}}]}"""
            )
        }
        createContext("/api/generate") { exchange ->
            descargas += exchange.requestBody.readBytes().decodeToString()
            exchange.respond("""{"model":"qwen2.5:0.5b","response":"","done":true}""")
        }
        start()
    }

    val url: String get() = "http://127.0.0.1:${server.address.port}"
    fun stop() = server.stop(0)
}

private class ProveedorCancelacionFootprint : ProveedorInferencia {
    override val nombre: String = "proveedor-cancelacion-footprint"

    override suspend fun chat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): Result<OllamaChatReply> = Result.success(
        OllamaChatReply(
            text = "respuesta de prueba",
            model = request.model,
            thinking = "",
            promptTokens = 1,
            completionTokens = 1,
            tokensPerSecond = 1f,
            latencyMs = 1L,
            stopReason = "stop"
        )
    )

    override suspend fun listCompletionModels(hostUrl: String): Result<List<OllamaModelInfo>> =
        Result.success(
            listOf(
                OllamaModelInfo(
                    name = "modelo-previo",
                    sizeBytes = 397_458_432L,
                    isCloudStub = false,
                    quantType = "Q4_ANTERIOR",
                    contextLength = 4096
                )
            )
        )

    override suspend fun loadedModelFootprint(
        hostUrl: String,
        model: String
    ): Result<OllamaModelFootprint> = throw CancellationException("footprint cancelado de prueba")
}

private class ProveedorMetadataPrueba(
    private val footprint: OllamaModelFootprint? = null,
    private val cancelarEnFootprintNumero: Int? = null,
    private val cancelarAlFinalizarFootprintNumero: Int? = null
) : ProveedorInferencia {
    override val nombre: String = "proveedor-metadata-prueba"
    private var consultasFootprint = 0

    override suspend fun chat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): Result<OllamaChatReply> = Result.success(
        OllamaChatReply(
            text = "respuesta de prueba",
            model = request.model,
            thinking = "",
            promptTokens = 1,
            completionTokens = 1,
            tokensPerSecond = 1f,
            latencyMs = 1L,
            stopReason = "stop"
        )
    )

    override suspend fun listCompletionModels(hostUrl: String): Result<List<OllamaModelInfo>> =
        Result.success(
            listOf(
                OllamaModelInfo(
                    name = "modelo-previo",
                    sizeBytes = 397_458_432L,
                    isCloudStub = false,
                    quantType = "Q4_ANTERIOR",
                    contextLength = 4096
                )
            )
        )

    override suspend fun loadedModelFootprint(
        hostUrl: String,
        model: String
    ): Result<OllamaModelFootprint> {
        consultasFootprint++
        if (consultasFootprint == cancelarEnFootprintNumero) {
            throw CancellationException("footprint cancelado de prueba")
        }
        if (consultasFootprint == cancelarAlFinalizarFootprintNumero) {
            currentCoroutineContext().cancel()
        }
        return footprint?.let { Result.success(it) }
            ?: Result.failure(UnsupportedOperationException("Sin footprint en esta prueba"))
    }
}

private class ProveedorFalloYBloqueoQwen : ProveedorInferencia {
    override val nombre: String = "proveedor-fallo-y-bloqueo-qwen"
    val segundoChatIniciado = CountDownLatch(1)
    val liberarSegundoChat = CountDownLatch(1)
    private val consultas = AtomicInteger(0)

    override suspend fun chat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): Result<OllamaChatReply> {
        if (consultas.incrementAndGet() == 1) {
            return Result.failure(IllegalStateException("fallo inicial de prueba"))
        }
        onToken?.invoke("delta del segundo chat")
        segundoChatIniciado.countDown()
        if (!liberarSegundoChat.await(5, TimeUnit.SECONDS)) {
            throw IllegalStateException("el segundo chat no fue liberado")
        }
        return Result.success(
            OllamaChatReply(
                text = "respuesta del segundo chat",
                model = request.model,
                thinking = "",
                promptTokens = 1,
                completionTokens = 1,
                tokensPerSecond = 1f,
                latencyMs = 1L,
                stopReason = "stop"
            )
        )
    }

    override suspend fun listCompletionModels(hostUrl: String): Result<List<OllamaModelInfo>> =
        Result.success(
            listOf(
                OllamaModelInfo(
                    name = "modelo-previo",
                    sizeBytes = 397_458_432L,
                    isCloudStub = false,
                    quantType = "Q4_ANTERIOR",
                    contextLength = 4096
                )
            )
        )

    override suspend fun loadedModelFootprint(
        hostUrl: String,
        model: String
    ): Result<OllamaModelFootprint> = Result.failure(
        UnsupportedOperationException("Esta prueba no consulta memoria")
    )

    override suspend fun unloadModel(hostUrl: String, model: String): Result<Unit> =
        Result.success(Unit)
}

private class ProveedorDiferidoQwen(
    private val fallarChat: Boolean = false,
    private val diferenciarCatalogo: Boolean = false
) : ProveedorInferencia {
    override val nombre: String = "proveedor-diferido-qwen"
    val chatIniciado = CountDownLatch(1)
    val liberarChat = CountDownLatch(1)
    val catalogoIniciado = CountDownLatch(1)
    val liberarCatalogo = CountDownLatch(1)
    val descargas = CopyOnWriteArrayList<Pair<String, String>>()
    val consultasFootprint = AtomicInteger(0)

    override suspend fun chat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): Result<OllamaChatReply> {
        onToken?.invoke("delta inicial")
        chatIniciado.countDown()
        if (!liberarChat.await(5, TimeUnit.SECONDS)) {
            throw IllegalStateException("el chat diferido no fue liberado")
        }
        repeat(10) { indice -> onToken?.invoke("delta tardío $indice") }
        if (fallarChat) {
            return Result.failure(IllegalStateException("fallo tardío de prueba"))
        }
        return Result.success(
            OllamaChatReply(
                text = "respuesta tardía de ${request.model}",
                model = request.model,
                thinking = "",
                promptTokens = 1,
                completionTokens = 2,
                tokensPerSecond = 1f,
                latencyMs = 1L,
                stopReason = "stop"
            )
        )
    }

    override suspend fun listCompletionModels(hostUrl: String): Result<List<OllamaModelInfo>> {
        if (diferenciarCatalogo) {
            catalogoIniciado.countDown()
            if (!liberarCatalogo.await(5, TimeUnit.SECONDS)) {
                throw IllegalStateException("el catálogo diferido no fue liberado")
            }
        }
        return Result.success(
            listOf(
                OllamaModelInfo(
                    name = "modelo-previo",
                    sizeBytes = 397_458_432L,
                    isCloudStub = false,
                    quantType = "Q4_ANTERIOR",
                    contextLength = 4096
                )
            )
        )
    }

    override suspend fun loadedModelFootprint(
        hostUrl: String,
        model: String
    ): Result<OllamaModelFootprint> {
        consultasFootprint.incrementAndGet()
        return Result.failure(
            UnsupportedOperationException("Esta prueba no consulta memoria")
        )
    }

    override suspend fun unloadModel(hostUrl: String, model: String): Result<Unit> {
        descargas += hostUrl to model
        return Result.success(Unit)
    }
}

private class ProveedorConcurrenciaQwen : ProveedorInferencia {
    override val nombre: String = "proveedor-concurrencia-qwen"
    val firstChatStarted = CountDownLatch(1)
    val releaseFirstChat = CountDownLatch(1)
    private val chatCalls = AtomicInteger(0)

    override suspend fun chat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): Result<OllamaChatReply> {
        if (chatCalls.incrementAndGet() == 1) {
            firstChatStarted.countDown()
            if (!releaseFirstChat.await(5, TimeUnit.SECONDS)) {
                throw IllegalStateException("la primera inferencia de prueba no fue liberada")
            }
        }
        return Result.success(
            OllamaChatReply(
                text = "respuesta de ${request.model}",
                model = request.model,
                thinking = "",
                promptTokens = 1,
                completionTokens = 1,
                tokensPerSecond = 1f,
                latencyMs = 1L,
                stopReason = "stop"
            )
        )
    }

    override suspend fun listCompletionModels(hostUrl: String): Result<List<OllamaModelInfo>> =
        Result.success(
            listOf(
                OllamaModelInfo(
                    name = "modelo-previo",
                    sizeBytes = 397_458_432L,
                    isCloudStub = false,
                    quantType = "Q4_ANTERIOR",
                    contextLength = 4096
                )
            )
        )

    override suspend fun loadedModelFootprint(
        hostUrl: String,
        model: String
    ): Result<OllamaModelFootprint> = Result.success(
        OllamaModelFootprint(
            model = model,
            ramMb = 128f,
            vramMb = 0f,
            contextLength = 2048,
            quantType = "Q8_PRUEBA"
        )
    )
}

private fun HttpExchange.respond(cuerpo: String) {
    val bytes = cuerpo.toByteArray()
    responseHeaders.add("Content-Type", "application/json")
    sendResponseHeaders(200, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

private class ProveedorSinDescarga(
    private val cancelChat: Boolean = false
) : ProveedorInferencia {
    override val nombre: String = "proveedor-sin-descarga"

    override suspend fun chat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): Result<OllamaChatReply> {
        if (cancelChat) throw CancellationException("inferencia cancelada de prueba")
        return Result.failure(UnsupportedOperationException("Esta prueba no ejecuta chat"))
    }

    override suspend fun listCompletionModels(hostUrl: String): Result<List<OllamaModelInfo>> =
        Result.success(
            listOf(
                OllamaModelInfo(
                    name = "modelo-de-prueba",
                    sizeBytes = 397_458_432L,
                    isCloudStub = false,
                    quantType = "Q4_K_M",
                    contextLength = 4096
                )
            )
        )

    override suspend fun loadedModelFootprint(
        hostUrl: String,
        model: String
    ): Result<OllamaModelFootprint> = Result.failure(
        UnsupportedOperationException("Esta prueba no consulta memoria")
    )
}

fun main() {
    val liveInfo = runBlocking { primerModeloLocalInfo() }

    println("=== QWEN-1: runTestInference() ejecuta inferencia REAL ===")
    if (liveInfo == null) {
        omitirLive("QWEN-1", "sin Ollama real en $HOST")
    } else runBlocking {
        val bridge = QwenModelBridgeService(
            context = Context(),
            configProvider = { OllamaConfig(hostUrl = HOST, modelName = liveInfo.name) }
        )
        val result = bridge.runTestInference("Di la palabra VERDE y nada mas.")
        println("    outputText    : ${result.outputText}")
        println("    modelVersion  : ${result.modelVersion}")
        println("    latencyMs     : ${result.latencyMs}")
        println("    tokensPerSecond: ${result.tokensPerSecond}")
        println("    memoryMb      : ${result.memoryMb} (${result.memoryOrigin})")
        println("    bridgeState   : ${bridge.bridgeState.value}")

        check("respuesta real del modelo", result.outputText.isNotBlank() && !result.outputText.startsWith("Sin respuesta"),
            result.outputText)
        check("no es el texto simulado antiguo",
            !result.outputText.contains("Inferencia completada exitosamente mediante el puente Qwen"), "sin plantilla")
        check("no es la respuesta 'hola/jarvis' simulada",
            !result.outputText.contains("Todos los subsistemas de inferencia operan"), "sin plantilla")
        check("t/s real medido (antes inventado con delay(25))", result.tokensPerSecond > 0f, "${result.tokensPerSecond}")
        check("la memoria publicada viene de /api/ps y dice de dónde",
            result.memoryMb > 0f && result.memoryMb != 2450.0f && result.memoryOrigin.contains("RAM declarada"),
            "${result.memoryMb} MB · ${result.memoryOrigin}")
        check("modelVersion informa el endpoint real", result.modelVersion.contains(HOST), result.modelVersion)
        val state = bridge.bridgeState.value
        check("estado Ready con nombre de modelo real", state is QwenModelBridgeState.Ready &&
                state.modelName == liveInfo.name, "$state")
        val quantEsperada = liveInfo.quantType.takeIf { it.isNotBlank() && it != "desconocida" }
        check("quantType real del servidor", state is QwenModelBridgeState.Ready &&
                quantEsperada != null && state.quantType == quantEsperada,
            "esperada=$quantEsperada actual=${(state as? QwenModelBridgeState.Ready)?.quantType}")
        check("contextLength real del servidor", state is QwenModelBridgeState.Ready &&
                state.contextLength > 0, "${(state as? QwenModelBridgeState.Ready)?.contextLength}")
        check("el tamaño publicado dice si es RAM o peso en disco",
            (state as? QwenModelBridgeState.Ready)?.sizeOrigin?.contains("RAM") == true,
            "${(state as? QwenModelBridgeState.Ready)?.sizeOrigin}")
        check("activeModelName actualizado al modelo real", bridge.activeModelName == liveInfo.name, bridge.activeModelName)
    }

    println()
    println("=== QWEN-2: runTestInference() con runtime caído -> estado Error veraz ===")
    runBlocking {
        val bridge = QwenModelBridgeService(
            context = Context(),
            configProvider = { OllamaConfig(hostUrl = "http://127.0.0.1:11499", modelName = "qwen2.5:0.5b") }
        )
        val result = bridge.runTestInference("hola")
        println("    outputText : ${result.outputText.take(150)}")
        println("    bridgeState: ${bridge.bridgeState.value}")
        check("estado Error (antes siempre fingía Ready)",
            bridge.bridgeState.value is QwenModelBridgeState.Error, "${bridge.bridgeState.value}")
        check("no finge tokens por segundo", result.tokensPerSecond == 0f, "${result.tokensPerSecond}")
        check("no publica memoria inventada", result.memoryMb == 0f && result.memoryOrigin.contains("sin dato"),
            "${result.memoryMb} · ${result.memoryOrigin}")
        check("explica el fallo real", result.outputText.contains("Sin respuesta del modelo"), result.outputText.take(120))
    }

    println()
    println("=== QWEN-3: loadQwenModelAsync() verifica contra el servidor en vez de simular tensores ===")
    if (liveInfo == null) {
        omitirLive("QWEN-3", "sin Ollama real en $HOST")
    } else runBlocking {
        val bridge = QwenModelBridgeService(
            context = Context(),
            configProvider = { OllamaConfig(hostUrl = HOST, modelName = liveInfo.name) }
        )
        val descriptor = ModelDescriptor(
            id = "qwen-3.5-3b-gguf",
            name = "Qwen 3.5 3B GGUF (Q4_K_M)",
            version = "3.5",
            sizeBytes = 1_900_000_000L,
            sha256 = "0".repeat(64),
            downloadUrl = "https://example.invalid/qwen-3.5-3b.gguf"
        )

        val started = System.currentTimeMillis()
        val ok = bridge.loadQwenModelAsync(descriptor)
        val elapsed = System.currentTimeMillis() - started
        val state = bridge.bridgeState.value as? QwenModelBridgeState.Ready
        println("    bridgeState : $state")
        println("    activo      : ${bridge.activeModelName}")
        println("    duracion    : ${elapsed}ms (antes: 800ms de delay(200)+delay(350)+delay(250))")

        val pesoEsperadoMb = liveInfo.sizeBytes / (1024f * 1024f)
        val quantEsperada = liveInfo.quantType.ifBlank { "sin dato del runtime" }
        check("devuelve true con el servidor respondiendo", ok, "ok=$ok")
        check("NO declara Ready con el nombre ficticio del descriptor",
            state != null && state.modelName != descriptor.name, "${state?.modelName}")
        check("resuelve al modelo que el servidor sirve de verdad",
            state?.modelName == liveInfo.name, "${state?.modelName}")
        check("tamaño real del peso, no el suelo inventado de 1850 MB",
            state != null && liveInfo.sizeBytes > 0L && abs(state.sizeMb - pesoEsperadoMb) < 0.1f,
            "${state?.sizeMb} MB · esperado=$pesoEsperadoMb MB")
        check("el tamaño verificado se declara como peso del catálogo, no como RAM cargada",
            state?.sizeOrigin?.contains("peso declarado") == true, "${state?.sizeOrigin}")
        check("cuantización real leída de /api/tags",
            liveInfo.quantType.isNotBlank() && state?.quantType == quantEsperada, "${state?.quantType}")
        check("contexto real del modelo, no el 8192 decorativo del descriptor",
            liveInfo.contextLength > 0 && state?.contextLength == liveInfo.contextLength,
            "${state?.contextLength}")
        check("sin delays falsos de 'mapeo de tensores GGUF'", elapsed < 5000, "${elapsed}ms")
        check("activeModelName coherente con lo verificado",
            bridge.activeModelName == liveInfo.name, bridge.activeModelName)
    }

    println()
    println("=== QWEN-4: loadQwenModelAsync() con runtime caído -> Error, no Ready fingido ===")
    runBlocking {
        val bridge = QwenModelBridgeService(
            context = Context(),
            configProvider = { OllamaConfig(hostUrl = "http://127.0.0.1:11499", modelName = "qwen2.5:0.5b") }
        )
        val ok = bridge.loadQwenModelAsync(
            ModelDescriptor(
                id = "qwen-3.5-3b-gguf",
                name = "Qwen 3.5 3B GGUF (Q4_K_M)",
                version = "3.5",
                sizeBytes = 1_900_000_000L,
                sha256 = "0".repeat(64),
                downloadUrl = "https://example.invalid/qwen-3.5-3b.gguf"
            )
        )
        println("    bridgeState: ${bridge.bridgeState.value}")
        check("devuelve false", !ok, "ok=$ok")
        check("estado Error (antes devolvía Ready con 1850 MB inventados)",
            bridge.bridgeState.value is QwenModelBridgeState.Error, "${bridge.bridgeState.value}")
        check("el error explica que no se pudo verificar",
            (bridge.bridgeState.value as? QwenModelBridgeState.Error)?.message?.contains("verificar") == true,
            (bridge.bridgeState.value as? QwenModelBridgeState.Error)?.message?.take(140).orEmpty())
        check("activeModelName no afirma un modelo que no se verificó",
            bridge.activeModelName == "sin verificar", bridge.activeModelName)
    }

    println()
    println("=== QWEN-5: descargar el modelo llama al runtime de verdad ===")
    runBlocking {
        val runtime = RuntimeDePega()
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = OllamaClient(),
            configProvider = { OllamaConfig(hostUrl = runtime.url, modelName = "qwen2.5:0.5b") }
        )
        val ok = bridge.loadQwenModelAsync(
            ModelDescriptor(
                id = "qwen2.5:0.5b",
                name = "qwen2.5:0.5b",
                version = "",
                sizeBytes = 397_458_432L,
                sha256 = "",
                downloadUrl = ""
            )
        )
        check("el modelo queda verificado antes de descargarlo", ok, "ok=$ok")
        val descargado = bridge.unloadModelAsync()
        check("la descarga se ejecuta contra el runtime", descargado && runtime.descargas.size == 1,
            "descargas=${runtime.descargas.size}")
        check("la petición pide keep_alive=0, que es lo que libera los pesos",
            runtime.descargas.firstOrNull()?.contains("\"keep_alive\":0") == true,
            runtime.descargas.firstOrNull().orEmpty().take(160))
        check("después de descargar el estado vuelve a 'sin verificar'",
            bridge.bridgeState.value is QwenModelBridgeState.Unloaded &&
                bridge.activeModelName == "sin verificar",
            "${bridge.bridgeState.value} · ${bridge.activeModelName}")
        runtime.stop()
    }

    println()
    println("=== QWEN-6: un proveedor sin endpoint de descarga lo declara ===")
    runBlocking {
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = ProveedorSinDescarga(),
            configProvider = { OllamaConfig(hostUrl = HOST, modelName = "modelo-de-prueba") }
        )
        val verificado = bridge.loadQwenModelAsync(
            ModelDescriptor(
                id = "modelo-de-prueba",
                name = "modelo-de-prueba",
                version = "",
                sizeBytes = 397_458_432L,
                sha256 = "",
                downloadUrl = ""
            )
        )
        check("el catálogo falso permite verificar el modelo antes de descargar", verificado, "verificado=$verificado")
        val descargado = bridge.unloadModelAsync()
        check("no finge que descargó nada", !descargado, "descargado=$descargado")
        check("el error dice que ese proveedor no expone el endpoint",
            (bridge.bridgeState.value as? QwenModelBridgeState.Error)?.message?.contains("no expone") == true,
            (bridge.bridgeState.value as? QwenModelBridgeState.Error)?.message?.take(140).orEmpty())
    }

    println()
    println("=== QWEN-7: descargar sin verificar no llama a ningún runtime ===")
    runBlocking {
        val runtime = RuntimeDePega()
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = OllamaClient(),
            configProvider = { OllamaConfig(hostUrl = runtime.url, modelName = "qwen2.5:0.5b") }
        )
        val descargado = bridge.unloadModelAsync()
        check("no hay nada que descargar y no se llama al servidor",
            !descargado && runtime.descargas.isEmpty(), "descargas=${runtime.descargas.size}")
        runtime.stop()
    }

    println()
    println("=== QWEN-8: cancelar la inferencia no deja el botón bloqueado en Inferring ===")
    runBlocking {
        val provider = ProveedorSinDescarga(cancelChat = true)
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = provider,
            configProvider = { OllamaConfig(hostUrl = HOST, modelName = "modelo-de-prueba") }
        )
        val descriptor = ModelDescriptor(
            id = "modelo-de-prueba",
            name = "modelo-de-prueba",
            version = "",
            sizeBytes = 397_458_432L,
            sha256 = "",
            downloadUrl = ""
        )
        check("el modelo queda verificado antes de cancelar", bridge.loadQwenModelAsync(descriptor), "verificado")
        var propagated = false
        try {
            bridge.runTestInference("cancelar")
        } catch (_: CancellationException) {
            propagated = true
        }
        check("la cancelación se propaga", propagated, "propagated=$propagated")
        check("restaura Ready con el modelo que ya estaba verificado",
            bridge.bridgeState.value is QwenModelBridgeState.Ready &&
                (bridge.bridgeState.value as QwenModelBridgeState.Ready).modelName == "modelo-de-prueba",
            "${bridge.bridgeState.value}")

        val fresh = QwenModelBridgeService(
            context = Context(),
            provider = provider,
            configProvider = { OllamaConfig(hostUrl = HOST, modelName = "modelo-de-prueba") }
        )
        var freshPropagated = false
        try {
            fresh.runTestInference("cancelar sin modelo verificado")
        } catch (_: CancellationException) {
            freshPropagated = true
        }
        check("sin modelo previo restaura Unloaded y vuelve a habilitar la prueba",
            freshPropagated && fresh.bridgeState.value is QwenModelBridgeState.Unloaded,
            "propagated=$freshPropagated estado=${fresh.bridgeState.value}")
    }

    println()
    println("=== QWEN-9: cancelar el footprint no deshace una inferencia ya completada ===")
    runBlocking {
        var modeloConfigurado = "modelo-previo"
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = ProveedorCancelacionFootprint(),
            configProvider = { OllamaConfig(hostUrl = HOST, modelName = modeloConfigurado) }
        )
        val descriptor = ModelDescriptor(
            id = "modelo-previo",
            name = "modelo-previo",
            version = "",
            sizeBytes = 397_458_432L,
            sha256 = "",
            downloadUrl = ""
        )
        check("hay un modelo previo verificado", bridge.loadQwenModelAsync(descriptor), "verificado")
        modeloConfigurado = "modelo-nuevo"
        var propagated = false
        try {
            bridge.runTestInference("cancelar después del chat")
        } catch (_: CancellationException) {
            propagated = true
        }
        val estado = bridge.bridgeState.value as? QwenModelBridgeState.Ready
        val resultado = bridge.lastTestResult.value
        check("la cancelación del footprint se propaga", propagated, "propagated=$propagated")
        check("conserva el modelo que sí completó la inferencia",
            bridge.activeModelName == "modelo-nuevo" && estado?.modelName == "modelo-nuevo",
            "activo=${bridge.activeModelName} estado=$estado")
        check("no hereda metadatos del modelo anterior sin footprint del nuevo",
            estado?.quantType == "sin dato del runtime" && estado.contextLength == 0 && estado.sizeMb == 0f,
            "estado=$estado")
        check("publica la respuesta real sin inventar memoria",
            resultado?.outputText == "respuesta de prueba" &&
                resultado.modelVersion.contains("modelo-nuevo") &&
                resultado.memoryMb == 0f && resultado.memoryOrigin == "sin dato del runtime",
            "resultado=$resultado")
    }

    println()
    println("=== QWEN-10: sin footprint se conservan sólo los metadatos del mismo modelo ===")
    runBlocking {
        var modeloConfigurado = "modelo-previo"
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = ProveedorMetadataPrueba(),
            configProvider = { OllamaConfig(hostUrl = HOST, modelName = modeloConfigurado) }
        )
        val descriptor = ModelDescriptor(
            id = "modelo-previo",
            name = "modelo-previo",
            version = "",
            sizeBytes = 397_458_432L,
            sha256 = "",
            downloadUrl = ""
        )
        check("el modelo previo queda verificado", bridge.loadQwenModelAsync(descriptor), "verificado")
        val estadoPrevio = bridge.bridgeState.value
        val resultado = bridge.runTestInference("mismo modelo sin footprint")
        val estado = bridge.bridgeState.value as? QwenModelBridgeState.Ready
        check("conserva exactamente los metadatos previos del mismo modelo",
            estado == estadoPrevio, "previo=$estadoPrevio actual=$estado")
        check("no presenta el peso previo como RAM usada",
            resultado.memoryMb == 0f && resultado.memoryOrigin == "sin dato del runtime",
            "memoria=${resultado.memoryMb} origen=${resultado.memoryOrigin}")

        modeloConfigurado = "modelo-nuevo"
        val resultadoNuevo = bridge.runTestInference("otro modelo sin footprint")
        val estadoNuevo = bridge.bridgeState.value as? QwenModelBridgeState.Ready
        check("un modelo distinto no hereda cuantización, contexto ni tamaño del anterior",
            estadoNuevo?.modelName == "modelo-nuevo" &&
                estadoNuevo.quantType == "sin dato del runtime" &&
                estadoNuevo.contextLength == 0 && estadoNuevo.sizeMb == 0f,
            "estado=$estadoNuevo")
        check("el resultado del modelo nuevo tampoco hereda memoria del anterior",
            resultadoNuevo.memoryMb == 0f && resultadoNuevo.memoryOrigin == "sin dato del runtime",
            "memoria=${resultadoNuevo.memoryMb} origen=${resultadoNuevo.memoryOrigin}")
    }

    println()
    println("=== QWEN-11: cancelar tras publicar no restaura un modelo que ya no está activo ===")
    runBlocking {
        var modeloConfigurado = "modelo-previo"
        val footprint = OllamaModelFootprint(
            model = "modelo-nuevo",
            ramMb = 128f,
            vramMb = 0f,
            contextLength = 2048,
            quantType = "Q8_PRUEBA"
        )
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = ProveedorMetadataPrueba(footprint = footprint, cancelarAlFinalizarFootprintNumero = 2),
            configProvider = { OllamaConfig(hostUrl = HOST, modelName = modeloConfigurado) }
        )
        val descriptor = ModelDescriptor(
            id = "modelo-previo",
            name = "modelo-previo",
            version = "",
            sizeBytes = 397_458_432L,
            sha256 = "",
            downloadUrl = ""
        )
        check("el modelo previo queda verificado", bridge.loadQwenModelAsync(descriptor), "verificado")
        bridge.runTestInference("primera inferencia completa")
        modeloConfigurado = "modelo-nuevo"
        var propagated = false
        try {
            bridge.runTestInference("cancelar después de un resultado ya publicado")
        } catch (_: CancellationException) {
            propagated = true
        }
        val estado = bridge.bridgeState.value as? QwenModelBridgeState.Ready
        val resultado = bridge.lastTestResult.value
        check("la cancelación posterior a la publicación se propaga", propagated, "propagated=$propagated")
        check("conserva el modelo y los metadatos de la inferencia completada",
            bridge.activeModelName == "modelo-nuevo" &&
                estado?.modelName == "modelo-nuevo" && estado.quantType == "Q8_PRUEBA" &&
                estado.contextLength == 2048 && estado.sizeMb == 128f,
            "activo=${bridge.activeModelName} estado=$estado")
        check("conserva el resultado válido en vez de restaurar otro modelo",
            resultado?.modelVersion?.contains("modelo-nuevo") == true &&
                resultado.outputText == "respuesta de prueba" && resultado.memoryMb == 128f,
            "resultado=$resultado")
    }

    println()
    println("=== QWEN-12: inferencias concurrentes no restauran un estado obsoleto ===")
    runBlocking {
        val provider = ProveedorConcurrenciaQwen()
        var modeloConfigurado = "modelo-previo"
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = provider,
            configProvider = { OllamaConfig(hostUrl = HOST, modelName = modeloConfigurado) }
        )
        val descriptor = ModelDescriptor(
            id = "modelo-previo",
            name = "modelo-previo",
            version = "",
            sizeBytes = 397_458_432L,
            sha256 = "",
            downloadUrl = ""
        )
        check("el modelo previo queda verificado", bridge.loadQwenModelAsync(descriptor), "verificado")
        val primera = async(Dispatchers.Default) { bridge.runTestInference("inferencia antigua") }
        val primeraEntro = provider.firstChatStarted.await(5, TimeUnit.SECONDS)
        modeloConfigurado = "modelo-nuevo"
        val segunda = async(Dispatchers.Default) { bridge.runTestInference("inferencia nueva") }
        try {
            val segundaAdelantada = withTimeoutOrNull(250L) {
                segunda.await()
                true
            } == true
            check("la segunda inferencia espera a que termine la primera",
                primeraEntro && !segundaAdelantada,
                "primera_entro=$primeraEntro segunda_adelantada=$segundaAdelantada")

            primera.cancel()
            provider.releaseFirstChat.countDown()
            val errorPrimera = runCatching {
                withTimeoutOrNull(5_000L) { primera.await() }
            }.exceptionOrNull()
            val resultadoSegunda = withTimeoutOrNull(5_000L) { segunda.await() }
            check("cancelar la primera se propaga y permite continuar",
                errorPrimera is CancellationException,
                "error=${errorPrimera?.javaClass?.simpleName}")
            check("la segunda inferencia conserva su propio modelo",
                resultadoSegunda?.modelVersion?.contains("modelo-nuevo") == true,
                "resultado=$resultadoSegunda")
            val estadoFinal = bridge.bridgeState.value
            check("el estado final no lo sobrescribe la restauración antigua",
                estadoFinal is QwenModelBridgeState.Ready &&
                    estadoFinal.modelName == "modelo-nuevo" &&
                    bridge.lastTestResult.value == resultadoSegunda,
                "estado=$estadoFinal resultado=${bridge.lastTestResult.value}")
        } finally {
            provider.releaseFirstChat.countDown()
            if (primera.isActive) primera.cancel()
            if (segunda.isActive) segunda.cancel()
        }
    }

    println()
    println("=== QWEN-13: un footprint incompleto no borra metadatos válidos del mismo modelo ===")
    runBlocking {
        val footprint = OllamaModelFootprint(
            model = "modelo-previo",
            ramMb = 128f,
            vramMb = 0f,
            contextLength = 0,
            quantType = "desconocida"
        )
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = ProveedorMetadataPrueba(footprint = footprint),
            configProvider = { OllamaConfig(hostUrl = HOST, modelName = "modelo-previo") }
        )
        val descriptor = ModelDescriptor(
            id = "modelo-previo",
            name = "modelo-previo",
            version = "",
            sizeBytes = 397_458_432L,
            sha256 = "",
            downloadUrl = ""
        )
        check("el modelo previo queda verificado", bridge.loadQwenModelAsync(descriptor), "verificado")
        bridge.runTestInference("footprint incompleto")
        val estado = bridge.bridgeState.value as? QwenModelBridgeState.Ready
        check("conserva la cuantización previa y rechaza el fallback desconocida",
            estado?.quantType == "Q4_ANTERIOR", "cuantizacion=${estado?.quantType}")
        check("conserva el contexto previo cuando el footprint informa cero",
            estado?.contextLength == 4096, "contexto=${estado?.contextLength}")
        check("sí actualiza la RAM cuando el runtime la informa",
            estado?.sizeMb == 128f && estado.sizeOrigin.contains("RAM"),
            "tamano=${estado?.sizeMb} origen=${estado?.sizeOrigin}")
    }

    println()
    println("=== QWEN-14: el mismo modelo en otro origen no hereda metadatos ===")
    runBlocking {
        var config = OllamaConfig(
            hostUrl = "http://127.0.0.1:11501",
            modelName = "modelo-previo",
            apiKey = "clave-falsa-a"
        )
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = ProveedorMetadataPrueba(),
            configProvider = { config }
        )
        check("el modelo previo se verifica en el primer origen",
            bridge.loadQwenModelAsync(descriptorQwen()), "verificado")
        config = config.copy(hostUrl = "http://127.0.0.1:11502")
        bridge.runTestInference("mismo nombre, otro host")
        val estadoHost = bridge.bridgeState.value as? QwenModelBridgeState.Ready
        check("cambiar de host borra cuantización, contexto y peso heredados",
            estadoHost?.modelName == "modelo-previo" &&
                estadoHost.quantType == "sin dato del runtime" &&
                estadoHost.contextLength == 0 && estadoHost.sizeMb == 0f,
            "estado=$estadoHost")

        var configClave = OllamaConfig(
            hostUrl = "http://127.0.0.1:11503",
            modelName = "modelo-previo",
            apiKey = "clave-falsa-a"
        )
        val bridgeClave = QwenModelBridgeService(
            context = Context(),
            provider = ProveedorMetadataPrueba(),
            configProvider = { configClave }
        )
        check("el modelo se verifica con la primera clave",
            bridgeClave.loadQwenModelAsync(descriptorQwen()), "verificado")
        configClave = configClave.copy(apiKey = "clave-falsa-b")
        bridgeClave.runTestInference("mismo host, otra clave")
        val estadoClave = bridgeClave.bridgeState.value as? QwenModelBridgeState.Ready
        check("cambiar sólo la clave tampoco hereda metadatos del origen anterior",
            estadoClave?.quantType == "sin dato del runtime" &&
                estadoClave.contextLength == 0 && estadoClave.sizeMb == 0f,
            "estado=$estadoClave")

        var configProveedor = OllamaConfig(
            hostUrl = "http://127.0.0.1:11513",
            modelName = "modelo-previo",
            apiKey = "clave-falsa-a",
            proveedor = "proveedor-a"
        )
        val bridgeProveedor = QwenModelBridgeService(
            context = Context(),
            provider = ProveedorMetadataPrueba(),
            configProvider = { configProveedor }
        )
        check("el modelo se verifica con el primer proveedor",
            bridgeProveedor.loadQwenModelAsync(descriptorQwen()), "verificado")
        configProveedor = configProveedor.copy(proveedor = "proveedor-b")
        bridgeProveedor.runTestInference("mismo host, otro proveedor")
        val estadoProveedor = bridgeProveedor.bridgeState.value as? QwenModelBridgeState.Ready
        check("cambiar sólo el proveedor tampoco hereda metadatos",
            estadoProveedor?.quantType == "sin dato del runtime" &&
                estadoProveedor.contextLength == 0 && estadoProveedor.sizeMb == 0f,
            "estado=$estadoProveedor")
    }

    println()
    println("=== QWEN-15: una respuesta y deltas tardíos no se publican tras cambiar de runtime ===")
    runBlocking {
        val provider = ProveedorDiferidoQwen()
        var config = OllamaConfig(hostUrl = "http://127.0.0.1:11504", modelName = "modelo-previo")
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = provider,
            configProvider = { config }
        )
        check("hay un modelo previo verificado",
            bridge.loadQwenModelAsync(descriptorQwen()), "verificado")
        val inferencia = async(Dispatchers.Default) { bridge.runTestInference("respuesta tardía") }
        try {
            check("el chat antiguo llega a emitir su primer delta",
                provider.chatIniciado.await(5, TimeUnit.SECONDS),
                "chat_iniciado=${provider.chatIniciado.count == 0L}")
            val publicacionesPrevias = bridge.progressPublicationCount
            check("el primer delta sí publica progreso antes del cambio",
                publicacionesPrevias > 0 && bridge.bridgeState.value is QwenModelBridgeState.Inferring,
                "publicaciones=$publicacionesPrevias estado=${bridge.bridgeState.value}")
            config = config.copy(modelName = "modelo-nuevo")
            provider.liberarChat.countDown()
            val resultado = withTimeoutOrNull(5_000L) { inferencia.await() }
            check("el resultado tardío se descarga sin publicar la respuesta ajena",
                resultado?.outputText?.contains("descartado") == true,
                "resultado=$resultado")
            check("el delta tardío tampoco incrementa las publicaciones",
                bridge.progressPublicationCount == publicacionesPrevias,
                "previas=$publicacionesPrevias actuales=${bridge.progressPublicationCount}")
            check("no se consulta memoria del runtime antiguo tras el cambio",
                provider.consultasFootprint.get() == 0,
                "consultas=${provider.consultasFootprint.get()}")
            check("el puente queda sin verificar y sin resultado ajeno",
                bridge.bridgeState.value is QwenModelBridgeState.Unloaded &&
                    bridge.activeModelName == "sin verificar" && bridge.lastTestResult.value == null,
                "estado=${bridge.bridgeState.value} activo=${bridge.activeModelName} resultado=${bridge.lastTestResult.value}")
        } finally {
            provider.liberarChat.countDown()
            if (inferencia.isActive) inferencia.cancel()
        }
    }

    println()
    println("=== QWEN-16: un fallo tardío no publica el error de otro runtime ===")
    runBlocking {
        val provider = ProveedorDiferidoQwen(fallarChat = true)
        var config = OllamaConfig(hostUrl = "http://127.0.0.1:11506", modelName = "modelo-previo")
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = provider,
            configProvider = { config }
        )
        check("hay un modelo previo verificado",
            bridge.loadQwenModelAsync(descriptorQwen()), "verificado")
        val inferencia = async(Dispatchers.Default) { bridge.runTestInference("fallo tardío") }
        try {
            check("el chat antiguo inicia antes del cambio",
                provider.chatIniciado.await(5, TimeUnit.SECONDS),
                "chat_iniciado=${provider.chatIniciado.count == 0L}")
            config = config.copy(hostUrl = "http://127.0.0.1:11507")
            provider.liberarChat.countDown()
            val resultado = withTimeoutOrNull(5_000L) { inferencia.await() }
            check("el fallo tardío se declara descartado", resultado?.outputText?.contains("descartado") == true,
                "resultado=$resultado")
            check("no publica Error ni lastTestResult del host anterior",
                bridge.bridgeState.value is QwenModelBridgeState.Unloaded &&
                    bridge.lastTestResult.value == null,
                "estado=${bridge.bridgeState.value} resultado=${bridge.lastTestResult.value}")
        } finally {
            provider.liberarChat.countDown()
            if (inferencia.isActive) inferencia.cancel()
        }
    }

    println()
    println("=== QWEN-17: un catálogo tardío no verifica el modelo en el runtime anterior ===")
    runBlocking {
        val provider = ProveedorDiferidoQwen(diferenciarCatalogo = true)
        var config = OllamaConfig(hostUrl = "http://127.0.0.1:11508", modelName = "modelo-previo")
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = provider,
            configProvider = { config }
        )
        val carga = async(Dispatchers.Default) { bridge.loadQwenModelAsync(descriptorQwen()) }
        try {
            check("la consulta antigua queda bloqueada",
                provider.catalogoIniciado.await(5, TimeUnit.SECONDS),
                "catalogo_iniciado=${provider.catalogoIniciado.count == 0L}")
            config = config.copy(hostUrl = "http://127.0.0.1:11509")
            provider.liberarCatalogo.countDown()
            val verificada = withTimeoutOrNull(5_000L) { carga.await() }
            check("la verificación tardía devuelve false", verificada == false, "verificada=$verificada")
            check("no publica Ready ni activa el modelo del host anterior",
                bridge.bridgeState.value is QwenModelBridgeState.Unloaded &&
                    bridge.activeModelName == "sin verificar",
                "estado=${bridge.bridgeState.value} activo=${bridge.activeModelName}")
        } finally {
            provider.liberarCatalogo.countDown()
            if (carga.isActive) carga.cancel()
        }
    }

    println()
    println("=== QWEN-18: descargar exige que el modelo verificado pertenezca al origen actual ===")
    runBlocking {
        val provider = ProveedorDiferidoQwen()
        var config = OllamaConfig(hostUrl = "http://127.0.0.1:11510", modelName = "modelo-previo")
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = provider,
            configProvider = { config }
        )
        check("el modelo se verifica en el primer origen",
            bridge.loadQwenModelAsync(descriptorQwen()), "verificado")
        config = config.copy(hostUrl = "http://127.0.0.1:11511")
        val descargado = bridge.unloadModelAsync()
        check("no envía la descarga al host nuevo", !descargado && provider.descargas.isEmpty(),
            "descargado=$descargado peticiones=${provider.descargas.toList()}")
        check("declara el cambio de origen y retira la verificación anterior",
            (bridge.bridgeState.value as? QwenModelBridgeState.Error)?.message?.contains("otro runtime") == true &&
                bridge.activeModelName == "sin verificar",
            "estado=${bridge.bridgeState.value} activo=${bridge.activeModelName}")
    }

    println()
    println("=== QWEN-19: un error sin modelo verificado no resurge desde otro origen ===")
    runBlocking {
        val provider = ProveedorFalloYBloqueoQwen()
        var config = OllamaConfig(hostUrl = "http://127.0.0.1:11514", modelName = "modelo-previo")
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = provider,
            configProvider = { config }
        )
        val inicial = bridge.runTestInference("fallo inicial")
        check("el primer fallo queda asociado a su runtime",
            inicial.outputText.contains("fallo inicial") &&
                bridge.bridgeState.value is QwenModelBridgeState.Error &&
                bridge.lastTestResult.value != null && bridge.activeModelName == "sin verificar",
            "resultado=$inicial estado=${bridge.bridgeState.value}")

        config = config.copy(hostUrl = "http://127.0.0.1:11515", modelName = "modelo-nuevo")
        val segunda = async(Dispatchers.Default) { bridge.runTestInference("segunda inferencia") }
        try {
            check("el segundo chat queda bloqueado en el host nuevo",
                provider.segundoChatIniciado.await(5, TimeUnit.SECONDS),
                "chat_iniciado=${provider.segundoChatIniciado.count == 0L}")
            check("la operación nueva no conserva el resultado del host anterior",
                bridge.lastTestResult.value == null &&
                    bridge.bridgeState.value is QwenModelBridgeState.Inferring,
                "estado=${bridge.bridgeState.value} resultado=${bridge.lastTestResult.value}")
            config = config.copy(hostUrl = "http://127.0.0.1:11516", modelName = "modelo-final")
            provider.liberarSegundoChat.countDown()
            val resultado = withTimeoutOrNull(5_000L) { segunda.await() }
            check("la respuesta tardía se descarta", resultado?.outputText?.contains("descartado") == true,
                "resultado=$resultado")
            check("no restaura el Error ni el lastTestResult del primer host",
                bridge.bridgeState.value is QwenModelBridgeState.Unloaded &&
                    bridge.lastTestResult.value == null && bridge.activeModelName == "sin verificar",
                "estado=${bridge.bridgeState.value} resultado=${bridge.lastTestResult.value}")
        } finally {
            provider.liberarSegundoChat.countDown()
            if (segunda.isActive) segunda.cancel()
        }
    }

    println()
    println("=== QWEN-20: un fallo de descarga no conserva el resultado de otro modelo ===")
    runBlocking {
        val provider = ProveedorSinDescarga()
        var config = OllamaConfig(hostUrl = "http://127.0.0.1:11517", modelName = "modelo-de-prueba")
        val bridge = QwenModelBridgeService(
            context = Context(),
            provider = provider,
            configProvider = { config }
        )
        check("el modelo A queda verificado",
            bridge.loadQwenModelAsync(descriptorQwen("modelo-de-prueba")), "verificado")
        config = config.copy(modelName = "modelo-otro")
        val fallo = bridge.runTestInference("inferencia del modelo B")
        check("el fallo de B publica su propio resultado",
            fallo.outputText.contains("Sin respuesta") &&
                fallo.modelVersion.contains("modelo-otro") && bridge.lastTestResult.value == fallo,
            "resultado=$fallo")
        val descargado = bridge.unloadModelAsync()
        check("descargar A falla sin heredar el resultado de B",
            !descargado && bridge.activeModelName == "modelo-de-prueba" &&
                bridge.lastTestResult.value == null &&
                bridge.bridgeState.value is QwenModelBridgeState.Error,
            "descargado=$descargado activo=${bridge.activeModelName} " +
                "estado=${bridge.bridgeState.value} resultado=${bridge.lastTestResult.value}")
    }

    println()
    if (failures == 0) println("RESULTADO QWEN BRIDGE: TODAS LAS PRUEBAS PASARON")
    else println("RESULTADO QWEN BRIDGE: $failures PRUEBA(S) FALLARON")
    if (failures != 0) kotlin.system.exitProcess(1)
}
