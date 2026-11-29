package verify

import com.example.clawcode.core.storage.InMemoryOllamaConfigStore
import com.example.clawcode.core.storage.InMemorySesionesChatStore
import com.example.clawcode.data.model.OllamaConfig
import com.example.clawcode.engine.ClawEngine
import com.example.clawcode.engine.OllamaChatMessage
import com.example.clawcode.engine.OllamaChatRequest
import com.example.clawcode.engine.SageClient
import com.example.clawcode.engine.aplanarTurnoParaSage
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Servidor falso con el contrato leído en sage_runtime/web/server.py:577 y provider_router.py:
// errores con HTTP 200, un solo mensaje por turno y caída silenciosa al proveedor por defecto.

private var failures = 0

private fun check(nombre: String, condicion: Boolean, detalle: String) {
    if (condicion) println("  PASS  $nombre -> $detalle")
    else { failures++; println("  FAIL  $nombre -> $detalle") }
}

private class SageFalso {
    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    var ultimoCuerpo = ""
    var turnos = 0
    var modoChat = "ok"
    var modoProveedores = "ok"

    fun start() {
        server.createContext("/api/chat") { ex: HttpExchange ->
            ultimoCuerpo = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            turnos++
            val (codigo, cuerpo) = when (modoChat) {
                "ok" -> 200 to """{"success":true,"content":"Hola desde SAGE","provider":"ollama","model":"qwen2.5:1.5b","latency_ms":123.4,"tokens_used":42}"""
                "error200" -> 200 to """{"success":false,"error":"All providers failed. Last error: boom"}"""
                "router" -> 200 to """{"error":"Provider router not available"}"""
                "desvio" -> 200 to """{"success":true,"content":"respondo yo","provider":"gemini","model":"gemini-2.0-flash","latency_ms":9.0,"tokens_used":3}"""
                "vacio" -> 200 to """{"success":true,"content":"","provider":"ollama","model":"x"}"""
                else -> 500 to "Internal Server Error"
            }
            responder(ex, codigo, cuerpo)
        }
        server.createContext("/api/providers") { ex: HttpExchange ->
            val cuerpo = if (modoProveedores == "ok") {
                """{"ollama":{"status":"healthy","model":"qwen2.5:1.5b"},"gemini":{"status":"healthy"}}"""
            } else {
                """{"error":"Provider router not available"}"""
            }
            responder(ex, 200, cuerpo)
        }
        server.start()
    }

    private fun responder(ex: HttpExchange, codigo: Int, cuerpo: String) {
        val bytes = cuerpo.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(codigo, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes); it.flush() }
    }

    fun url() = "http://127.0.0.1:${server.address.port}"

    fun stop() = server.stop(0)
}

private fun pedido(host: String, modelo: String = "auto", sistema: String = "", historial: List<OllamaChatMessage> = emptyList(), texto: String = "pregunta actual") =
    OllamaChatRequest(
        hostUrl = host,
        model = modelo,
        systemPrompt = sistema,
        history = historial,
        userText = texto,
        temperature = 0.7f,
        topP = 0.9f,
        stopTokens = emptyList(),
        maxTokens = 256
    )

private const val WEBHOOK = "https://api.openclaw.io/v1/whatsapp/webhook"

fun main() {
    val srv = SageFalso()
    srv.start()
    val cliente = SageClient(connectTimeoutSeconds = 2, readTimeoutSeconds = 5)
    try {
        println("=== SG: el cliente habla el contrato real de /api/chat ===")
        val trozos = mutableListOf<String>()
        val ok = runBlocking {
            cliente.chat(
                pedido(
                    srv.url(),
                    sistema = "Eres CLAW.",
                    historial = listOf(OllamaChatMessage("user", "hola previo"), OllamaChatMessage("assistant", "respuesta previa")),
                    texto = "di \"hola\"\n} y sigue"
                )
            ) { trozos.add(it) }
        }
        val reply = ok.getOrNull()
        check("SG-1 un turno correcto devuelve el contenido de SAGE", reply?.text == "Hola desde SAGE", reply?.text ?: "${ok.exceptionOrNull()?.message}")
        check("SG-2 el modelo informado es el que respondió de verdad (proveedor/modelo)", reply?.model == "ollama/qwen2.5:1.5b", reply?.model ?: "null")
        check("SG-2b el selector persistible es sólo el proveedor real", reply?.modelSelector == "ollama", reply?.modelSelector ?: "null")
        check("SG-3 onToken recibe el texto entero una sola vez (SAGE no hace stream)", trozos == listOf("Hola desde SAGE"), "$trozos")

        val cuerpo = runCatching { Json.parseToJsonElement(srv.ultimoCuerpo).jsonObject }.getOrNull()
        val mensaje = cuerpo?.get("message")?.jsonPrimitive?.content.orEmpty()
        check("SG-4 el payload es JSON válido aunque el texto traiga comillas y llaves", cuerpo != null, srv.ultimoCuerpo.take(80))
        check("SG-5 provider viaja con el valor del campo Modelo", cuerpo?.get("provider")?.jsonPrimitive?.content == "auto", "${cuerpo?.get("provider")}")
        check(
            "SG-6 sistema e historial viajan aplanados dentro del único mensaje",
            mensaje.contains("[Instrucciones]\nEres CLAW.") && mensaje.contains("Usuario: hola previo") &&
                mensaje.contains("Asistente: respuesta previa") && mensaje.endsWith("[Mensaje actual]\ndi \"hola\"\n} y sigue"),
            mensaje.replace("\n", "⏎").take(140)
        )
        check(
            "SG-7 sin sistema ni historial se envía el texto tal cual",
            aplanarTurnoParaSage(pedido(srv.url(), texto = "solo esto")) == "solo esto",
            aplanarTurnoParaSage(pedido(srv.url(), texto = "solo esto"))
        )

        srv.modoChat = "error200"
        val e200 = runBlocking { cliente.chat(pedido(srv.url())) }
        check(
            "SG-8 un error con HTTP 200 es failure con la causa de SAGE",
            e200.isFailure && e200.exceptionOrNull()?.message.orEmpty().let {
                it.contains("respondió con error") && it.contains("All providers failed")
            },
            e200.exceptionOrNull()?.message ?: "éxito inesperado"
        )

        srv.modoChat = "router"
        val sinRouter = runBlocking { cliente.chat(pedido(srv.url())) }
        check(
            "SG-9 sin router de proveedores es failure, no texto vacío",
            sinRouter.isFailure && sinRouter.exceptionOrNull()?.message.orEmpty().let {
                it.contains("respondió con error") && it.contains("Provider router not available")
            },
            sinRouter.exceptionOrNull()?.message ?: "éxito inesperado"
        )

        srv.modoChat = "http500"
        val e500 = runBlocking { cliente.chat(pedido(srv.url())) }
        check("SG-10 un HTTP 500 es failure con el código", e500.exceptionOrNull()?.message.orEmpty().contains("HTTP 500"), e500.exceptionOrNull()?.message ?: "éxito inesperado")

        srv.modoChat = "vacio"
        val vacio = runBlocking { cliente.chat(pedido(srv.url())) }
        check("SG-11 contenido vacío es failure, no una burbuja en blanco", vacio.isFailure, vacio.exceptionOrNull()?.message ?: "éxito inesperado")

        srv.modoChat = "desvio"
        val desvio = runBlocking { cliente.chat(pedido(srv.url(), modelo = "grok")) }.getOrNull()
        check(
            "SG-12 si SAGE cae a otro proveedor, el desvío queda declarado",
            desvio != null && desvio.stopReason.contains("'grok'") && desvio.stopReason.contains("'gemini'"),
            desvio?.stopReason ?: "null"
        )
        val sinDesvio = runBlocking { cliente.chat(pedido(srv.url(), modelo = "auto")) }.getOrNull()
        check("SG-13 con 'auto' no se declara desvío", sinDesvio?.stopReason == "sin informar el proveedor", sinDesvio?.stopReason ?: "null")

        println()
        println("=== SG: catálogo, huella y host caído ===")
        val catalogo = runBlocking { cliente.listCompletionModels(srv.url()) }
        check("SG-14 el catálogo son los proveedores sanos de SAGE", catalogo.getOrNull()?.map { it.name } == listOf("ollama", "gemini"), "${catalogo.getOrNull()?.map { it.name }}")
        srv.modoProveedores = "router"
        val catalogoError = runBlocking { cliente.listCompletionModels(srv.url()) }
        check("SG-15 un catálogo con clave error es failure", catalogoError.isFailure, catalogoError.exceptionOrNull()?.message ?: "éxito inesperado")
        srv.modoProveedores = "ok"
        check("SG-16 la huella de memoria se declara no disponible", runBlocking { cliente.loadedModelFootprint(srv.url(), "auto") }.isFailure, "failure")

        val puertoCerrado = ServerSocket(0).use { it.localPort }
        val caido = runBlocking { cliente.chat(pedido("http://127.0.0.1:$puertoCerrado")) }
        check("SG-17 un SAGE apagado es failure legible", caido.exceptionOrNull()?.message.orEmpty().contains("No se pudo alcanzar SAGE"), caido.exceptionOrNull()?.message ?: "éxito inesperado")

        println()
        println("=== SG: el MOTOR enruta a SAGE cuando la config lo pide ===")
        srv.modoChat = "ok"
        val store = InMemoryOllamaConfigStore()
        val engine = ClawEngine(configStore = store)
        check(
            "SG-18 'sage' es un proveedor válido y se persiste",
            OllamaConfig.esProveedorValido(OllamaConfig.PROVEEDOR_SAGE) &&
                engine.updateOllamaConfig(srv.url(), "auto", WEBHOOK, false, OllamaConfig.PROVEEDOR_SAGE, null) &&
                store.load()?.proveedor == "sage",
            "guardado=${store.load()?.proveedor}"
        )
        check("SG-19 el motor reporta SAGE como proveedor activo", engine.nombreProveedorActivo() == "sage", engine.nombreProveedorActivo())
        val turnosAntes = srv.turnos
        runBlocking { engine.sendChatMessage("hola SAGE", null, null, null) }
        val burbuja = engine.chatMessages.value.lastOrNull { it.sender == "JARVIS" }?.text.orEmpty()
        check("SG-20 el turno del chat llegó a /api/chat de SAGE", srv.turnos == turnosAntes + 1, "turnos=${srv.turnos - turnosAntes}")
        check("SG-21 la burbuja muestra lo que respondió SAGE", burbuja.contains("Hola desde SAGE"), burbuja.take(60))
        check(
            "SG-22 la consola atribuye la inferencia a SAGE, no a Ollama",
            engine.consoleLogs.value.any { it.message.contains("Inferencia REAL vía SAGE") } &&
                engine.consoleLogs.value.none { it.message.contains("Inferencia REAL vía Ollama") },
            engine.consoleLogs.value.lastOrNull { it.message.contains("Inferencia REAL") }?.message?.take(80) ?: "sin log"
        )

        runBlocking { engine.sendConsolePrompt("/diag run") }
        val diag = engine.consoleLogs.value.lastOrNull { it.message.startsWith("[DIAGNOSTIC SUITE RUNNER]") }?.message.orEmpty()
        check(
            "SG-23 /diag sondea SAGE con su propio catálogo, no /api/tags de Ollama",
            diag.contains("Runtime local: OK en ${srv.url()}") && diag.contains("ollama, gemini"),
            diag.lines().firstOrNull { it.contains("Runtime local") }?.trim() ?: "sin línea"
        )
        check("SG-24 'Probar conexión' cuenta los proveedores reales de SAGE", runBlocking { engine.sondaRuntime() }?.first == 2, "${runBlocking { engine.sondaRuntime() }}")
        check(
            "SG-25 la etiqueta visible de cada proveedor es la suya",
            OllamaConfig.PROVEEDORES.map { OllamaConfig.etiquetaProveedor(it) } == listOf("Ollama", "OpenAI-compatible", "SAGE") &&
                OllamaConfig.etiquetaProveedor("grok-local") == "grok-local",
            OllamaConfig.PROVEEDORES.joinToString { OllamaConfig.etiquetaProveedor(it) }
        )

        println()
        println("=== SG-26: la sesión guarda el proveedor real de SAGE y lo restaura ===")
        srv.modoChat = "desvio"
        val configSage = InMemoryOllamaConfigStore()
        val sesionesSage = InMemorySesionesChatStore()
        val engineSage = ClawEngine(configStore = configSage, sesionesStore = sesionesSage)
        engineSage.updateOllamaConfig(srv.url(), "grok", WEBHOOK, false, OllamaConfig.PROVEEDOR_SAGE, null)
        runBlocking { engineSage.sendChatMessage("turno con desvío de SAGE", null, null, null) }
        val sesionSage = sesionesSage.listar().first { it.id == engineSage.sesionActiva.value }
        check("SG-26a guarda 'gemini', no la etiqueta visible 'gemini/gemini-2.0-flash'",
            sesionSage.modelo == "gemini" && sesionSage.hostUrl == srv.url() && sesionSage.proveedor == "sage",
            "${sesionSage.modelo} | ${sesionSage.hostUrl} | ${sesionSage.proveedor}")
        val restaurado = ClawEngine(configStore = configSage, sesionesStore = sesionesSage)
        check("SG-26b al reiniciar restaura host, proveedor y selector de la sesión",
            restaurado.ollamaConfig.value.hostUrl == srv.url() &&
                restaurado.ollamaConfig.value.proveedor == OllamaConfig.PROVEEDOR_SAGE &&
                restaurado.ollamaConfig.value.modelName == "gemini",
            "${restaurado.ollamaConfig.value.hostUrl} | ${restaurado.ollamaConfig.value.proveedor} | ${restaurado.ollamaConfig.value.modelName}")
        srv.modoChat = "ok"
        runBlocking { restaurado.sendChatMessage("segundo turno restaurado", null, null, null) }
        val proveedorEnviado = runCatching { Json.parseToJsonElement(srv.ultimoCuerpo).jsonObject["provider"]?.jsonPrimitive?.content }.getOrNull()
        check("SG-26c el siguiente turno usa el proveedor restaurado", proveedorEnviado == "gemini", "provider=$proveedorEnviado")
    } finally {
        srv.stop()
    }

    println()
    println(if (failures == 0) "RESULTADO SAGE: 0 FAIL" else "RESULTADO SAGE: $failures FAIL")
    if (failures > 0) kotlin.system.exitProcess(1)
}
