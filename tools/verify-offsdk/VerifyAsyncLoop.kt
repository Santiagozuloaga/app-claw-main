package verify

import android.content.Context
import com.example.clawcode.core.storage.InMemoryOllamaConfigStore
import com.example.clawcode.data.model.Priority
import com.example.clawcode.data.model.TaskStatus
import com.example.clawcode.engine.ClawEngine
import com.example.clawcode.engine.MobileActionEngine
import com.example.clawcode.engine.OllamaChatReply
import com.example.clawcode.engine.OllamaChatRequest
import com.example.clawcode.engine.OllamaModelFootprint
import com.example.clawcode.engine.OllamaModelInfo
import com.example.clawcode.engine.ProveedorInferencia
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * El bucle asíncrono del agente publicaba "[LOCAL_NPU_AGENT] ... (Sin Ollama / 100% On-Device)" y
 * hacía avanzar el progreso con dos delay() que no correspondían a ningún trabajo. Aquí se comprueba
 * que el modelo local participa de verdad, que cada salto de progreso sigue a un paso real y que, si
 * el runtime no responde, la acción del sistema operativo NO se pierde.
 */

private var failures = 0

private fun check(name: String, condition: Boolean, detail: String) {
    if (condition) println("  PASS  $name -> $detail")
    else { failures++; println("  FAIL  $name -> $detail") }
}

private const val WEBHOOK = "https://api.openclaw.io/v1/whatsapp/webhook"
private const val MODEL = "modelodepega:1"

private class AgentOllama(
    val sleepMs: Long,
    private val responseGate: CountDownLatch? = null
) {
    val prompts = Collections.synchronizedList(mutableListOf<String>())
    val firstChatAt = AtomicLong(0L)
    val chatStarted = CountDownLatch(1)

    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/chat") { exchange ->
            val body = exchange.requestBody.readBytes().decodeToString()
            if (firstChatAt.get() == 0L) firstChatAt.set(System.nanoTime())
            prompts.add(body)
            chatStarted.countDown()
            responseGate?.await()
            Thread.sleep(sleepMs)
            respond(exchange, 200, CHAT_REPLY)
        }
        createContext("/api/tags") { exchange -> respond(exchange, 200, TAGS_REPLY) }
        createContext("/api/ps") { exchange -> respond(exchange, 200, """{"models":[]}""") }
        start()
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"
    fun stop() = server.stop(0)

    private fun respond(exchange: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private companion object {
        const val CHAT_REPLY = """{"model":"modelodepega:1","message":{"role":"assistant","content":"Se abrio la linterna. Nada pendiente."},"done":true,"done_reason":"stop","prompt_eval_count":44,"prompt_eval_duration":100000000,"eval_count":9,"eval_duration":450000000}"""
        const val TAGS_REPLY = """{"models":[{"name":"modelodepega:1","size":1200000000,"details":{"quantization_level":"Q4_K_M"},"capabilities":["completion"]}]}"""
    }
}

private fun engineFor(host: String): ClawEngine {
    val engine = ClawEngine(configStore = InMemoryOllamaConfigStore())
    engine.updateOllamaConfig(host, MODEL, WEBHOOK, false)
    return engine
}

private class ProveedorEnProceso(private val fallar: Boolean = false) : ProveedorInferencia {
    val prompts = Collections.synchronizedList(mutableListOf<String>())
    override val nombre: String = "proveedor-de-prueba"

    override suspend fun chat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): Result<OllamaChatReply> {
        prompts.add(request.userText)
        if (fallar) return Result.failure(IllegalStateException("runtime de prueba caído"))
        return Result.success(
            OllamaChatReply(
                text = "Análisis del modelo: la acción del sistema falló.",
                model = request.model,
                thinking = "",
                promptTokens = request.userText.length / 4,
                completionTokens = 8,
                tokensPerSecond = 10f,
                latencyMs = 1L,
                stopReason = "stop"
            )
        )
    }

    override suspend fun listCompletionModels(hostUrl: String): Result<List<OllamaModelInfo>> =
        Result.success(emptyList())

    override suspend fun loadedModelFootprint(hostUrl: String, model: String): Result<OllamaModelFootprint> =
        Result.failure(UnsupportedOperationException("sin huella"))
}

private fun engineConProveedor(proveedor: ProveedorInferencia): ClawEngine =
    ClawEngine(
        ollamaClient = proveedor,
        configStore = InMemoryOllamaConfigStore()
    ).apply {
        updateOllamaConfig("http://127.0.0.1:11434", MODEL, WEBHOOK, false)
    }

fun main() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    println("=== AL-1: el modelo local participa realmente en el bucle asíncrono ===")
    val releaseResponse = CountDownLatch(1)
    val fake = AgentOllama(0, releaseResponse)
    val engine = engineFor(fake.baseUrl)
    var halfProgressAt = 0L
    scope.launch {
        engine.tasks.collect { tasks ->
            val t = tasks.firstOrNull()
            if (t != null && t.progress == 0.5f && halfProgressAt == 0L) halfProgressAt = System.nanoTime()
        }
    }
    delay(200)
    val turno = scope.async {
        engine.runAsyncAgentTaskLoop("EXECUTA:linterna", MobileActionEngine(Context()))
    }
    val runtimeRecibido = fake.chatStarted.await(10, TimeUnit.SECONDS)
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (halfProgressAt == 0L && System.nanoTime() < deadline) delay(10)
    val tareaEsperando = engine.tasks.value.firstOrNull()?.let {
        it.status == TaskStatus.RUNNING && it.progress == 0.5f
    } == true
    releaseResponse.countDown()
    turno.await()
    delay(200)

    check("el bucle preguntó al modelo (1 petición real)", fake.prompts.size == 1,
        "peticiones=${fake.prompts.size}")
    val sentPrompt = fake.prompts.firstOrNull().orEmpty()
    check("el prompt lleva la intención real detectada por el motor de acciones",
        sentPrompt.contains("flashlight") || sentPrompt.contains("linterna"),
        sentPrompt.take(180))
    check("el prompt lleva el resultado medido del sistema, no un texto fijo",
        sentPrompt.contains("Resultado devuelto por el sistema"), sentPrompt.take(120))
    check("la tarea guarda la respuesta del modelo",
        engine.tasks.value.first().logs.any { it.contains("Se abrio la linterna") },
        engine.tasks.value.first().logs.last().take(120))
    check("el progreso de 0.5 ocurre ANTES de consultar el modelo",
        halfProgressAt != 0L && fake.firstChatAt.get() != 0L && halfProgressAt < fake.firstChatAt.get(),
        "mitad=<${halfProgressAt}> chat=<${fake.firstChatAt.get()}>")
    check("el bucle espera la respuesta del runtime y no completa antes",
        runtimeRecibido && tareaEsperando,
        "runtimeRecibido=$runtimeRecibido tareaEnEspera=$tareaEsperando")
    check("la tarea termina COMPLETED con progreso 1.0",
        engine.tasks.value.first().status == TaskStatus.COMPLETED && engine.tasks.value.first().progress == 1.0f,
        "estado=${engine.tasks.value.first().status} progreso=${engine.tasks.value.first().progress}")

    println()
    println("=== AL-2: desaparece la mentira de '100% On-Device / NPU' ===")
    val allText = (engine.tasks.value.first().description + engine.tasks.value.first().logs.joinToString(" ") +
            engine.consoleLogs.value.joinToString(" ") { it.message })
    check("la descripción de la tarea nombra el runtime real",
        engine.tasks.value.first().description.contains(fake.baseUrl) &&
                engine.tasks.value.first().description.contains(MODEL),
        engine.tasks.value.first().description)
    check("ningún registro jura 'Sin Ollama / 100% On-Device'",
        !allText.contains("100% On-Device"), allText.take(90))
    check("ningún registro jura un NPU/LiteRT que la app no usa",
        !allText.contains("LOCAL_NPU_AGENT") && !allText.contains("LiteRT-LM"),
        allText.take(90))
    check("el consola registra la inferencia real con métricas",
        engine.consoleLogs.value.any { it.message.contains("ASYNC_AGENT_TURN") && it.message.contains(fake.baseUrl) },
        engine.consoleLogs.value.last { it.message.contains("ASYNC") }.message.take(150))
    check("el turno del bucle se etiqueta como lo que es, no como acción rápida",
        engine.consoleLogs.value.any { it.message.contains("[MODEL_RESPONSE_GENERATED] Bucle asíncrono") } &&
                engine.consoleLogs.value.none { it.message.contains("Acción rápida 'Bucle") },
        engine.consoleLogs.value.last { it.message.contains("MODEL_RESPONSE_GENERATED") }.message.take(120))
    check("se conserva el efecto colateral útil (memoria escrita)",
        engine.memories.value.any { it.key == "jarvis_async_last_run" },
        "memorias=${engine.memories.value.size}")

    println()
    println("=== AL-3: runtime caído -> la acción del SO NO se pierde y no se inventa el análisis ===")
    val dead = engineFor("http://127.0.0.1:11499")
    runBlocking { dead.runAsyncAgentTaskLoop("EXECUTA:linterna", MobileActionEngine(Context())) }
    val deadTask = dead.tasks.value.first()
    check("la tarea sigue completándose", deadTask.status == TaskStatus.COMPLETED, "estado=${deadTask.status}")
    check("la acción del dispositivo se ejecutó igual",
        deadTask.logs.any { it.contains("MOBILE_ACTION_EXECUTED") },
        deadTask.logs.joinToString(" ").take(150))
    check("queda explícito que el modelo no aportó nada",
        deadTask.logs.any { it.contains("ASYNC_NO_MODEL") }, deadTask.logs.last().take(150))
    check("no aparece la frase inventada 'Memoria sintetizada'",
        !deadTask.logs.joinToString(" ").contains("Memoria sintetizada"),
        deadTask.logs.joinToString(" ").take(150))
    check("la reserva describe la acción real en lugar de un veredicto de IA",
        deadTask.logs.any { it.contains("Ningún modelo revisó la tarea") },
        deadTask.logs.last().take(170))
    check("el fallo se registra en consola como tal",
        dead.consoleLogs.value.any { it.message.contains("ASYNC_AGENT_ACTION_ONLY") },
        dead.consoleLogs.value.last { it.message.contains("ASYNC") }.message.take(160))

    println()
    println("=== AL-4: el bucle usa el mismo costurón de espera que el chat ===")
    val fake2 = AgentOllama(900)
    val engine2 = engineFor(fake2.baseUrl)
    val sawWaiting = Collections.synchronizedList(mutableListOf<String?>())
    val sampling = java.util.concurrent.atomic.AtomicBoolean(true)
    val cleared = java.util.concurrent.atomic.AtomicBoolean(false)
    val sampler = scope.launch {
        val until = System.currentTimeMillis() + 15_000L
        while (sampling.get() && System.currentTimeMillis() < until) {
            val state = engine2.chatAwaitingRuntime.value
            sawWaiting.add(state)
            if (state == null && sawWaiting.any { it != null }) cleared.set(true)
            delay(40)
        }
    }
    engine2.runAsyncAgentTaskLoop("EXECUTA:brillo", MobileActionEngine(Context()))
    // Se observa hasta que el estado se apague, con tope, en vez de dormir una cifra fijada a ojo.
    val waitCap = System.currentTimeMillis() + 5_000L
    while (!cleared.get() && System.currentTimeMillis() < waitCap) delay(50)
    sampling.set(false)
    sampler.cancel()
    check("mientras espera al modelo el bucle publica estado de carga",
        sawWaiting.count { it != null } >= 2, "muestras=${sawWaiting.count { it != null }}")
    check("y lo apaga al terminar", engine2.chatAwaitingRuntime.value == null,
        "final=${engine2.chatAwaitingRuntime.value}")

    println()
    println("=== AL-5: acción fallida + modelo -> ERROR, sin ejecución inventada ===")
    val proveedor = ProveedorEnProceso()
    val engine5 = engineConProveedor(proveedor)
    engine5.runAsyncAgentTaskLoop("FALLA:lee una imagen", MobileActionEngine(Context()))
    val tareaFallida = engine5.tasks.value.first()
    check("una acción fallida termina ERROR aunque el modelo responda",
        tareaFallida.status == TaskStatus.ERROR && tareaFallida.progress == 0.5f,
        "estado=${tareaFallida.status} progreso=${tareaFallida.progress}")
    check("el prompt del modelo recibe el fracaso y prohíbe afirmar ejecución",
        proveedor.prompts.single().contains("intentada y FALLIDA") &&
                proveedor.prompts.single().contains("No afirmes que se ejecutó"),
        proveedor.prompts.single().take(220))
    check("la tarea registra MOBILE_ACTION_FAILED y no MOBILE_ACTION_EXECUTED",
        tareaFallida.logs.any { it.contains("[MOBILE_ACTION_FAILED]") } &&
                tareaFallida.logs.none { it.contains("[MOBILE_ACTION_EXECUTED]") },
        tareaFallida.logs.first().take(180))
    check("la consola nombra el proveedor real en vez de escribir Ollama fijo",
        engine5.consoleLogs.value.any {
            it.message.contains("inferencia REAL vía proveedor-de-prueba")
        },
        engine5.consoleLogs.value.last { it.message.contains("MODEL_RESPONSE_GENERATED") }.message.take(180))
    check("la memoria guarda Fallido y no Completado",
        engine5.memories.value.first().value.startsWith("Fallido ") &&
                !engine5.memories.value.first().value.startsWith("Completado "),
        engine5.memories.value.first().value.take(180))

    println()
    println("=== AL-6: acción fallida + runtime caído -> ERROR y progreso 0 ===")
    val proveedorCaido = ProveedorEnProceso(fallar = true)
    val engine6 = engineConProveedor(proveedorCaido)
    engine6.runAsyncAgentTaskLoop("FALLA:lee una imagen", MobileActionEngine(Context()))
    val tareaDobleFallo = engine6.tasks.value.first()
    check("doble fallo termina ERROR y no avanza como trabajo completado",
        tareaDobleFallo.status == TaskStatus.ERROR && tareaDobleFallo.progress == 0.0f,
        "estado=${tareaDobleFallo.status} progreso=${tareaDobleFallo.progress}")
    check("la reserva dice que la acción no se ejecutó",
        tareaDobleFallo.logs.last().contains("NO ejecutada") &&
                tareaDobleFallo.logs.none { it.contains("[MOBILE_ACTION_EXECUTED]") },
        tareaDobleFallo.logs.last().take(180))
    check("la consola y la memoria conservan el doble fallo",
        engine6.consoleLogs.value.any { it.message.contains("[ASYNC_AGENT_ACTION_FAILED]") } &&
                engine6.memories.value.first().value.startsWith("Fallido ") &&
                engine6.memories.value.first().value.contains("runtime no respondió"),
        engine6.memories.value.first().value.take(180))

    println()
    println("=== AL-7: el botón «Ejecutar» de una tarea ejecuta de verdad ===")
    val proveedorTarea = ProveedorEnProceso()
    val motorTarea = engineConProveedor(proveedorTarea)
    motorTarea.addTask("EXECUTA:linterna", "tarea de prueba", "JARVIS", Priority.HIGH)
    val idTarea = motorTarea.tasks.value.first().id
    val ejecutado = motorTarea.runTask(idTarea, MobileActionEngine(Context()))
    val tareaEjecutada = motorTarea.tasks.value.first { it.id == idTarea }
    check("ejecutar una tarea devuelve true y no crea una segunda",
        ejecutado && motorTarea.tasks.value.count { it.id == idTarea } == 1,
        "ejecutado=$ejecutado tareas=${motorTarea.tasks.value.size}")
    check("la tarea queda COMPLETED con progreso 1.0 cuando la acción y el modelo responden",
        tareaEjecutada.status == TaskStatus.COMPLETED && tareaEjecutada.progress == 1.0f,
        "estado=${tareaEjecutada.status} progreso=${tareaEjecutada.progress}")
    check("el registro dice que empezó y que la acción se ejecutó",
        tareaEjecutada.logs.any { it.contains("[TASK_STARTED]") } &&
                tareaEjecutada.logs.any { it.contains("[MOBILE_ACTION_EXECUTED]") },
        tareaEjecutada.logs.first().take(120))
    check("la respuesta del modelo queda en la tarea",
        tareaEjecutada.logs.any { it.contains("Análisis del modelo") },
        tareaEjecutada.logs.last().take(140))

    println()
    println("=== AL-8: ejecutar una tarea que no existe no inventa nada ===")
    val inexistente = motorTarea.runTask("task-inexistente", MobileActionEngine(Context()))
    check("devuelve false", !inexistente, "resultado=$inexistente")
    check("y lo dice en consola en vez de fingir una ejecución",
        motorTarea.consoleLogs.value.any { it.message.contains("[NO EXISTE]") },
        motorTarea.consoleLogs.value.last { it.sender == "TASK_EXECUTOR" }.message.take(140))

    println()
    println("=== AL-9: sin motor de acciones la acción no se inventa ===")
    val motorSinAcciones = engineConProveedor(ProveedorEnProceso())
    motorSinAcciones.addTask("EXECUTA:linterna", "tarea sin motor", "JARVIS", Priority.HIGH)
    val idSinAcciones = motorSinAcciones.tasks.value.first().id
    motorSinAcciones.runTask(idSinAcciones, null)
    val tareaSinAcciones = motorSinAcciones.tasks.value.first { it.id == idSinAcciones }
    check("sin motor de acciones la acción falla y la tarea queda ERROR",
        tareaSinAcciones.status == TaskStatus.ERROR && tareaSinAcciones.progress == 0.5f,
        "estado=${tareaSinAcciones.status} progreso=${tareaSinAcciones.progress}")
    check("y el registro lo declara como fallo, no como ejecución",
        tareaSinAcciones.logs.any { it.contains("[MOBILE_ACTION_FAILED]") } &&
                tareaSinAcciones.logs.none { it.contains("[MOBILE_ACTION_EXECUTED]") },
        tareaSinAcciones.logs.first().take(140))

    fake.stop(); fake2.stop(); scope.cancel()

    println()
    println("RESULTADO ASYNC: $failures FAIL")
    if (failures > 0) throw AssertionError("$failures fallos en el bucle asíncrono del agente")
}
