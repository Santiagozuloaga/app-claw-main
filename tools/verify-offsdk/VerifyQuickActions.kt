package verify

import android.content.Context
import com.example.clawcode.core.storage.InMemoryOllamaConfigStore
import com.example.clawcode.core.storage.InMemorySesionesChatStore
import com.example.clawcode.data.model.OllamaConfig
import com.example.clawcode.data.model.TaskStatus
import com.example.clawcode.engine.ClawEngine
import com.example.clawcode.engine.OllamaChatReply
import com.example.clawcode.engine.OllamaChatRequest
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private var failures = 0

private fun check(name: String, condition: Boolean, detail: String) {
    if (condition) println("  PASS  $name -> $detail")
    else { failures++; println("  FAIL  $name -> $detail") }
}

/** Frases que las quick actions fabricaban antes y que ya no pueden aparecer. */
private val FABRICATED = listOf(
    "Todos los subsistemas",
    "operan de forma óptima",
    "0 advertencias críticas",
    "Almacén de Vectores Local activo",
    "Analizando AST",
    "Arquitectura MVVM con Coroutines y StateFlow verificada",
    "Memoria sincronizada correctamente",
    "Resumen completado con éxito"
)

private val json = Json { ignoreUnknownKeys = true }
private const val WEBHOOK_QA = "https://api.openclaw.io/v1/whatsapp/webhook"

private class PromptCapturingOllama(private val reply: String = "RESUMEN-REAL-DEL-MODELO") {
    val prompts = CopyOnWriteArrayList<String>()

    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/chat") { exchange ->
            val body = exchange.requestBody.readBytes().decodeToString()
            val messages = json.parseToJsonElement(body).jsonObject["messages"]?.jsonArray.orEmpty()
            prompts += messages.lastOrNull()?.jsonObject
                ?.get("content")?.jsonPrimitive?.content.orEmpty()
            respond(exchange, """{"model":"qwen2.5:0.5b","message":{"role":"assistant","content":"$reply"},"done":true,"done_reason":"stop","prompt_eval_count":40,"eval_count":6,"eval_duration":300000000}""")
        }
        createContext("/api/tags") { exchange ->
            respond(exchange, """{"models":[{"name":"qwen2.5:0.5b","size":397458432,"details":{"quantization_level":"Q4_K_M","context_length":32768}}]}""")
        }
        start()
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    fun stop() = server.stop(0)

    private fun respond(exchange: HttpExchange, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}

private class ProviderControl(
    private val gateFirst: CountDownLatch? = null,
    private val onFirst: ((OllamaChatRequest) -> Unit)? = null
) : ProveedorInferencia {
    override val nombre: String = "control"
    val requests = CopyOnWriteArrayList<OllamaChatRequest>()
    val firstStarted = CountDownLatch(1)
    val footprintCalls = AtomicInteger()
    private val active = AtomicInteger()
    val maxActive = AtomicInteger()

    override suspend fun chat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): Result<OllamaChatReply> {
        val current = active.incrementAndGet()
        maxActive.accumulateAndGet(current, ::maxOf)
        requests += request
        return try {
            if (requests.size == 1) {
                onFirst?.invoke(request)
                firstStarted.countDown()
                gateFirst?.await(5, TimeUnit.SECONDS)
            }
            val text = "RESPUESTA-CONTROL-${requests.size}"
            onToken?.invoke(text)
            Result.success(
                OllamaChatReply(
                    text = text,
                    model = "modelo-viejo-servido",
                    thinking = "",
                    promptTokens = 12,
                    completionTokens = 7,
                    tokensPerSecond = 11f,
                    latencyMs = 3L,
                    stopReason = "stop",
                    modelSelector = "modelo-viejo-servido"
                )
            )
        } finally {
            active.decrementAndGet()
        }
    }

    override suspend fun listCompletionModels(hostUrl: String): Result<List<OllamaModelInfo>> =
        Result.success(listOf(OllamaModelInfo("modelo-viejo-servido", 1_000L, false)))

    override suspend fun loadedModelFootprint(
        hostUrl: String,
        model: String
    ): Result<OllamaModelFootprint> {
        footprintCalls.incrementAndGet()
        return Result.success(OllamaModelFootprint(model, 1f, 0f, 4096, "Q4_K_M"))
    }
}

private data class CambioRuntime(
    val nombre: String,
    val host: String,
    val modelo: String,
    val proveedor: String,
    val clave: String,
    val aplicar: (ClawEngine) -> Unit
)

private fun lastJarvis(engine: ClawEngine) =
    engine.chatMessages.value.lastOrNull { it.sender == "JARVIS" }?.text.orEmpty()

private fun logsMatching(engine: ClawEngine, needle: String) =
    engine.consoleLogs.value.count { it.message.contains(needle) }

fun main() {
    println("=== QA-1: las quick actions publican lo que dice el modelo, no una plantilla ===")
    val fake = PromptCapturingOllama()
    val engine = ClawEngine()
    engine.updateOllamaConfig(fake.baseUrl, "qwen2.5:0.5b", "https://api.openclaw.io/v1/whatsapp/webhook", false)

    // Datos reales que el prompt debe arrastrar.
    engine.injectSimulatedLog("PRUEBA_MARCADOR", "linea-unica-ZQX-4417 para auditar el prompt")
    engine.addMemory("clave-ZQX", "Session", "valor-secreto-ZQX-9931")
    val realTokens = engine.memories.value.sumOf { it.tokenCount }

    runBlocking {
        engine.executeQuickActionSummarizeLogs()
        engine.executeQuickActionCheckMemory()
        engine.executeQuickActionAnalyzeCode()
    }

    check("las tres acciones preguntaron al modelo", fake.prompts.size == 3, "prompts=${fake.prompts.size}")

    val logsPrompt = fake.prompts.getOrElse(0) { "" }
    val memPrompt = fake.prompts.getOrElse(1) { "" }
    val codePrompt = fake.prompts.getOrElse(2) { "" }

    check("el resumen recibe los registros REALES de la consola",
        logsPrompt.contains("linea-unica-ZQX-4417"), "prompt len=${logsPrompt.length}")
    check("la memoria recibe las entradas REALES",
        memPrompt.contains("clave-ZQX") && memPrompt.contains("valor-secreto-ZQX-9931"), "incluida")
    check("la memoria usa el recuento de tokens estimado, no el 14250 de fábrica",
        memPrompt.contains("Tokens estimados (≈ caracteres ÷ 4, no tokens medidos): $realTokens") &&
                !memPrompt.contains("14250"), "tokens=$realTokens")
    check("el análisis recibe el runtime real y prohíbe inventar una auditoría",
        codePrompt.contains(fake.baseUrl) && codePrompt.contains("no se ha ejecutado ningún análisis estático"),
        "host+advertencia presentes")

    val chatTexts = engine.chatMessages.value.filter { it.sender == "JARVIS" }.map { it.text }
    check("el chat muestra la respuesta del modelo", chatTexts.count { it == "RESUMEN-REAL-DEL-MODELO" } == 3,
        "coincidencias=${chatTexts.count { it == "RESUMEN-REAL-DEL-MODELO" }}")
    check("ningún texto fabricado vuelve al chat",
        chatTexts.none { text -> FABRICATED.any { text.contains(it) } }, "limpio")
    check("queda registrada la inferencia real de cada acción",
        logsMatching(engine, "Acción rápida") == 3 &&
                logsMatching(engine, "[MODEL_RESPONSE_GENERATED] Acción rápida") == 3,
        "logs=${logsMatching(engine, "[MODEL_RESPONSE_GENERATED] Acción rápida")}")

    val tasks = engine.tasks.value.filter { it.id.startsWith("task-quick-") }
    check("las tres tareas se crean y quedan completadas", tasks.size == 3 &&
            tasks.all { it.status == TaskStatus.COMPLETED && it.progress == 1.0f },
        "tasks=${tasks.size} status=${tasks.map { it.status }.distinct()}")
    check("los logs de tarea ya no dicen 'completado con éxito' sin prueba",
        tasks.none { task -> FABRICATED.any { task.logs.joinToString().contains(it) } }, "limpio")
    check("la telemetría refleja la medición del servidor",
        engine.hardwareTelemetry.value.tokensPerSecond == 20.0f,
        "tps=${engine.hardwareTelemetry.value.tokensPerSecond} (6 tok / 0.3 s)")

    fake.stop()

    println()
    println("=== QA-2: runtime caído -> datos medidos, sin diagnóstico inventado ===")
    val dead = ClawEngine()
    dead.updateOllamaConfig("http://127.0.0.1:11499", "qwen2.5:0.5b", "https://api.openclaw.io/v1/whatsapp/webhook", false)
    dead.injectSimulatedLog("PRUEBA_MARCADOR", "registro-caido-ZQX-1")
    runBlocking {
        dead.executeQuickActionSummarizeLogs()
        dead.executeQuickActionCheckMemory()
    }
    val deadTexts = dead.chatMessages.value.filter { it.sender == "JARVIS" }.map { it.text }
    println("    ---- muestra ----")
    println("    ${deadTexts.lastOrNull()?.take(180)?.replace("\n", " | ")}")
    check("avisa de que el runtime no respondió",
        deadTexts.count { it.contains("[Runtime local sin respuesta]") } == 2, "avisos=${deadTexts.count { it.contains("[Runtime local sin respuesta]") }}")
    check("sigue publicando el recuento verificable",
        deadTexts.any { it.contains("Registros reales en consola:") } &&
                deadTexts.any { it.contains("Memorias almacenadas:") }, "datos medidos presentes")
    check("no fabrica ningún diagnóstico",
        deadTexts.none { text -> FABRICATED.any { text.contains(it) } }, "limpio")
    check("no añade la pista del emulador cuando el host no es 10.0.2.2",
        deadTexts.none { it.contains("sólo es alcanzable desde el emulador") },
        "host=127.0.0.1:11499, pista ausente")
    val deadTasks = dead.tasks.value.filter { it.id.startsWith("task-quick-") }
    check("las tareas quedan en ERROR y sin progreso",
        deadTasks.all { it.status == TaskStatus.ERROR && it.progress == 0.0f },
        "status=${deadTasks.map { it.status }.distinct()} progress=${deadTasks.map { it.progress }.distinct()}")
    check("el runtime pasa a no conectado", !dead.ollamaConfig.value.isConnected,
        "isConnected=${dead.ollamaConfig.value.isConnected}")
    check("se registra la caída en consola",
        logsMatching(dead, "[MODEL_INFERENCE_FALLBACK] Acción rápida") == 2,
        "logs=${logsMatching(dead, "[MODEL_INFERENCE_FALLBACK] Acción rápida")}")

    println()
    println("=== QA-3: extremo a extremo contra Ollama real ===")
    val liveModel = runBlocking { primerModeloLocal() }
    if (liveModel == null) {
        omitirLive("QA-3", "sin Ollama real en 127.0.0.1:11434")
    } else runBlocking {
        val live = ClawEngine()
        live.updateOllamaConfig("http://127.0.0.1:11434", liveModel,
            "https://api.openclaw.io/v1/whatsapp/webhook", false)
        live.injectSimulatedLog("VERIFY", "entrada de prueba ZQX-LIVE-77")
        live.executeQuickActionSummarizeLogs()
        val reply = lastJarvis(live)
        println("    respuesta del modelo: ${reply.take(220)}")
        check("el modelo real genera el resumen", reply.isNotBlank() &&
                reply != "RESUMEN-REAL-DEL-MODELO", "len=${reply.length}")
        check("no es una de las plantillas fabricadas",
            FABRICATED.none { reply.contains(it) }, "limpio")
        val tps = live.hardwareTelemetry.value.tokensPerSecond
        check("t/s medidos en el modelo real", tps > 0f, "tps=$tps")
        check("inferencia real registrada",
            logsMatching(live, "[MODEL_RESPONSE_GENERATED] Acción rápida 'Resumir registros'") == 1, "ok")
    }

    println()
    println("=== QA-4: dos acciones rápidas concurrentes se serializan ===")
    runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CountDownLatch(1)
        val provider = ProviderControl(gateFirst = release)
        val engine = ClawEngine(
            ollamaClient = provider,
            configStore = InMemoryOllamaConfigStore(),
            sesionesStore = InMemorySesionesChatStore()
        )
        engine.updateOllamaConfig("http://runtime-control.invalid:11434", "modelo-control", WEBHOOK_QA, false)
        try {
            val first = scope.async { engine.executeQuickActionSummarizeLogs() }
            check("QA-4a la primera acción entra en inferencia", provider.firstStarted.await(5, TimeUnit.SECONDS), "peticiones=${provider.requests.size}")
            val sesionAntes = engine.sesionActiva.value
            val second = scope.async(start = CoroutineStart.UNDISPATCHED) { engine.executeQuickActionCheckMemory() }
            check("QA-4b la segunda acción llega al mutex sin solapar proveedor ni burbuja",
                provider.requests.size == 1 && provider.maxActive.get() == 1,
                "peticiones=${provider.requests.size} máximo_activo=${provider.maxActive.get()}")
            check("QA-4c cambiar de sesión durante la acción se rechaza", !engine.nuevaSesion() && engine.sesionActiva.value == sesionAntes, "activa=${engine.sesionActiva.value}")
            release.countDown()
            withTimeout(5_000L) { first.await(); second.await() }
            check("QA-4d ambas acciones terminan y publican sus tareas", provider.requests.size == 2 &&
                provider.maxActive.get() == 1 &&
                engine.tasks.value.filter { it.id.startsWith("task-quick-") }.size >= 2 &&
                engine.tasks.value.filter { it.id.startsWith("task-quick-") }.all { it.status == TaskStatus.COMPLETED },
                "peticiones=${provider.requests.size} máximo_activo=${provider.maxActive.get()} tareas=${engine.tasks.value.count { it.id.startsWith("task-quick-") }}")
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    println()
    println("=== QA-5: chat y acción rápida comparten una cola, no dos escrituras ===")
    runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CountDownLatch(1)
        val provider = ProviderControl(gateFirst = release)
        val engine = ClawEngine(ollamaClient = provider, configStore = InMemoryOllamaConfigStore())
        engine.updateOllamaConfig("http://runtime-control.invalid:11434", "modelo-control", WEBHOOK_QA, false)
        val antes = engine.chatMessages.value.size
        try {
            val chat = scope.async { engine.sendChatMessage("turno de chat QA-5", null, null, null) }
            check("QA-5a el chat entra primero en inferencia", provider.firstStarted.await(5, TimeUnit.SECONDS), "peticiones=${provider.requests.size}")
            val quick = scope.async(start = CoroutineStart.UNDISPATCHED) { engine.executeQuickActionSummarizeLogs() }
            check("QA-5b la acción llega al mutex y espera al chat",
                provider.requests.size == 1 && provider.maxActive.get() == 1,
                "peticiones=${provider.requests.size} máximo_activo=${provider.maxActive.get()}")
            release.countDown()
            withTimeout(5_000L) { chat.await(); quick.await() }
            val nuevos = engine.chatMessages.value.drop(antes)
            check("QA-5c los turnos quedan ordenados y sin burbujas entrelazadas",
                nuevos.map { it.sender } == listOf("USER", "JARVIS", "JARVIS") &&
                    nuevos[1].text == "RESPUESTA-CONTROL-1" && nuevos[2].text == "RESPUESTA-CONTROL-2",
                nuevos.joinToString(" | ") { "${it.sender}:${it.text}" })
            check("QA-5d el historial del chat no contiene la acción que aún esperaba",
                provider.requests.first().history.none { it.content.contains("Resume en pocas líneas") },
                "historial=${provider.requests.first().history.size}")
            check("QA-5e el proveedor nunca tuvo dos llamadas activas", provider.maxActive.get() == 1,
                "máximo_activo=${provider.maxActive.get()}")
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    println()
    println("=== QA-7: una tarea espera la cola antes de pasar a RUNNING ===")
    runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CountDownLatch(1)
        val provider = ProviderControl(gateFirst = release)
        val engine = ClawEngine(ollamaClient = provider, configStore = InMemoryOllamaConfigStore())
        engine.updateOllamaConfig("http://runtime-control.invalid:11434", "modelo-control", WEBHOOK_QA, false)
        engine.addTask("Tarea QA-7", "debe esperar al chat", "JARVIS", com.example.clawcode.data.model.Priority.MEDIUM)
        val taskId = engine.tasks.value.first { it.title == "Tarea QA-7" }.id
        try {
            val chat = scope.async { engine.sendChatMessage("ocupo la cola QA-7", null, null, null) }
            check("QA-7a el chat entra primero en inferencia", provider.firstStarted.await(5, TimeUnit.SECONDS), "peticiones=${provider.requests.size}")
            val tarea = scope.async(start = CoroutineStart.UNDISPATCHED) { engine.runTask(taskId, null) }
            check("QA-7b la tarea aún no cambia de estado ni solapa el proveedor",
                provider.requests.size == 1 && provider.maxActive.get() == 1 &&
                    engine.tasks.value.first { it.id == taskId }.status == TaskStatus.PENDING,
                "peticiones=${provider.requests.size} estado=${engine.tasks.value.first { it.id == taskId }.status}")
            release.countDown()
            withTimeout(5_000L) { chat.await(); tarea.await() }
            val final = engine.tasks.value.first { it.id == taskId }
            check("QA-7c la tarea termina después del chat y con su resultado real",
                provider.requests.size == 2 && provider.maxActive.get() == 1 && final.status == TaskStatus.ERROR,
                "peticiones=${provider.requests.size} máximo_activo=${provider.maxActive.get()} estado=${final.status}")
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    println()
    println("=== QA-8: compactar memoria comparte la misma cola de inferencia ===")
    runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CountDownLatch(1)
        val provider = ProviderControl(gateFirst = release)
        val engine = ClawEngine(ollamaClient = provider, configStore = InMemoryOllamaConfigStore())
        engine.updateOllamaConfig("http://runtime-control.invalid:11434", "modelo-control", WEBHOOK_QA, false)
        engine.addMemory("nota-1", "Session", "contenido largo uno ".repeat(40))
        engine.addMemory("nota-2", "Session", "contenido largo dos ".repeat(40))
        try {
            val chat = scope.async { engine.sendChatMessage("ocupo la cola QA-8", null, null, null) }
            check("QA-8a el chat entra primero en inferencia", provider.firstStarted.await(5, TimeUnit.SECONDS), "peticiones=${provider.requests.size}")
            val compactacion = scope.async(start = CoroutineStart.UNDISPATCHED) { engine.compactMemory() }
            check("QA-8b compactar espera sin activar su indicador ni solapar el proveedor",
                provider.requests.size == 1 && provider.maxActive.get() == 1 && !engine.isCompacting.value,
                "peticiones=${provider.requests.size} compactando=${engine.isCompacting.value}")
            release.countDown()
            withTimeout(5_000L) { chat.await(); compactacion.await() }
            check("QA-8c la compactación ocurre después y deja una entrada realmente resumida",
                provider.requests.size == 2 && provider.maxActive.get() == 1 &&
                    engine.memories.value.count { it.isCompacted } == 1 && !engine.isCompacting.value,
                "peticiones=${provider.requests.size} compactadas=${engine.memories.value.count { it.isCompacted }}")
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    println()
    println("=== QA-9: /bridge test también espera la cola de inferencia ===")
    runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CountDownLatch(1)
        val provider = ProviderControl(gateFirst = release)
        val engine = ClawEngine(ollamaClient = provider, configStore = InMemoryOllamaConfigStore())
        engine.updateOllamaConfig("http://runtime-control.invalid:11434", "modelo-control", WEBHOOK_QA, false)
        try {
            val chat = scope.async { engine.sendChatMessage("ocupo la cola QA-9", null, null, null) }
            check("QA-9a el chat entra primero en inferencia", provider.firstStarted.await(5, TimeUnit.SECONDS), "peticiones=${provider.requests.size}")
            val puente = scope.async(start = CoroutineStart.UNDISPATCHED) { engine.sendConsolePrompt("/bridge test", null) }
            check("QA-9b el sondeo del puente llega al mutex y no solapa el chat",
                provider.requests.size == 1 && provider.maxActive.get() == 1 &&
                    engine.consoleLogs.value.none { it.message.startsWith("[PRUEBA DEL PUENTE OPENCLAW]") },
                "peticiones=${provider.requests.size} máximo_activo=${provider.maxActive.get()}")
            release.countDown()
            withTimeout(5_000L) { chat.await(); puente.await() }
            check("QA-9c el puente responde después y conserva una sola llamada activa",
                provider.requests.size == 2 && provider.maxActive.get() == 1 &&
                    engine.consoleLogs.value.any { it.message.startsWith("[PRUEBA DEL PUENTE OPENCLAW]") },
                "peticiones=${provider.requests.size} máximo_activo=${provider.maxActive.get()}")
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    println()
    println("=== QA-6: cambiar el runtime en vuelo no reescribe el resultado viejo sobre el nuevo ===")
    runBlocking {
        val hostViejo = "http://runtime-viejo.invalid:11434"
        val hostNuevo = "http://runtime-nuevo.invalid:11434"
        val casos = listOf(
            CambioRuntime("host", hostNuevo, "modelo-viejo", OllamaConfig.PROVEEDOR_OLLAMA, "") {
                it.updateOllamaConfig(hostNuevo, "modelo-viejo", WEBHOOK_QA, false, null, null)
            },
            CambioRuntime("modelo", hostViejo, "modelo-nuevo", OllamaConfig.PROVEEDOR_OLLAMA, "clave-vieja") {
                it.updateOllamaConfig(hostViejo, "modelo-nuevo", WEBHOOK_QA, false, null, null)
            },
            CambioRuntime("proveedor", hostViejo, "modelo-viejo", OllamaConfig.PROVEEDOR_SAGE, "") {
                it.updateOllamaConfig(hostViejo, "modelo-viejo", WEBHOOK_QA, false, OllamaConfig.PROVEEDOR_SAGE, null)
            },
            CambioRuntime("API key", hostViejo, "modelo-viejo", OllamaConfig.PROVEEDOR_OLLAMA, "clave-nueva-ficticia") {
                it.updateOllamaConfig(hostViejo, "modelo-viejo", WEBHOOK_QA, false, null, "clave-nueva-ficticia")
            }
        )
        casos.forEach { caso ->
            lateinit var engine: ClawEngine
            val provider = ProviderControl(onFirst = { caso.aplicar(engine) })
            val store = InMemorySesionesChatStore()
            engine = ClawEngine(
                ollamaClient = provider,
                configStore = InMemoryOllamaConfigStore(),
                sesionesStore = store
            )
            engine.updateOllamaConfig(hostViejo, "modelo-viejo", WEBHOOK_QA, false, OllamaConfig.PROVEEDOR_OLLAMA, "clave-vieja")
            val sesionId = engine.sesionActiva.value!!
            engine.sendChatMessage("cambio de ${caso.nombre}", null, null, null)
            val config = engine.ollamaConfig.value
            val log = engine.consoleLogs.value.lastOrNull { it.message.contains("[MODEL_RESPONSE_GENERATED]") }?.message.orEmpty()
            val sesion = store.listar().first { it.id == sesionId }
            check("QA-6 ${caso.nombre}: la configuración nueva sigue intacta",
                config.hostUrl == caso.host && config.modelName == caso.modelo &&
                    config.proveedor == caso.proveedor && config.apiKey == caso.clave && !config.isConnected,
                "host=${config.hostUrl} modelo=${config.modelName} proveedor=${config.proveedor} conectada=${config.isConnected}")
            check("QA-6 ${caso.nombre}: la respuesta y el log pertenecen al runtime capturado",
                lastJarvis(engine) == "RESPUESTA-CONTROL-1" && log.contains(hostViejo) &&
                    log.contains("modelo-viejo-servido") && log.contains("vía Ollama"),
                log.take(150))
            check("QA-6 ${caso.nombre}: la sesión guarda el selector y el host del turno servido",
                sesion.modelo == "modelo-viejo-servido" && sesion.hostUrl == hostViejo &&
                    sesion.proveedor == OllamaConfig.PROVEEDOR_OLLAMA,
                "modelo=${sesion.modelo} host=${sesion.hostUrl} proveedor=${sesion.proveedor}")
            check("QA-6 ${caso.nombre}: la telemetría vieja no contamina la nueva",
                engine.hardwareTelemetry.value.tokensPerSecond == 0f &&
                    engine.hardwareTelemetry.value.totalContextTokens == 0 && provider.footprintCalls.get() == 0,
                "tps=${engine.hardwareTelemetry.value.tokensPerSecond} contexto=${engine.hardwareTelemetry.value.totalContextTokens} huellas=${provider.footprintCalls.get()}")
        }
    }

    println()
    if (failures == 0) println("RESULTADO QUICK ACTIONS: TODAS LAS PRUEBAS PASARON")
    else println("RESULTADO QUICK ACTIONS: $failures PRUEBA(S) FALLARON")
    if (failures != 0) kotlin.system.exitProcess(1)
}
