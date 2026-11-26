package verify

import com.example.clawcode.core.AppEvent
import com.example.clawcode.core.EventBus
import com.example.clawcode.core.storage.InMemoryOllamaConfigStore
import com.example.clawcode.data.model.HardwareTelemetry
import com.example.clawcode.data.model.OllamaConfig
import com.example.clawcode.data.model.Priority
import com.example.clawcode.data.model.SearchGroundingResult
import com.example.clawcode.data.model.TaskStatus
import com.example.clawcode.engine.ClawEngine
import com.example.clawcode.engine.OllamaChatReply
import com.example.clawcode.engine.OllamaChatRequest
import com.example.clawcode.engine.OllamaModelFootprint
import com.example.clawcode.engine.OllamaModelInfo
import com.example.clawcode.engine.OpenAiCompatibleClient
import com.example.clawcode.engine.ProveedorInferencia
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * ARNES DEL BARRIDO DE "MENTIRAS DE MOTOR" en el paquete `engine` y sus subpaquetes
 * (auditoría del 15-10).
 *
 * Cada bloque fija por comportamiento, o por fuente cuando la clase no compila fuera del SDK, un
 * defecto corregido declarando la ausencia en lugar de simularla:
 *  - El saludo de arranque prometía "analizar tus archivos" y "activar la cámara", y las horas de
 *    las cuatro semillas de consola y de la burbuja de saludo estaban escritas a mano.
 *  - `updateHardwareTelemetry` difundía por el bus un nivel de batería sin medir (-1).
 *  - `createTaskFromGrounding` pintaba la tarea como RUNNING al 50 % de un trabajo sin ejecutor, y
 *    no recalculaba el recuento que enseña el panel.
 *  - `completeTask` afirmaba "Task execution succeeded. Artifacts stored in Claw Memory".
 *  - `compactMemory` dejaba `isCompacting` en true si el turno se cancelaba: la pantalla se quedaba
 *    en "Compactando…" sobre un trabajo que ya no existía.
 *  - `OpenAiCompatibleClient` rellenaba `stopReason` con "stop" cuando el servidor nunca envió
 *    `finish_reason`, es decir, declaraba un cierre limpio que no midió.
 *  - `runtimeSnapshot()` mandaba al modelo `conectado=true`, "CPU 0%" y "batería -1%" como si fueran
 *    lecturas; `/sys status` juraba "runtime confirmado por inferencia previa" con el
 *    `isConnected=true` de fábrica, antes del primer turno.
 *  - Las cáscaras sin ningún instanciador (browser/, sage/, vision/, CameraModule, FileParserEngine,
 *    OcrProcessor) se borraron, y el código muerto que se queda (GitHubRepositoryModule) tiene que
 *    decir la verdad de lo que hace.
 *
 * Lo que NO prueba: nada que dependa de Compose (que el saludo se lea en pantalla), del
 * sintetizador de voz real, de los Intents del sistema ni de un ContentResolver de verdad; las
 * correcciones de esas clases se comprueban sobre su fuente, no sobre su ejecución.
 */

private var failures = 0

private fun check(nombre: String, condicion: Boolean, detalle: String) {
    if (condicion) println("  PASS  $nombre -> $detalle")
    else { failures++; println("  FAIL  $nombre -> $detalle") }
}

/** Ruta real de un fichero de la app, o null si ya no existe (las shells borradas caen aquí). */
private fun rutaFuente(rel: String): java.io.File? {
    // El árbol vive a la vez versionado en el repo y copiado en la raíz del espacio de trabajo:
    // si no se prueban los dos layouts, un FAIL puede significar sólo "ejecutado desde el sitio
    // equivocado". Esta lista es la misma que usan compile.sh y el resto de arneses.
    val candidatos = listOf(
        "../../app/src/main/java/com/example/clawcode/$rel",
        "../app-claw-main/app/src/main/java/com/example/clawcode/$rel",
        "app-claw-main/app/src/main/java/com/example/clawcode/$rel"
    )
    return candidatos.map { java.io.File(it) }.firstOrNull { it.isFile }
}

/**
 * Quita los comentarios de una fuente Kotlin respetando literales, con un escáner y no con una
 * regex. Hace falta porque los comentarios de este repo nombran la mentira que había antes (un
 * `contains` contra ellos acusaría el arreglo) y porque en el código hay `/*` dentro de un string
 * (`"vnd.android.cursor.item/*"` en MobileActionEngine:537): una regex `/\*.*?\*/` se hubiera
 * comido el código que va hasta el siguiente `*/` real, borrando justo los textos que se quieren
 * comprobar. El escáner sigue las reglas de Kotlin: comentario de línea, bloque anidable, string
 * normal, raw string y char.
 */
private fun sinComentarios(texto: String): String {
    val salida = StringBuilder(texto.length)
    var i = 0
    var bloques = 0
    while (i < texto.length) {
        val c = texto[i]
        if (bloques > 0) {
            when {
                c == '/' && texto.startsWith("/*", i) -> { bloques++; i += 2 }
                c == '*' && texto.startsWith("*/", i) -> { bloques--; i += 2 }
                else -> i++
            }
            continue
        }
        when {
            texto.startsWith("//", i) -> {
                while (i < texto.length && texto[i] != '\n') i++
            }
            texto.startsWith("/*", i) -> { bloques = 1; i += 2 }
            texto.startsWith("\"\"\"", i) -> {
                i += 3
                while (i < texto.length && !texto.startsWith("\"\"\"", i)) i++
                i = minOf(i + 3, texto.length)
                salida.append("«raw»")
            }
            c == '"' -> {
                salida.append(c); i++
                while (i < texto.length) {
                    val s = texto[i]
                    when {
                        s == '\\' && i + 1 < texto.length -> { salida.append(s).append(texto[i + 1]); i += 2 }
                        s == '"' -> { salida.append(s); i++; break }
                        s == '\n' -> { salida.append(' '); i++ }
                        else -> { salida.append(s); i++ }
                    }
                }
            }
            c == '\'' -> {
                salida.append(c); i++
                while (i < texto.length) {
                    val s = texto[i]
                    when {
                        s == '\\' && i + 1 < texto.length -> { salida.append(s).append(texto[i + 1]); i += 2 }
                        s == '\'' -> { salida.append(s); i++; break }
                        else -> { salida.append(s); i++ }
                    }
                }
            }
            else -> { salida.append(c); i++ }
        }
    }
    return salida.toString()
}

private fun colapsar(texto: String): String = texto.replace(Regex("\\s+"), " ").trim()

/**
 * Prosa de los KDoc: las líneas de continuación empiezan con ` * `, y sin quitar ese asterisco una
 * frase que el lector ve corrida ("código muerto en esta build") no aparece contigua en el fichero.
 */
private fun prosaDeDocumento(texto: String): String =
    colapsar(texto.replace(Regex("(?m)^\\s*\\*+ ?"), ""))

/**
 * Prosa que ve el usuario: fuente sin comentarios, con las costuras de concatenación de literales
 * (`"algo " +` / `"resto"`) pegadas y los espacios normalizados. Sin pegar las costuras, un texto
 * que el usuario lee entero no aparece contiguo en la fuente y el assert sería falso negativo.
 */
private fun prosaDePantalla(texto: String): String =
    colapsar(sinComentarios(texto).replace(Regex("\"\\s*\\+\\s*\""), ""))

private fun prosaDelFichero(rel: String): String = prosaDePantalla(lectorDe(rel))

/** Código sin comentarios, para comprobaciones estructurales (signatures, flags, regex de fun). */
private fun codigoDe(rel: String): String = sinComentarios(lectorDe(rel))

private fun lectorDe(rel: String): String {
    val file = rutaFuente(rel) ?: error("no se encuentra la fuente real $rel")
    return file.readText()
}

/** Proveedor en proceso: cuenta llamadas, registra el prompt y puede colgarse a propósito. */
private class ProveedorEnsayo(
    private val respuesta: String = "RESUMEN UNIFICADO",
    private val tardaMs: Long = 0L,
    private val fallar: Boolean = false
) : ProveedorInferencia {
    var llamadas = 0
    var ultimoPrompt = ""
    override val nombre: String = "proveedor-de-ensayo"

    override suspend fun chat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): Result<OllamaChatReply> {
        llamadas++
        ultimoPrompt = request.userText
        if (tardaMs > 0L) delay(tardaMs)
        if (fallar) return Result.failure(IllegalStateException("sin runtime (simulado)"))
        return Result.success(
            OllamaChatReply(
                text = respuesta, model = request.model, thinking = "",
                promptTokens = 10, completionTokens = 5, tokensPerSecond = 40f,
                latencyMs = 12L, stopReason = "stop"
            )
        )
    }

    override suspend fun listCompletionModels(hostUrl: String): Result<List<OllamaModelInfo>> =
        Result.success(emptyList())

    override suspend fun loadedModelFootprint(hostUrl: String, model: String):
        Result<OllamaModelFootprint> =
        Result.failure(UnsupportedOperationException("sin /api/ps"))
}

private fun motor(proveedor: ProveedorInferencia = ProveedorEnsayo()): ClawEngine = ClawEngine(
    ollamaClient = proveedor,
    configStore = InMemoryOllamaConfigStore().apply {
        save(OllamaConfig(hostUrl = "http://127.0.0.1:11434", modelName = "qwen2.5:0.5b"))
    }
)

private fun consola(engine: ClawEngine, prefijo: String): String =
    engine.consoleLogs.value.filter { it.message.contains(prefijo) }
        .joinToString(" | ") { it.message }

/** Servidor compatible con OpenAI que puede omitir el finish_reason, que es lo que se prueba. */
private class ServidorSse(private val conFinishReason: Boolean) {
    private fun trozoContenido(texto: String): String =
        "data: {\"model\":\"mini-ensayo\",\"choices\":[{\"delta\":{\"content\":\"$texto\"}}]}\n\n"

    private fun trozoFinal(): String = if (conFinishReason) {
        // choice cerrado y usage fuera del array: con un JSON roto el cliente descarta el chunk y
        // el arnés fallaría por el servidor, no por la app.
        "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]," +
            "\"usage\":{\"prompt_tokens\":9,\"completion_tokens\":3}}\n\n"
    } else {
        // Un servidor que corta el stream sin decir por qué: sin ese campo no hay forma de saber
        // si la generación terminó bien, y el cliente no puede inventarlo.
        "data: {\"choices\":[{\"delta\":{}}]}\n\n"
    }

    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/v1/chat/completions") { ex ->
            ex.requestBody.readBytes()
            val bytes = (trozoContenido("HOLA") + trozoFinal() + "data: [DONE]\n\n").toByteArray()
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes); it.flush() }
        }
        start()
    }

    fun url(): String = "http://127.0.0.1:${server.address.port}"
    fun stop() = server.stop(0)
}

/** Telemetría publicada con el bus suscrito: devuelve los eventos que de verdad llegaron. */
private fun eventosTelemetria(nivel: Int): List<AppEvent> {
    val vistos = Collections.synchronizedList(mutableListOf<AppEvent>())
    runBlocking {
        val engine = motor()
        val job: Job = launch { EventBus.events.collect { vistos.add(it) } }
        // El SharedFlow no retiene lo publicado antes de que exista el suscriptor.
        delay(150)
        engine.updateHardwareTelemetry(
            HardwareTelemetry(
                cpuUsagePercent = 12, cpuCores = 8, ramUsedGb = 2f, ramTotalGb = 8f,
                batteryLevelPercent = nivel, batteryTemperatureC = 30f,
                cpuTotalJiffies = 9000L, cpuIdleJiffies = 6000L
            )
        )
        delay(200)
        job.cancel()
    }
    return vistos.toList()
}

fun main() {
    println("=== ARNES: barrido de mentiras de motor en engine/** ===")

    println()
    println("--- MH-1..MH-2: el saludo no promete capacidades que la app no tiene ---")
    val engine = motor()
    val saludo = engine.chatMessages.value.first { it.id == "c-1" }
    val promesasFalsas = listOf(
        "analizar tus archivos", "activar la cámara", "100% On-Device", "LiteRT", "NPU"
    ).filter { saludo.text.contains(it) }
    check("MH-1 el saludo no promete analizar archivos ni activar la cámara",
        promesasFalsas.isEmpty(),
        promesasFalsas.joinToString(", ").ifEmpty { "sin promesas falsas" })
    check("MH-2 y declara lo que sí pasa: al modelo sólo le llega el nombre del archivo",
        saludo.text.contains("sólo le llega el nombre") &&
            saludo.text.contains("ninguna ruta procese la foto"),
        "saludo de ${saludo.text.length} chars")

    println()
    println("--- MH-3..MH-5: las horas de las semillas son medidas, no escritas a mano ---")
    val semillasInventadas = listOf("15:00:00", "15:00:02", "15:02:15", "15:05:40", "17:45")
    val arranque = engine.consoleLogs.value
    val marcas = arranque.map { it.timestamp } + saludo.timestamp
    val quedanInventadas = marcas.filter { it in semillasInventadas }
    check("MH-3 ninguna semilla conserva una marca de hora escrita a mano",
        quedanInventadas.isEmpty(),
        if (quedanInventadas.isEmpty()) "ninguna de $semillasInventadas aparece"
        else "quedan: $quedanInventadas")
    // La marca es sólo "HH:mm:ss", así que no se puede comparar contra Date(): parseada cae en el
    // 1-1-1970 y el delta sería enorme. Se compara el segundo dentro del día, con holgura por si la
    // corrida cruza la medianoche.
    val ahora = java.util.Calendar.getInstance()
    val segundoDelDia = ahora.get(java.util.Calendar.HOUR_OF_DAY) * 3600 +
        ahora.get(java.util.Calendar.MINUTE) * 60 + ahora.get(java.util.Calendar.SECOND)
    fun marcaEsActual(marca: String): Boolean {
        val partes = marca.split(":")
        if (partes.size != 3) return false
        val h = partes[0].toIntOrNull() ?: return false
        val m = partes[1].toIntOrNull() ?: return false
        val s = partes[2].toIntOrNull() ?: return false
        val deLaMarca = h * 3600 + m * 60 + s
        val diferencia = kotlin.math.abs(segundoDelDia - deLaMarca)
        return kotlin.math.min(diferencia, 86_400 - diferencia) <= 120
    }
    check("MH-4 todas las horas caen dentro de los 120 s de esta corrida",
        marcas.all { marcaEsActual(it) }, "marcas=${marcas.joinToString(",")} ahora=$segundoDelDia")
    check("MH-5 el arranque sigue publicando sus cuatro eventos (no se eliminó información)",
        arranque.size == 4, "logs=${arranque.size}")

    println()
    println("--- MH-6..MH-7: la telemetría no difunde un nivel de batería sin medir ---")
    val sinMedir = eventosTelemetria(-1)
    check("MH-6 con batería sin medir (-1) no se publica un nivel falso en el bus",
        sinMedir.none { it is AppEvent.HardwareStatusUpdated },
        "eventos=${sinMedir.joinToString { it.javaClass.simpleName }.ifEmpty { "ninguno" }}")
    val difunden = eventosTelemetria(77).filterIsInstance<AppEvent.HardwareStatusUpdated>()
    check("MH-7 con un nivel medido el evento sí llega al consumidor del widget",
        difunden.size == 1 && difunden.first().battery == 77,
        difunden.joinToString { "${it.battery}/${it.isCharging}" }.ifEmpty { "sin eventos" })

    println()
    println("--- MH-8..MH-10: una tarea encolada desde el grounding no se pinta ejecutándose ---")
    val engineTareas = motor()
    val tareasAntes = engineTareas.tasks.value.size
    runBlocking { engineTareas.performSearchGrounding("estado del tiempo en Bogotá") }
    val grounding = engineTareas.activeGrounding.value
        ?: error("el grounding no publicó su resultado")
    engineTareas.createTaskFromGrounding(
        SearchGroundingResult(
            id = grounding.id, query = grounding.query, summaryText = grounding.summaryText,
            sources = grounding.sources, timestamp = grounding.timestamp,
            isGroundingActive = grounding.isGroundingActive
        )
    )
    val nueva = engineTareas.tasks.value.first()
    check("MH-8 la tarea queda PENDIENTE y al 0 %, no RUNNING al 50 %",
        nueva.status == TaskStatus.PENDING && nueva.progress == 0f,
        "estado=${nueva.status} progreso=${nueva.progress}")
    check("MH-9 ningún texto de la tarea afirma que se está ejecutando",
        nueva.logs.none { it.contains("Ejecutando") } &&
            nueva.description.contains("No se ha ejecutado nada"),
        nueva.logs.last().take(110))
    check("MH-10 y el recuento que enseña el panel se recalcula con la tarea nueva",
        engineTareas.stats.value.totalTasks == tareasAntes + 1,
        "totalTasks=${engineTareas.stats.value.totalTasks} antes=$tareasAntes")

    println()
    println("--- MH-11..MH-12: marcar como completada no inventa una ejecución ---")
    engineTareas.addTask("limpiar caché", "prueba de marca manual", "Jarvis", Priority.LOW)
    val idTarea = engineTareas.tasks.value.first().id
    engineTareas.completeTask(idTarea)
    val marcada = engineTareas.tasks.value.first { it.id == idTarea }
    check("MH-11 el estado sigue cambiando a COMPLETED (la acción del usuario se conserva)",
        marcada.status == TaskStatus.COMPLETED && marcada.progress == 1.0f,
        "estado=${marcada.status}")
    val exitosInventados = listOf("execution succeeded", "Artifacts stored").filter { marca ->
        marcada.logs.any { l -> l.contains(marca) }
    }
    check("MH-12 el log ya no jura que hubo ejecución ni artefactos guardados",
        exitosInventados.isEmpty() && marcada.logs.any { it.contains("[MARCA MANUAL]") },
        exitosInventados.joinToString(" | ").ifEmpty { marcada.logs.last().take(90) })

    println()
    println("--- MH-13..MH-15: compactar cancelado no deja el botón en 'Compactando…' ---")
    val proveedorLento = ProveedorEnsayo(tardaMs = 4_000L)
    val engineCompact = motor(proveedorLento)
    engineCompact.addMemory("nota-a", "Core", "primera nota de la bóveda")
    engineCompact.addMemory("nota-b", "Core", "segunda nota de la bóveda")
    val entradasAntes = engineCompact.memories.value.size
    val ambito = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val turno = ambito.launch { engineCompact.compactMemory() }
    runBlocking { delay(400) }
    check("MH-13 mientras el proveedor trabaja el flags está en true",
        engineCompact.isCompacting.value, "isCompacting=${engineCompact.isCompacting.value}")
    turno.cancel()
    runBlocking { turno.join() }
    check("MH-14 al cancelar el flags vuelve a false en vez de quedar colgado para siempre",
        !engineCompact.isCompacting.value, "isCompacting=${engineCompact.isCompacting.value}")
    check("MH-15 y la bóveda no se tocó: las dos entradas siguen con su texto",
        engineCompact.memories.value.size == entradasAntes &&
            engineCompact.memories.value.none { it.isCompacted } && proveedorLento.llamadas == 1,
        "entradas=${engineCompact.memories.value.size} llamadas=${proveedorLento.llamadas}")
    ambito.cancel()

    println()
    println("--- MH-16..MH-17: el proveedor OpenAI-compatible no se inventa el motivo de cierre ---")
    val sinFinish = ServidorSse(conFinishReason = false)
    val conFinish = ServidorSse(conFinishReason = true)
    val peticion = OllamaChatRequest(
        hostUrl = "", model = "mini-ensayo", systemPrompt = "Eres CLAW.",
        history = emptyList(), userText = "di hola", temperature = 0.3f, topP = 0.9f,
        stopTokens = emptyList(), maxTokens = 64
    )
    val proveedorAbierto = OpenAiCompatibleClient(apiKey = "clave-de-prueba")
    val respuestaSinMotivo = runBlocking {
        proveedorAbierto.chat(peticion.copy(hostUrl = sinFinish.url())).getOrThrow()
    }
    val respuestaConMotivo = runBlocking {
        proveedorAbierto.chat(peticion.copy(hostUrl = conFinish.url())).getOrThrow()
    }
    sinFinish.stop(); conFinish.stop()
    check("MH-16 sin finish_reason el stopReason dice que el proveedor no lo informó",
        respuestaSinMotivo.stopReason == "sin informar el proveedor",
        "stopReason='${respuestaSinMotivo.stopReason}'")
    check("MH-17 con finish_reason se reporta el valor del servidor (no es una constante)",
        respuestaConMotivo.stopReason == "stop", "stopReason='${respuestaConMotivo.stopReason}'")

    println()
    println("--- MH-18..MH-19: `/sys status` no jura una conexión que nadie midió ---")
    val engineDiag = motor()
    runBlocking { engineDiag.sendConsolePrompt("/sys status") }
    val status = consola(engineDiag, "[DIAGNOSTIC REPORT]")
    check("MH-18 antes del primer turno el estado dice 'sin inferencia confirmada todavía'",
        status.contains("sin inferencia confirmada todavía"),
        status.lines().getOrElse(1) { status.take(90) })
    val proveedorVivo = ProveedorEnsayo()
    val engineVivo = motor(proveedorVivo)
    runBlocking { engineVivo.sendChatMessage("hola") }
    runBlocking { engineVivo.sendConsolePrompt("/sys status") }
    val statusVivo = consola(engineVivo, "[DIAGNOSTIC REPORT]")
    check("MH-19 y pasa a confirmarlo sólo después de un turno real",
        proveedorVivo.llamadas > 0 && statusVivo.contains("runtime confirmado por inferencia previa"),
        "turnos=${proveedorVivo.llamadas} " + statusVivo.lines().getOrElse(1) { "" }.take(70))

    println()
    println("--- MH-20: el snapshot que se le manda al modelo no pasa centinelas por medidas ---")
    val proveedorPrompt = ProveedorEnsayo()
    val engineSnap = motor(proveedorPrompt)
    runBlocking { engineSnap.executeQuickActionAnalyzeCode() }
    val snapshot = proveedorPrompt.ultimoPrompt
    check("MH-20 el snapshot no manda 'conectado=true', 'CPU 0%' ni 'batería -1%' como medidas",
        !snapshot.contains("conectado=true") && !snapshot.contains("CPU 0%") &&
            !snapshot.contains("batería -1"),
        snapshot.lines().joinToString(" | ") { it.take(48) }.take(170))
    check("MH-21 y cada campo sin medición dice 'sin medir'",
        snapshot.contains("respuesta real confirmada=false") &&
            snapshot.contains("sin medir (no hay dos lecturas de /proc/stat)") &&
            snapshot.contains("batería sin medir"),
        snapshot.lines().getOrElse(2) { "" }.take(120))

    println()
    println("--- MH-22..MH-23: las cáscaras sin instanciador se borraron ---")
    val shells = listOf(
        "engine/browser/BrowserModule.kt",
        "engine/sage/SageModule.kt",
        "engine/vision/VisionModule.kt"
    )
    val quedan = shells.filter { rutaFuente(it) != null }
    check("MH-22 browser/, sage/ y vision/ ya no existen en el árbol",
        quedan.isEmpty(),
        quedan.joinToString(", ").ifEmpty { "los tres ficheros fuera (recuperables en 14d1494)" })
    val arbolApp = listOf(
        java.io.File("../../app/src/main/java/com/example/clawcode"),
        java.io.File("../app-claw-main/app/src/main/java/com/example/clawcode")
    ).firstOrNull { it.isDirectory } ?: error("no se encuentra el árbol de la app")
    val referencias = mutableListOf<String>()
    arbolApp.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
        val limpio = sinComentarios(f.readText())
        listOf("BrowserModule", "SageModule", "VisionModule").forEach { nombre ->
            if (limpio.contains(nombre)) referencias += "${f.name}:$nombre"
        }
    }
    check("MH-23 nada del código referencia esas tres clases (por eso se pudieron borrar)",
        referencias.isEmpty(),
        referencias.joinToString(", ").ifEmpty { "0 referencias en el árbol de la app" })

    println()
    println("--- MH-24..MH-26: FileParserEngine/OcrProcessor se borraron; el OCR sigue declarado ---")
    // MH-24..26 exigían que FileParserEngine declarara sus fallos en vez de fingir análisis. El
    // 19-11 se borró junto con OcrProcessor: al cablearse la captura real se quedaron sin ningún
    // consumidor. Los asserts se invierten (patrón MH-35/43): si alguien los resucita, revienta.
    val parseriles = listOf("engine/file/FileParserEngine.kt", "engine/file/OcrProcessor.kt")
    val quedanParser = parseriles.filter { rutaFuente(it) != null }
    check("MH-24 FileParserEngine.kt y OcrProcessor.kt no vuelven al árbol",
        quedanParser.isEmpty(),
        quedanParser.joinToString(", ").ifEmpty { "los dos ficheros fuera (recuperables en el historial)" })
    val refsParser = mutableListOf<String>()
    arbolApp.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
        val limpio = sinComentarios(f.readText())
        listOf("FileParserEngine", "OcrProcessor").forEach { nombre ->
            if (limpio.contains(nombre)) refsParser += "${f.name}:$nombre"
        }
    }
    check("MH-25 nada del código vuelve a nombrar esas dos clases",
        refsParser.isEmpty(),
        refsParser.joinToString(", ").ifEmpty { "0 referencias en el árbol de la app" })
    check("MH-26 la rama scan_image_ocr sigue declarando que ninguna imagen llegó a OCR",
        Regex("\"scan_image_ocr\"\\s*->\\s*\\{[\\s\\S]*?Pair\\(\\s*false,\\s*\"Ninguna imagen llegó a OCR")
            .containsMatchIn(codigoDe("engine/MobileActionEngine.kt")),
        "el Pair(false, …) honesto sobrevive al borrado del procesador")

    println()
    println("--- MH-27..MH-31: MobileActionEngine deja de rellenar datos que el usuario no dio ---")
    val acciones = prosaDelFichero("engine/MobileActionEngine.kt")
    val accionesCod = codigoDe("engine/MobileActionEngine.kt")
    check("MH-27 la ubicación del calendario ya no es un valor escrito a mano",
        !acciones.contains("\"Oficina / Remoto\""),
        if (acciones.contains("\"Oficina / Remoto\"")) "sigue inventando la ubicación"
        else "sin ubicación fabricada")
    check("MH-28 WhatsApp no se vende como envío por el webhook de OpenClaw",
        !Regex("Envía o redacta mensaje de WhatsApp a través del puente").containsMatchIn(acciones) &&
            acciones.contains("El mensaje NO se envía solo"),
        "el catálogo dice que queda en redacción")
    check("MH-29 y el resultado que recibe el chat lo repite",
        acciones.contains("El mensaje NO está enviado"),
        "el Pair(true, …) ya no se limita a 'intent launched'")
    // MH-30 cambió de contrato el 22-10. Antes la rama hacía context.startActivity() de
    // ACTION_IMAGE_CAPTURE — Android lo deniega a quien declara CAMERA sin tenerla concedida
    // (medido en el Vivo: "Permission Denial ... with revoked permission android.permission.CAMERA")
    // — y por honestidad tenía que confesar que ninguna foto volvía. Ahora delega en el
    // ActivityResultLauncher de la pantalla, que sí devuelve la imagen, así que lo que se exige es
    // que el Intent propio haya desaparecido del motor.
    check("MH-30 la captura de cámara usa el lanzador de la pantalla y no su propio Intent",
        !accionesCod.contains("ACTION_IMAGE_CAPTURE") &&
            accionesCod.contains("lanzadorCaptura") &&
            accionesCod.contains("lanzador()") &&
            !acciones.contains("Esta build no recibe el"),
        "sin ACTION_IMAGE_CAPTURE en el motor y el lanzador inyectado es el que se invoca")
    check("MH-31 OCR sigue declarado como ausente (no se reabrió la mentira)",
        acciones.contains("Ninguna imagen llegó a OCR en esta ruta"),
        "la rama scan_image_ocr devuelve false")

    println()
    println("--- MH-32..MH-33: un fallo guardando la voz tiene que verse ---")
    check("MH-32 guardarVoz registra el motivo del fallo en lugar de tragarlo",
        Regex("falloGuardadoVoz = runCatching").containsMatchIn(accionesCod) &&
            Regex("exceptionOrNull\\(\\)").containsMatchIn(accionesCod),
        "el runCatching ya no tira la excepción a la basura")
    check("MH-33 estadoVoz publica ese fallo en el texto que ve el usuario",
        Regex("fun estadoVoz\\(\\)[\\s\\S]{0,1200}?falloGuardadoVoz").containsMatchIn(accionesCod),
        "el avisador se lee desde el mismo sitio que reporta la voz activa")

    println()
    println("--- MH-34: el código muerto se declara, no se insinúa funcionando ---")
    val github = rutaFuente("engine/GitHubRepositoryModule.kt")
        ?: error("GitHubRepositoryModule.kt no está en el árbol")
    // La declaración de "código muerto" vive en el KDoc: ahí es donde hay que leerla, y por eso se
    // compara contra el texto crudo (con comentarios) y no contra el código limpio.
    val githubCrudo = prosaDeDocumento(github.readText())
    val instanciadoresGithub = mutableListOf<String>()
    arbolApp.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "GitHubRepositoryModule.kt" }
        .forEach { f ->
            if (sinComentarios(f.readText()).contains("GitHubRepositoryModule(")) {
                instanciadoresGithub += f.name
            }
        }
    check("MH-34 GitHubRepositoryModule sigue sin instanciador y su KDoc lo dice",
        instanciadoresGithub.isEmpty() &&
            githubCrudo.contains("código muerto en esta build") &&
            sinComentarios(github.readText()).contains("class GitHubRepositoryModule"),
        instanciadoresGithub.joinToString().ifEmpty { "0 instanciadores, KDoc presente" })
    // MH-35 era "CameraModule declara que su parseo de foto no está cableado". La caja se borró el
    // 22-10: al cablearse la captura real, el motor dejó de instanciarla y processCapturedImageStream
    // se quedó sin llamador. El assert se invierte: si alguien la resucita como cáscara, revienta.
    check("MH-35 CameraModule (sin instanciador desde la captura real) no vuelve al árbol",
        rutaFuente("engine/CameraModule.kt") == null,
        rutaFuente("engine/CameraModule.kt")?.path ?: "fichero ausente del árbol")
    val refsCamara = mutableListOf<String>()
    arbolApp.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "CameraModule.kt" }
        .forEach { f ->
            if (sinComentarios(f.readText()).contains("CameraModule")) refsCamara += f.name
        }
    check("MH-43 nada del código vuelve a nombrar CameraModule",
        refsCamara.isEmpty(),
        refsCamara.joinToString(", ").ifEmpty { "0 referencias en el árbol de la app" })

    println()
    println("--- MH-44..MH-45: el descubrimiento de host vestigial no vuelve; las pistas sí quedan ---")
    // discoverRuntimeHost sólo podía "descubrir" 127.0.0.1 cuando el host de fábrica ya era
    // 127.0.0.1: nunca cambiaba nada. Se borró el 19-11. Lo que SÍ hace trabajo real se queda:
    // runtimeConnectionHint (pistas por host) y hostProbeClient (sonda de /diag y conectividad).
    val motorCod = codigoDe("engine/ClawEngine.kt")
    val vestigios = listOf("discoverRuntimeHost", "HOST_AUTORESOLVED", "RUNTIME_HOST_CANDIDATES", "FACTORY_HOST")
        .filter { motorCod.contains(it) }
    check("MH-44 ClawEngine ya no contiene la rama de descubrimiento de host",
        vestigios.isEmpty(),
        vestigios.joinToString(", ").ifEmpty { "los cuatro símbolos fuera del código" })
    check("MH-45 las pistas por host y la sonda de conectividad siguen en el motor",
        motorCod.contains("fun runtimeConnectionHint") && motorCod.contains("hostProbeClient"),
        "runtimeConnectionHint + hostProbeClient presentes")

    println()
    println("--- MH-38: auto-prueba del lector de fuente (los asserts de texto no son vacíos) ---")
    // Los checks MH-24..MH-37 son de fuente: si el limpiador de comentarios no funcionara, un
    // "no contiene la mentira" pasaría por accidente (porque el regex se comió el código, como le
    // pasó a VerifyUiClaims con "vnd.android.cursor.item/*") y un "contiene la declaración" fallaría
    // por el corte de las costuras. Aquí se prueba el propio mecanismo con las dos formas reales.
    check("MH-38 el lector quita el comentario de bloque y deja el código",
        sinComentarios("val a = 1 /* mentira vieja */ val b = 2").replace(Regex("\\s+"), " ").trim() ==
            "val a = 1 val b = 2",
        sinComentarios("val a = 1 /* mentira vieja */ val b = 2").trim())
    check("MH-39 un `/*` dentro de un literal NO abre comentario (el caso que cegó la regex)",
        sinComentarios("putExtra(\"foco\", \"vnd.android.cursor.item/*\")\nval despues = 42")
            .contains("val despues = 42"),
        "el código de después del asterisco sigue visible")
    check("MH-40 un `//` de un esquema dentro de un literal no corta la línea",
        sinComentarios("val u = \"https://raw.githubusercontent.com/x\"\nval v = 7").contains("val v = 7"),
        "la URL no se lee como comentario")
    check("MH-41 las costuras de concatenación se pegan, que es lo que lee el usuario",
        prosaDePantalla("val t = \"El mensaje NO está \" +\n    \"enviado: sigue.\"").contains("El mensaje NO está enviado: sigue."),
        prosaDePantalla("val t = \"El mensaje NO está \" +\n    \"enviado: sigue.\""))
    check("MH-42 y el KDoc que prometía un simulador FunctionGemma/Qwen ya no nombra un modelo",
        !codigoDe("engine/MobileActionEngine.kt").contains("FunctionGemma") &&
            !lectorDe("engine/MobileActionEngine.kt").contains("simulator)") &&
            lectorDe("engine/MobileActionEngine.kt").contains("NO hay ningún modelo detrás"),
        "la heurística se declara heurística (el nombre del KDoc viejo no queda en el código)")

    println()
    println("--- MH-36: lo que no se midió sigue diciendo 'sin medir' ---")
    val engineVacio = motor()
    check("MH-36 un motor recién creado no tiene throughput ni contexto inventados",
        engineVacio.hardwareTelemetry.value.tokensPerSecond == 0f &&
            engineVacio.hardwareTelemetry.value.totalContextTokens == 0,
        "t/s=${engineVacio.hardwareTelemetry.value.tokensPerSecond} " +
            "ctx=${engineVacio.hardwareTelemetry.value.totalContextTokens}")
    check("MH-37 y las semillas de tareas, memorias, adjuntos y bandeja siguen vacías",
        engineVacio.tasks.value.isEmpty() && engineVacio.memories.value.isEmpty() &&
            engineVacio.fileAttachments.value.isEmpty() &&
            engineVacio.whatsAppMessages.value.isEmpty(),
        "tareas=${engineVacio.tasks.value.size} memorias=${engineVacio.memories.value.size}")
    // El catálogo de herramientas se pintaba con conteos de central de llamadas (312/11, 42/6,
    // 560/5) que ninguna ruta incrementa: unas cifras inventadas con aspecto de medida real.
    val instrumentosInventados = engineVacio.tools.value
        .filter { it.callCount != 0 || it.latencyMs != 0 }
        .map { "${it.name}=${it.callCount}/${it.latencyMs}ms" }
    check("MH-38b ningún instrumento arranca con llamadas ni latencia inventadas",
        instrumentosInventados.isEmpty() && engineVacio.tools.value.isNotEmpty(),
        instrumentosInventados.joinToString(", ").ifEmpty {
            "${engineVacio.tools.value.size} instrumentos en cero (sin datos)"
        })

    println()
    if (failures == 0) println("RESULTADO MOTOR-HONESTIDAD: 0 FAIL")
    else println("RESULTADO MOTOR-HONESTIDAD: $failures FAIL")
    if (failures != 0) kotlin.system.exitProcess(1)
}
