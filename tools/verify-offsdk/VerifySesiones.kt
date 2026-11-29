package verify

import com.example.clawcode.core.storage.ChatHistoryStore
import com.example.clawcode.core.storage.InMemoryChatHistoryStore
import com.example.clawcode.core.storage.InMemoryOllamaConfigStore
import com.example.clawcode.core.storage.InMemorySesionesChatStore
import com.example.clawcode.engine.ClawEngine
import com.example.clawcode.engine.OllamaChatReply
import com.example.clawcode.engine.OllamaChatRequest
import com.example.clawcode.engine.OllamaModelFootprint
import com.example.clawcode.engine.OllamaModelInfo
import com.example.clawcode.engine.ProveedorInferencia
import com.example.clawcode.data.model.ChatMessage
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * D9: el chat dejaba de ser un hilo único para convertirse en conversaciones con historial y modelo
 * propios. Se prueba en el motor: que cada sesión aísla sus turnos y el contexto que ve el modelo,
 * que el título y el modelo salen de datos realmente servidos, que cambiar de conversación a mitad
 * de una respuesta se rechaza en vez de escribir el turno en la sesión equivocada, y que el hilo
 * único de antes migra sin perderse ni duplicarse.
 */

private var failures = 0

private fun check(nombre: String, condicion: Boolean, detalle: String) {
    if (condicion) println("  PASS  $nombre -> $detalle")
    else { failures++; println("  FAIL  $nombre -> $detalle") }
}

private const val WEBHOOK = "https://api.openclaw.io/v1/whatsapp/webhook"

private class RuntimeFalso(inicial: String = "qwen-servido:2", private val retardoMs: Long = 0) {
    @Volatile var modeloServido = inicial
    @Volatile var modeloRechazado: String? = null
    val prompts = Collections.synchronizedList(mutableListOf<String>())

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/chat") { exchange ->
            val cuerpo = exchange.requestBody.readBytes().decodeToString()
            prompts += cuerpo
            val solicitado = runCatching {
                Json.parseToJsonElement(cuerpo).jsonObject["model"]?.jsonPrimitive?.content
            }.getOrNull()
            if (solicitado == modeloRechazado) {
                respond(exchange, """{"error":"model '$solicitado' not found"}""", 404)
                return@createContext
            }
            if (retardoMs > 0) Thread.sleep(retardoMs)
            respond(
                exchange,
                """{"model":"$modeloServido","message":{"role":"assistant","content":"RESPUESTA-DE-$$modeloServido"},"done":true,"done_reason":"stop","prompt_eval_count":10,"eval_count":4,"eval_duration":100000000}"""
            )
        }
        createContext("/api/tags") { exchange ->
            respond(exchange, """{"models":[{"name":"$modeloServido","size":1200000000,"details":{"quantization_level":"Q4_K_M"},"capabilities":["completion"]}]}""")
        }
        createContext("/api/ps") { exchange -> respond(exchange, """{"models":[]}""") }
        start()
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"
    fun stop() = server.stop(0)

    private fun respond(exchange: HttpExchange, body: String, status: Int = 200) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}

private class ServidorOpenAiFalso {
    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    @Volatile var ultimaAuthorization: String? = null

    init {
        server.createContext("/v1/models") { exchange ->
            ultimaAuthorization = exchange.requestHeaders.getFirst("Authorization")
            val bytes = """{"object":"list","data":[{"id":"modelo-servido"}]}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"
    fun stop() = server.stop(0)
}

private class ProveedorSondaControlada : ProveedorInferencia {
    override val nombre = "sonda-controlada"
    val primeraEntrada = CountDownLatch(1)
    val liberarPrimera = CountDownLatch(1)
    private val llamadas = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var resultadoPrimera: Result<List<OllamaModelInfo>> =
        Result.success(listOf(OllamaModelInfo("modelo-servido", 1L, false)))

    override suspend fun listCompletionModels(hostUrl: String): Result<List<OllamaModelInfo>> {
        if (llamadas.getAndIncrement() == 0) {
            primeraEntrada.countDown()
            check(liberarPrimera.await(5, TimeUnit.SECONDS)) { "la sonda de prueba no se liberó" }
            return resultadoPrimera
        }
        return Result.success(listOf(OllamaModelInfo("modelo-servido", 1L, false)))
    }

    override suspend fun chat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): Result<OllamaChatReply> = Result.failure(UnsupportedOperationException("no se usa en la sonda"))

    override suspend fun loadedModelFootprint(
        hostUrl: String,
        model: String
    ): Result<OllamaModelFootprint> = Result.failure(UnsupportedOperationException("no se usa en la sonda"))
}

private fun turnoJarvis(engine: ClawEngine) =
    engine.chatMessages.value.lastOrNull { it.sender == "JARVIS" }?.text.orEmpty()

private fun engineCon(
    runtime: String,
    modelo: String,
    sesiones: InMemorySesionesChatStore,
    legado: ChatHistoryStore? = null
): ClawEngine {
    val engine = ClawEngine(
        configStore = InMemoryOllamaConfigStore(),
        chatStore = legado,
        sesionesStore = sesiones
    )
    engine.updateOllamaConfig(runtime, modelo, WEBHOOK, false)
    return engine
}

private fun verificarSondaCredenciales() {
    val origen = ServidorOpenAiFalso()
    val ajeno = ServidorOpenAiFalso()
    try {
        val store = InMemoryOllamaConfigStore()
        store.save(
            com.example.clawcode.data.model.OllamaConfig(
                hostUrl = origen.baseUrl,
                modelName = "modelo-A",
                proveedor = com.example.clawcode.data.model.OllamaConfig.PROVEEDOR_OPENAI,
                apiKey = "clave-A-ficticia",
                isConnected = false
            )
        )
        val engine = ClawEngine(configStore = store)
        val resultadoAjeno = runBlocking { engine.sondaRuntime(ajeno.baseUrl) }
        check("SS-16a la sonda mide el host escrito aunque no sea el guardado", resultadoAjeno?.first == 1, "$resultadoAjeno")
        check("SS-16b la clave del origen guardado no cruza al host ajeno", ajeno.ultimaAuthorization == null, "${ajeno.ultimaAuthorization}")
        check(
            "SS-16c sondear un host ajeno no conecta el runtime guardado",
            engine.ollamaConfig.value.hostUrl == origen.baseUrl &&
                engine.ollamaConfig.value.apiKey == "clave-A-ficticia" &&
                !engine.ollamaConfig.value.isConnected,
            "host=${engine.ollamaConfig.value.hostUrl} conectada=${engine.ollamaConfig.value.isConnected}"
        )
        val resultadoPropio = runBlocking { engine.sondaRuntime(origen.baseUrl) }
        check(
            "SS-16d el origen guardado sí recibe su clave y queda conectado",
            resultadoPropio?.first == 1 && origen.ultimaAuthorization == "Bearer clave-A-ficticia" &&
                engine.ollamaConfig.value.isConnected,
            "auth=${origen.ultimaAuthorization} conectada=${engine.ollamaConfig.value.isConnected}"
        )
    } finally {
        origen.stop()
        ajeno.stop()
    }
}

private fun verificarSondaTardia() {
    val ambito = CoroutineScope(Dispatchers.IO)
    val proveedor = ProveedorSondaControlada()
    val engine = ClawEngine(ollamaClient = proveedor)
    engine.updateOllamaConfig("http://origen-a.invalid:11434", "modelo-A", WEBHOOK, false)
    val sonda = ambito.launch { engine.sondaRuntime() }
    try {
        check(
            "SS-17a la sonda vieja entra en el proveedor",
            proveedor.primeraEntrada.await(5, TimeUnit.SECONDS),
            "entrada=${proveedor.primeraEntrada.count == 0L}"
        )
        engine.updateOllamaConfig("http://origen-b.invalid:11434", "modelo-B", WEBHOOK, false)
        proveedor.liberarPrimera.countDown()
        runBlocking { withTimeout(5_000) { sonda.join() } }
        check(
            "SS-17b un éxito viejo no conecta el runtime nuevo",
            engine.ollamaConfig.value.hostUrl == "http://origen-b.invalid:11434" &&
                engine.ollamaConfig.value.modelName == "modelo-B" &&
                !engine.ollamaConfig.value.isConnected,
            "host=${engine.ollamaConfig.value.hostUrl} modelo=${engine.ollamaConfig.value.modelName} conectada=${engine.ollamaConfig.value.isConnected}"
        )
    } finally {
        proveedor.liberarPrimera.countDown()
        if (sonda.isActive) sonda.cancel()
    }

    val proveedorFallido = ProveedorSondaControlada().apply {
        resultadoPrimera = Result.failure(IllegalStateException("fallo tardío ficticio"))
    }
    val engineFallido = ClawEngine(ollamaClient = proveedorFallido)
    engineFallido.updateOllamaConfig("http://origen-c.invalid:11434", "modelo-C", WEBHOOK, false)
    val sondaFallida = ambito.launch { engineFallido.sondaRuntime() }
    try {
        check(
            "SS-17c la segunda sonda vieja entra en el proveedor",
            proveedorFallido.primeraEntrada.await(5, TimeUnit.SECONDS),
            "entrada=${proveedorFallido.primeraEntrada.count == 0L}"
        )
        engineFallido.updateOllamaConfig("http://origen-d.invalid:11434", "modelo-D", WEBHOOK, false)
        val resultadoNuevo = runBlocking { engineFallido.sondaRuntime() }
        check(
            "SS-17d el runtime nuevo mide su propia conexión",
            resultadoNuevo?.first == 1,
            "resultado=$resultadoNuevo"
        )
        proveedorFallido.liberarPrimera.countDown()
        runBlocking { withTimeout(5_000) { sondaFallida.join() } }
        check(
            "SS-17e un fallo viejo no desconecta el runtime nuevo",
            engineFallido.ollamaConfig.value.hostUrl == "http://origen-d.invalid:11434" &&
                engineFallido.ollamaConfig.value.isConnected,
            "host=${engineFallido.ollamaConfig.value.hostUrl} conectada=${engineFallido.ollamaConfig.value.isConnected}"
        )
    } finally {
        proveedorFallido.liberarPrimera.countDown()
        if (sondaFallida.isActive) sondaFallida.cancel()
    }
}

/** Espera (sin reloj fijo) a que el motor declare un turno en vuelo. */
private fun aguardarTurnoEnVuelo(engine: ClawEngine): Boolean {
    repeat(400) {
        if (engine.chatAwaitingRuntime.value != null) return true
        Thread.sleep(10)
    }
    return false
}

fun main() {
    val runtime = RuntimeFalso()
    try {
        println("=== SS-1: arranque limpio -> una conversación, no cero ni títulos inventados ===")
        val store = InMemorySesionesChatStore()
        val engine = engineCon(runtime.baseUrl, "qwen-servido:2", store)
        check(
            "SS-1a el motor crea exactamente una sesión y la deja activa",
            engine.sesiones.value.size == 1 && engine.sesionActiva.value == engine.sesiones.value[0].id,
            "sesiones=${engine.sesiones.value.size} activa=${engine.sesionActiva.value}"
        )
        check(
            "SS-1b la sesión nueva se titula 'Chat nuevo' y no afirma modelo alguno",
            engine.sesiones.value[0].titulo == "Chat nuevo" && engine.sesiones.value[0].modelo.isEmpty(),
            "${engine.sesiones.value[0]}"
        )

        println()
        println("=== SS-2: un turno real deja título y modelo MEDIDOS, no escritos a mano ===")
        runBlocking { engine.sendChatMessage("¿cómo va lo mío?", null, null, null) }
        val s1 = engine.sesiones.value.first()
        val idA = s1.id
        check("SS-2a el título sale del primer mensaje del usuario", s1.titulo == "¿cómo va lo mío?", s1.titulo)
        check(
            "SS-2b el modelo guardado es el que el runtime sirvió",
            s1.modelo == "qwen-servido:2" && turnoJarvis(engine).contains("RESPUESTA-DE-\$qwen-servido:2"),
            "modelo=${s1.modelo}"
        )

        println()
        println("=== SS-3: la sesión nueva aísla el hilo y el contexto que ve el modelo ===")
        check(
            "SS-3a nuevaSesion crea la segunda conversación y la activa",
            engine.nuevaSesion() && engine.sesiones.value.size == 2 && engine.sesionActiva.value != idA,
            "sesiones=${engine.sesiones.value.size}"
        )
        val idB = engine.sesionActiva.value!!
        check(
            "SS-3b el chat visible es el de la sesión nueva, sin turnos de A",
            engine.chatMessages.value.none { it.text == "¿cómo va lo mío?" },
            "turnos=${engine.chatMessages.value.size}"
        )
        runtime.modeloServido = "otro-modelo:9"
        runBlocking { engine.sendChatMessage("pregunta de la sesión B", null, null, null) }
        check(
            "SS-3c el prompt de B no lleva el historial de A",
            runtime.prompts.last().contains("pregunta de la sesión B") &&
                !runtime.prompts.last().contains("cómo va lo mío"),
            runtime.prompts.last().take(150)
        )
        check(
            "SS-3d los hilos están separados en el almacén",
            store.historial(idA).load().any { it.text == "¿cómo va lo mío?" } &&
                store.historial(idB).load().any { it.text == "pregunta de la sesión B" } &&
                store.historial(idA).load().none { it.text == "pregunta de la sesión B" },
            "A=${store.historial(idA).load().size} B=${store.historial(idB).load().size}"
        )
        check(
            "SS-3e cada sesión recuerda el modelo que la sirvió a ella",
            engine.sesiones.value.first { it.id == idA }.modelo == "qwen-servido:2" &&
                engine.sesiones.value.first { it.id == idB }.modelo == "otro-modelo:9",
            engine.sesiones.value.map { it.modelo }.toString()
        )

        println()
        println("=== SS-4: abrir una sesión restaura su hilo y SU modelo, no el global ===")
        engine.updateOllamaConfig(runtime.baseUrl, "modelo-ajustes:5", WEBHOOK, false)
        check(
            "SS-4a abrir A devuelve sus turnos y reinstala el modelo con el que respondía",
            engine.abrirSesion(idA) &&
                engine.chatMessages.value.any { it.text == "¿cómo va lo mío?" } &&
                engine.ollamaConfig.value.modelName == "qwen-servido:2",
            "modelo=${engine.ollamaConfig.value.modelName} activa=${engine.sesionActiva.value}"
        )
        runBlocking { engine.sendChatMessage("otra vez en A", null, null, null) }
        check(
            "SS-4b el turno de A se sirvió con el modelo de A y no con el elegido en Ajustes",
            runtime.prompts.last().contains("\"model\":\"qwen-servido:2\"") &&
                !runtime.prompts.last().contains("modelo-ajustes:5"),
            runtime.prompts.last().take(120)
        )
        check(
            "SS-4c el prompt de A lleva sus turnos y no los de B",
            runtime.prompts.last().contains("cómo va lo mío") &&
                !runtime.prompts.last().contains("pregunta de la sesión B"),
            runtime.prompts.last().take(200)
        )
        check(
            "SS-4d reabrir la sesión activa no duplica el hilo",
            engine.abrirSesion(idA) &&
                engine.chatMessages.value.count { it.text == "¿cómo va lo mío?" } == 1,
            "veces=${engine.chatMessages.value.count { it.text == "¿cómo va lo mío?" }}"
        )
        check(
            "SS-4e una id inexistente no abre nada",
            !engine.abrirSesion("no-existe") && engine.sesionActiva.value == idA,
            engine.sesionActiva.value ?: "null"
        )

        println()
        println("=== SS-5: borrar una conversación borra también su historial ===")
        check(
            "SS-5a borrar la sesión NO activa la quita del índice y de disco",
            engine.borrarSesion(idB) && engine.sesiones.value.none { it.id == idB } &&
                store.historial(idB).load().isEmpty(),
            "sesiones=${engine.sesiones.value.size}"
        )
        check("SS-5b la activa no cambió al borrar otra", engine.sesionActiva.value == idA, engine.sesionActiva.value ?: "null")
        check(
            "SS-5c borrar la activa abre otra y su chat no trae los turnos borrados",
            engine.borrarSesion(idA) && engine.sesiones.value.size == 1 &&
                engine.sesionActiva.value == engine.sesiones.value[0].id &&
                engine.chatMessages.value.none { it.text == "otra vez en A" },
            "titulos=${engine.sesiones.value.map { it.titulo }}"
        )
        val fantasmaBorrada = engine.borrarSesion("fantasma")
        check("SS-5d borrar una id que no existe devuelve false", !fantasmaBorrada, "devolvió $fantasmaBorrada")

        println()
        println("=== SS-6: con un turno en vuelo no se cambia de conversación ===")
        val lento = RuntimeFalso(retardoMs = 900)
        val store6 = InMemorySesionesChatStore()
        val e6 = engineCon(lento.baseUrl, "qwen-servido:2", store6)
        runBlocking { e6.sendChatMessage("primero en A", null, null, null) }
        check("SS-6a hay dos sesiones antes de la prueba", e6.nuevaSesion() && e6.sesiones.value.size == 2, "${e6.sesiones.value.size}")
        val idB6 = e6.sesionActiva.value!!
        val idA6 = store6.listar().first { it.id != idB6 }.id
        val ambito = CoroutineScope(Dispatchers.IO)
        val enVuelo: Job = ambito.launch { e6.sendChatMessage("lento en B", null, null, null) }
        check("SS-6b el motor declara el turno en vuelo", aguardarTurnoEnVuelo(e6), e6.chatAwaitingRuntime.value ?: "sin estado")
        val rechazadaCrear = e6.nuevaSesion()
        val rechazadaAbrir = e6.abrirSesion(idA6)
        val rechazadaBorrar = e6.borrarSesion(idA6)
        check("SS-6c crear sesión durante el turno se rechaza", !rechazadaCrear, "nuevaSesion devolvió $rechazadaCrear")
        check("SS-6d cambiar de conversación durante el turno se rechaza", !rechazadaAbrir, "abrirSesion devolvió $rechazadaAbrir")
        check("SS-6e borrar durante el turno también se rechaza", !rechazadaBorrar, "borrarSesion devolvió $rechazadaBorrar")
        check(
            "SS-6f el rechazo se explica en la consola y no queda en un false mudo",
            e6.consoleLogs.value.any { it.message.contains("[BLOQUEADO]") && it.message.contains("conversación") },
            e6.consoleLogs.value.lastOrNull { it.message.contains("[BLOQUEADO]") }?.message?.take(70) ?: "sin logs"
        )
        check("SS-6g la sesión activa no cambió", e6.sesionActiva.value == idB6, e6.sesionActiva.value ?: "null")
        runBlocking { enVuelo.join() }
        lento.stop()
        check(
            "SS-6h terminado el turno, la respuesta quedó en B y ya se puede crear sesión",
            store6.historial(idB6).load().any { it.text == "lento en B" } &&
                e6.nuevaSesion() && e6.sesiones.value.size == 3,
            "sesiones=${e6.sesiones.value.size} B=${store6.historial(idB6).load().size}"
        )

        println()
        println("=== SS-7: el historial único de antes migra y no queda duplicado ===")
        val legado = InMemoryChatHistoryStore()
        legado.save(
            listOf(
                ChatMessage(id = "m-1", sender = "USER", text = "nota del hilo viejo", timestamp = "10:00:00"),
                ChatMessage(id = "m-2", sender = "JARVIS", text = "respuesta vieja", timestamp = "10:00:05")
            )
        )
        val store7 = InMemorySesionesChatStore()
        val e7 = engineCon(runtime.baseUrl, "qwen-servido:2", store7, legado)
        check(
            "SS-7a los turnos legacy siguen visibles en la primera conversación",
            e7.chatMessages.value.any { it.text == "nota del hilo viejo" },
            "turnos=${e7.chatMessages.value.size}"
        )
        check("SS-7b la copia legacy se borró para no tener dos hilos iguales", legado.load().isEmpty(), "quedan=${legado.load().size}")
        check("SS-7c la migración se anuncia en consola", e7.consoleLogs.value.any { it.message.contains("[MIGRACION]") }, "log presente")
        check(
            "SS-7d el título de la sesión migrada sale del primer mensaje legacy",
            e7.sesiones.value.first().titulo == "nota del hilo viejo",
            e7.sesiones.value.first().titulo
        )
        // SS-3 dejó el runtime sirviendo otro modelo; se reajusta para que lo que se afirme aquí
        // sea el modelo de este turno y no un residuo de la prueba anterior.
        runtime.modeloServido = "qwen-servido:2"
        runBlocking { e7.sendChatMessage("apunte nuevo en la sesión migrada", null, null, null) }
        check(
            "SS-7e un turno nuevo no reescribe el título: sigue siendo el primer mensaje",
            e7.sesiones.value.first().titulo == "nota del hilo viejo" &&
                e7.sesiones.value.first().modelo == "qwen-servido:2",
            "${e7.sesiones.value.first()}"
        )

        println()
        println("=== SS-8: reiniciar el motor restaura sesiones, activa, hilo y modelo ===")
        val e8 = ClawEngine(
            configStore = InMemoryOllamaConfigStore(),
            chatStore = InMemoryChatHistoryStore(),
            sesionesStore = store7
        )
        val sesion8 = store7.listar().first { it.id == e8.sesionActiva.value }
        check("SS-8a las conversaciones sobreviven al reinicio", e8.sesiones.value.size == store7.listar().size && e8.sesiones.value.isNotEmpty(), "${e8.sesiones.value.size}")
        check("SS-8b la sesión activa vuelve a ser la misma", e8.sesionActiva.value == store7.idActiva(), "${e8.sesionActiva.value}")
        check(
            "SS-8c el hilo de la sesión activa se recarga completo",
            e8.chatMessages.value.any { it.text == "nota del hilo viejo" } &&
                e8.chatMessages.value.any { it.text == "apunte nuevo en la sesión migrada" },
            "turnos=${e8.chatMessages.value.size}"
        )
        check(
            "SS-8d el modelo guardado de la sesión sustituye al de fábrica de la config",
            sesion8.modelo == "qwen-servido:2" && e8.ollamaConfig.value.modelName == "qwen-servido:2",
            "config=${e8.ollamaConfig.value.modelName} sesion=${sesion8.modelo}"
        )

        println()
        println("=== SS-9: sin almacén de sesiones el motor sigue exactamente como antes ===")
        val legado9 = InMemoryChatHistoryStore()
        legado9.save(listOf(ChatMessage(id = "u-1", sender = "USER", text = "hilo único", timestamp = "11:00:00")))
        val e9 = ClawEngine(configStore = InMemoryOllamaConfigStore(), chatStore = legado9)
        check("SS-9a sin sesiones no hay índice visible", e9.sesiones.value.isEmpty() && e9.sesionActiva.value == null, "${e9.sesiones.value.size}")
        check("SS-9b el historial legacy se restaura como siempre", e9.chatMessages.value.any { it.text == "hilo único" }, "turnos=${e9.chatMessages.value.size}")
        runBlocking { e9.sendChatMessage("turno en modo legacy", null, null, null) }
        check("SS-9c la escritura sigue yendo al chatStore de antes", legado9.load().any { it.text == "turno en modo legacy" }, "${legado9.load().size}")
        val sinAlmacen = Triple(e9.nuevaSesion(), e9.abrirSesion("x"), e9.borrarSesion("x"))
        check(
            "SS-9d crear, abrir o borrar sesión sin almacén es no-op honesto",
            sinAlmacen == Triple(false, false, false),
            "devolvió $sinAlmacen"
        )
        check("SS-9e el modo legacy no migra ni borra el historial del hilo único", legado9.load().isNotEmpty(), "${legado9.load().size}")

        println()
        println("=== SS-10: migrar desde el blob real no entierra el aviso de registros ilegibles ===")
        android.content.FakePrefsDisk.reset()
        val sepRegistro = Character.toString(1)   // el mismo separador que usa PrefsChatHistoryStore
        fun campoLegacy(valor: String) = java.net.URLEncoder.encode(valor, "UTF-8")
        fun linea(vararg campos: String) = campos.joinToString("|") { campoLegacy(it) }
        val blobCorrupto = listOf(
            linea("h1", "USER", "turno bueno uno", "10:00:00", "", "", "false", ""),
            linea("h2", "JARVIS", "cola truncada", "10:00:01"),
            linea("h3", "MODEL_INFERENCE", "remitente que el motor no lee", "10:00:02"),
            "basura|sin|campos",
            linea("h4", "USER", "turno bueno dos", "10:00:04", "", "", "false", "")
        ).joinToString(sepRegistro)
        android.content.FakePrefsDisk.open("claw_chat_history").edit()
            .putString("mensajes", blobCorrupto).apply()

        val e10 = ClawEngine(
            configStore = InMemoryOllamaConfigStore(),
            chatStore = com.example.clawcode.core.storage.PrefsChatHistoryStore(android.app.Application()),
            sesionesStore = com.example.clawcode.core.storage.PrefsSesionesChatStore(android.app.Application())
        )
        check(
            "SS-10a la migración se lleva los tres turnos legibles (y la semilla se regenera delante)",
            e10.chatMessages.value.filter { it.id != "c-1" }.map { it.id } == listOf("h1", "h2", "h4") &&
                e10.chatMessages.value.first().id == "c-1",
            "ids=${e10.chatMessages.value.map { it.id }}"
        )
        check(
            "SS-10b el motor sigue contando los 2 ilegibles despues de migrar (antes se perdía el aviso)",
            e10.registrosDescartadosHistorial() == 2,
            "descartados=${e10.registrosDescartadosHistorial()}"
        )
        check(
            "SS-10c la primera sesión se titula con el primer turno legible",
            e10.sesiones.value.size == 1 && e10.sesiones.value[0].titulo == "turno bueno uno",
            "${e10.sesiones.value}"
        )
        check(
            "SS-10d el blob legacy ya no existe: no quedan dos copias de la charla",
            com.example.clawcode.core.storage.PrefsChatHistoryStore(android.app.Application()).load().isEmpty(),
            "quedan=${com.example.clawcode.core.storage.PrefsChatHistoryStore(android.app.Application()).load().size}"
        )
        println()
        println("=== SS-11: el mismo aviso, en el modo legacy sin sesiones ===")
        android.content.FakePrefsDisk.open("claw_chat_history").edit()
            .putString("mensajes", blobCorrupto).apply()
        val e11 = ClawEngine(
            configStore = InMemoryOllamaConfigStore(),
            chatStore = com.example.clawcode.core.storage.PrefsChatHistoryStore(android.app.Application())
        )
        check(
            "SS-11a sin almacén de sesiones el hilo único se restaura tal cual (con la semilla delante)",
            e11.chatMessages.value.filter { it.id != "c-1" }.map { it.id } == listOf("h1", "h2", "h4") &&
                e11.chatMessages.value.first().id == "c-1",
            "ids=${e11.chatMessages.value.map { it.id }}"
        )
        check(
            "SS-11b el contador de ilegibles sigue vivo en el modo legacy",
            e11.registrosDescartadosHistorial() == 2,
            "descartados=${e11.registrosDescartadosHistorial()}"
        )
        check(
            "SS-11c el modo legacy no toca el índice de sesiones",
            e11.sesiones.value.isEmpty() && e11.sesionActiva.value == null,
            "sesiones=${e11.sesiones.value.size} activa=${e11.sesionActiva.value}"
        )
        check(
            "SS-11d el blob legacy sobrevive intacto cuando no hay conversaciones",
            com.example.clawcode.core.storage.PrefsChatHistoryStore(android.app.Application()).load().isNotEmpty(),
            "quedan=${com.example.clawcode.core.storage.PrefsChatHistoryStore(android.app.Application()).load().size}"
        )
        println()
        println("=== SS-13: la API key no cruza de host, proveedor o conversación ===")
        val store13 = InMemorySesionesChatStore()
        val engine13 = engineCon(runtime.baseUrl, "modelo-A", store13)
        val id13 = engine13.sesionActiva.value!!
        engine13.updateOllamaConfig(
            runtime.baseUrl, "modelo-A", WEBHOOK, false,
            com.example.clawcode.data.model.OllamaConfig.PROVEEDOR_OLLAMA, "clave-A-ficticia"
        )
        runBlocking { engine13.sendChatMessage("turno del origen A", null, null, null) }
        val sesionA13 = store13.listar().first { it.id == id13 }
        check("SS-13a la sesión A recoge el runtime que realmente respondió",
            sesionA13.hostUrl == runtime.baseUrl && sesionA13.modelo == runtime.modeloServido,
            "host=${sesionA13.hostUrl} modelo=${sesionA13.modelo}")

        engine13.updateOllamaConfig(runtime.baseUrl, "modelo-A-2", WEBHOOK, false)
        check("SS-13b cambiar sólo el modelo conserva la clave del mismo origen",
            engine13.ollamaConfig.value.apiKey == "clave-A-ficticia",
            "clave=${engine13.ollamaConfig.value.apiKey.ifEmpty { "vacía" }}")
        val hostB13 = "http://runtime-b.invalid:11434"
        engine13.updateOllamaConfig(hostB13, "modelo-B", WEBHOOK, false)
        check("SS-13c cambiar de host sin clave explícita retira la credencial anterior",
            engine13.ollamaConfig.value.apiKey.isEmpty(),
            "clave=${engine13.ollamaConfig.value.apiKey.ifEmpty { "vacía" }}")
        engine13.updateOllamaConfig(
            hostB13, "modelo-B", WEBHOOK, false,
            com.example.clawcode.data.model.OllamaConfig.PROVEEDOR_SAGE, "clave-B-ficticia"
        )
        engine13.updateOllamaConfig(
            hostB13, "modelo-B", WEBHOOK, false,
            com.example.clawcode.data.model.OllamaConfig.PROVEEDOR_OLLAMA, null
        )
        check("SS-13d cambiar de proveedor sin clave explícita también la retira",
            engine13.ollamaConfig.value.apiKey.isEmpty(),
            "clave=${engine13.ollamaConfig.value.apiKey.ifEmpty { "vacía" }}")
        engine13.updateOllamaConfig(
            hostB13, "modelo-B", WEBHOOK, false,
            com.example.clawcode.data.model.OllamaConfig.PROVEEDOR_OLLAMA, "clave-B-ficticia"
        )
        val cambioAB13 = engine13.nuevaSesion()
        val abrioA13 = engine13.abrirSesion(id13)
        check("SS-13e abrir la sesión A no reenvía la clave de B al host de A",
            cambioAB13 && abrioA13 && engine13.ollamaConfig.value.hostUrl == runtime.baseUrl &&
                engine13.ollamaConfig.value.apiKey.isEmpty(),
            "host=${engine13.ollamaConfig.value.hostUrl} clave=${engine13.ollamaConfig.value.apiKey.ifEmpty { "vacía" }}")

        println()
        println("=== SS-14: un turno fallido no reescribe el runtime de la sesión ===")
        val runtime14 = RuntimeFalso("modelo-estable:3")
        val store14 = InMemorySesionesChatStore()
        val engine14 = engineCon(runtime14.baseUrl, "modelo-estable:3", store14)
        val id14 = engine14.sesionActiva.value!!
        runBlocking { engine14.sendChatMessage("turno servido antes de la caída", null, null, null) }
        val antes14 = store14.listar().first { it.id == id14 }
        val hostMuerto14 = runtime14.baseUrl
        runtime14.stop()
        engine14.updateOllamaConfig(
            hostMuerto14, "modelo-caido", WEBHOOK, false,
            com.example.clawcode.data.model.OllamaConfig.PROVEEDOR_SAGE, null
        )
        runBlocking { engine14.sendChatMessage("turno que debe fallar", null, null, null) }
        val despues14 = store14.listar().first { it.id == id14 }
        check("SS-14a el fallo conserva modelo, host y proveedor del último turno servido",
            despues14.modelo == antes14.modelo && despues14.hostUrl == antes14.hostUrl &&
                despues14.proveedor == antes14.proveedor,
            "antes=${antes14.modelo}|${antes14.hostUrl}|${antes14.proveedor} " +
                "después=${despues14.modelo}|${despues14.hostUrl}|${despues14.proveedor}")
        check("SS-14b la configuración global caída no se sustituye por la sesión anterior",
            engine14.ollamaConfig.value.hostUrl == hostMuerto14 &&
                engine14.ollamaConfig.value.modelName == "modelo-caido" &&
                engine14.ollamaConfig.value.proveedor == com.example.clawcode.data.model.OllamaConfig.PROVEEDOR_SAGE,
            "host=${engine14.ollamaConfig.value.hostUrl} modelo=${engine14.ollamaConfig.value.modelName}")
        check("SS-14c el chat declara el fallo y no vende una respuesta del modelo",
            turnoJarvis(engine14).contains("[Runtime local sin respuesta]") &&
                !engine14.ollamaConfig.value.isConnected,
            turnoJarvis(engine14).take(160))

        println()
        println("=== SS-15: la auto-resolución fija el modelo servido y sus métricas ===")
        runtime.modeloServido = "modelo-resuelto:1"
        runtime.modeloRechazado = "modelo-inexistente:0"
        val store15 = InMemorySesionesChatStore()
        val configStore15 = InMemoryOllamaConfigStore()
        val engine15 = ClawEngine(configStore = configStore15, sesionesStore = store15)
        engine15.updateOllamaConfig(runtime.baseUrl, "modelo-inexistente:0", WEBHOOK, false)
        val promptsAntes15 = runtime.prompts.size
        runBlocking { engine15.sendChatMessage("resuelve el modelo una vez", null, null, null) }
        val prompts15 = runtime.prompts.drop(promptsAntes15)
        check("SS-15a el motor reintenta exactamente una vez con el modelo disponible",
            prompts15.size == 2 && prompts15[0].contains("\"model\":\"modelo-inexistente:0\"") &&
                prompts15[1].contains("\"model\":\"modelo-resuelto:1\""),
            "peticiones=${prompts15.size} modelos=${prompts15.map { it.substringAfter("\"model\":\"").substringBefore('"') }}")
        check("SS-15b la configuración y el disco recuerdan el modelo resuelto",
            engine15.ollamaConfig.value.modelName == "modelo-resuelto:1" &&
                configStore15.load()?.modelName == "modelo-resuelto:1",
            "memoria=${engine15.ollamaConfig.value.modelName} disco=${configStore15.load()?.modelName}")
        check("SS-15c el runtime queda conectado y conserva los tokens/s del reintento",
            engine15.ollamaConfig.value.isConnected && engine15.hardwareTelemetry.value.tokensPerSecond == 40f,
            "conectada=${engine15.ollamaConfig.value.isConnected} tps=${engine15.hardwareTelemetry.value.tokensPerSecond}")
        val sesion15 = store15.listar().first { it.id == engine15.sesionActiva.value }
        check("SS-15d la sesión guarda el modelo que respondió, no el inexistente",
            sesion15.modelo == "modelo-resuelto:1" && sesion15.hostUrl == runtime.baseUrl,
            "modelo=${sesion15.modelo} host=${sesion15.hostUrl}")
        check("SS-15e el éxito del reintento no deja un log falso de reserva",
            engine15.consoleLogs.value.none { it.message.contains("[MODEL_INFERENCE_FALLBACK]") },
            "fallbacks=${engine15.consoleLogs.value.count { it.message.contains("[MODEL_INFERENCE_FALLBACK]") }}")
        runtime.modeloRechazado = null

        println()
        println("=== SS-16: la sonda no filtra credenciales a un host aún no guardado ===")
        verificarSondaCredenciales()

        println()
        println("=== SS-17: una sonda tardía no sobrescribe el runtime actual ===")
        verificarSondaTardia()

        android.content.FakePrefsDisk.reset()
    } finally {
        runtime.stop()
    }

    // Invariante de fuente, nacido de una medicion en el Vivo el 18-10: una sesion migrada con 15
    // turnos se anunciaba como "sin turnos" porque la etiqueta se decide por el MODELO guardado.
    val posiblesCajon = listOf(
        "../../app/src/main/java/com/example/clawcode/MainActivity.kt",
        "../app-claw-main/app/src/main/java/com/example/clawcode/MainActivity.kt",
        "app-claw-main/app/src/main/java/com/example/clawcode/MainActivity.kt"
    )
    val cajon = posiblesCajon.map { java.io.File(it) }.firstOrNull { it.isFile }
    if (cajon == null) {
        check("SS-12 se localiza la fuente del cajon", false, "ninguna ruta de MainActivity.kt existe")
    } else {
        val src = cajon.readText().lines().joinToString("\n") { it.substringBefore("//") }
        check("SS-12 el cajon no anuncia 'sin turnos' por no tener modelo registrado",
            !src.contains("\"sin turnos\"") && src.contains("\"sin modelo\""),
            "sin_turnos=${src.contains("\"sin turnos\"")} sin_modelo=${src.contains("\"sin modelo\"")}")
    }

    println()
    println(if (failures == 0) "RESULTADO SESIONES: 0 FAIL" else "RESULTADO SESIONES: $failures FAIL")
    if (failures > 0) kotlin.system.exitProcess(1)
}
