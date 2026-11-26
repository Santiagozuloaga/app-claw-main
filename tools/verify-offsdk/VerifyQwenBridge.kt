package verify

import android.content.Context
import com.example.clawcode.core.model.ModelDescriptor
import com.example.clawcode.core.model.QwenModelBridgeService
import com.example.clawcode.core.model.QwenModelBridgeState
import com.example.clawcode.data.model.OllamaConfig
import com.example.clawcode.engine.OllamaClient
import com.example.clawcode.engine.OpenAiCompatibleClient
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking

private var failures = 0

private fun check(name: String, condition: Boolean, detail: String) {
    if (condition) println("  PASS  $name -> $detail")
    else { failures++; println("  FAIL  $name -> $detail") }
}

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

private fun HttpExchange.respond(cuerpo: String) {
    val bytes = cuerpo.toByteArray()
    responseHeaders.add("Content-Type", "application/json")
    sendResponseHeaders(200, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

fun main() {
    println("=== QWEN-1: runTestInference() ejecuta inferencia REAL ===")
    runBlocking {
        val bridge = QwenModelBridgeService(
            context = Context(),
            configProvider = { OllamaConfig(hostUrl = HOST, modelName = "qwen2.5:0.5b") }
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
                (state as QwenModelBridgeState.Ready).modelName == "qwen2.5:0.5b", "$state")
        check("quantType real del servidor", state is QwenModelBridgeState.Ready &&
                state.quantType == "Q4_K_M", "${(state as? QwenModelBridgeState.Ready)?.quantType}")
        check("contextLength real del servidor", state is QwenModelBridgeState.Ready &&
                state.contextLength == 4096, "${(state as? QwenModelBridgeState.Ready)?.contextLength}")
        check("el tamaño publicado dice si es RAM o peso en disco",
            (state as? QwenModelBridgeState.Ready)?.sizeOrigin?.contains("RAM") == true,
            "${(state as? QwenModelBridgeState.Ready)?.sizeOrigin}")
        check("activeModelName actualizado al modelo real", bridge.activeModelName == "qwen2.5:0.5b", bridge.activeModelName)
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
    runBlocking {
        val bridge = QwenModelBridgeService(
            context = Context(),
            configProvider = { OllamaConfig(hostUrl = HOST, modelName = "qwen2.5:0.5b") }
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

        check("devuelve true con el servidor respondiendo", ok, "ok=$ok")
        check("NO declara Ready con el nombre ficticio del descriptor",
            state != null && state.modelName != descriptor.name, "${state?.modelName}")
        check("resuelve al modelo que el servidor sirve de verdad",
            state?.modelName == "qwen2.5:0.5b", "${state?.modelName}")
        check("tamaño real del peso, no el suelo inventado de 1850 MB",
            state != null && state.sizeMb in 300f..500f, "${state?.sizeMb} MB")
        check("el tamaño verificado se declara como peso del catálogo, no como RAM cargada",
            state?.sizeOrigin?.contains("peso declarado") == true, "${state?.sizeOrigin}")
        check("cuantización real leída de /api/tags",
            state?.quantType == "Q4_K_M", "${state?.quantType}")
        check("contexto real del modelo, no el 8192 decorativo del descriptor",
            state != null && state.contextLength > 0 && state.contextLength != descriptor.contextLength,
            "${state?.contextLength}")
        check("sin delays falsos de 'mapeo de tensores GGUF'", elapsed < 5000, "${elapsed}ms")
        check("activeModelName coherente con lo verificado",
            bridge.activeModelName == "qwen2.5:0.5b", bridge.activeModelName)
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
            provider = OpenAiCompatibleClient(apiKey = "clave-de-prueba"),
            configProvider = { OllamaConfig(hostUrl = "http://127.0.0.1:11434", modelName = "qwen2.5:0.5b") }
        )
        bridge.loadQwenModelAsync(
            ModelDescriptor(
                id = "qwen2.5:0.5b",
                name = "qwen2.5:0.5b",
                version = "",
                sizeBytes = 397_458_432L,
                sha256 = "",
                downloadUrl = ""
            )
        )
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
    if (failures == 0) println("RESULTADO QWEN BRIDGE: TODAS LAS PRUEBAS PASARON")
    else println("RESULTADO QWEN BRIDGE: $failures PRUEBA(S) FALLARON")
    if (failures != 0) kotlin.system.exitProcess(1)
}
