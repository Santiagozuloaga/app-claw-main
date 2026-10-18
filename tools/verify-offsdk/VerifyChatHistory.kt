package verify

import android.app.Application
import android.content.Context
import android.content.FakePrefsDisk
import com.example.clawcode.core.storage.InMemoryOllamaConfigStore
import com.example.clawcode.core.storage.InMemoryChatHistoryStore
import com.example.clawcode.core.storage.PrefsChatHistoryStore
import com.example.clawcode.data.model.ChatMessage
import com.example.clawcode.engine.ClawEngine
import com.example.clawcode.engine.MobileActionEngine
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * El historial del chat sólo vivía en memoria: al morir el proceso se perdía la conversación y el
 * turno siguiente llegaba sin contexto. Se guarda en SharedPreferences (sin base de datos) y aquí
 * se comprueba que sobrevive al reinicio, que no duplica la semilla y que textos con el separador
 * interno, `|`, saltos de línea o emojis vuelven intactos.
 */

private var failures = 0

private fun check(name: String, condition: Boolean, detail: String) {
    if (condition) println("  PASS  $name -> $detail")
    else { failures++; println("  FAIL  $name -> $detail") }
}

private const val WEBHOOK = "https://api.openclaw.io/v1/whatsapp/webhook"
private const val MODELO = "modelodepega:1"
private const val RESPUESTA = "RESPUESTA_DEL_MODELO_LOCAL"

// Fragmento estable del saludo que construye ClawEngine.initialChatMessages(): sirve para
// distinguir "la semilla de esta build" de la que dejó un build anterior en el disco, sin
// depender del nombre del modelo (la config se aplica despues de construir el motor).
private const val SEMILLA_ACTUAL = "Cada mensaje se envía al runtime configurado"

private class HistoryOllama {
    val peticiones = mutableListOf<String>()

    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/chat") { exchange ->
            synchronized(peticiones) { peticiones.add(exchange.requestBody.readBytes().decodeToString()) }
            respond(exchange, """{"model":"$MODELO","message":{"role":"assistant","content":"$RESPUESTA"},""" +
                    """"done":true,"done_reason":"stop","prompt_eval_count":12,"eval_count":4,"eval_duration":80000000}""")
        }
        createContext("/api/tags") { exchange ->
            respond(exchange, """{"models":[{"name":"$MODELO","size":1200000000,"capabilities":["completion"]}]}""")
        }
        createContext("/api/ps") { exchange -> respond(exchange, """{"models":[]}""") }
        executor = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
            Thread(r).apply { isDaemon = true }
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

private fun engineCon(historyStore: com.example.clawcode.core.storage.ChatHistoryStore, host: String): ClawEngine {
    val engine = ClawEngine(configStore = InMemoryOllamaConfigStore(), chatStore = historyStore)
    engine.updateOllamaConfig(host, MODELO, WEBHOOK, false)
    return engine
}

fun main() = runBlocking {
    val fake = HistoryOllama()

    println("=== HC-1: el turno vuelve después de reiniciar la app ===")
    val store = InMemoryChatHistoryStore()
    val motorA = engineCon(store, fake.baseUrl)
    val sinSemilla = motorA.chatMessages.value.filter { it.sender == "USER" }.size
    motorA.sendChatMessage("hola", null, null, MobileActionEngine(Context()))
    delay(120)
    val guardadoA = store.load()
    check("el turno queda persistido al cerrar el turno",
        guardadoA.any { it.sender == "USER" && it.text == "hola" } &&
                guardadoA.any { it.sender == "JARVIS" && it.text == RESPUESTA },
        "guardados=${guardadoA.size}")

    val motorB = engineCon(store, fake.baseUrl)
    check("al reiniciar aparece el mismo historial, con una unica semilla delante",
        motorB.chatMessages.value.filter { it.id != "c-1" }.map { it.id to it.text } ==
                guardadoA.map { it.id to it.text },
        "restaurados=${motorB.chatMessages.value.size} guardados=${guardadoA.size}")
    check("la semilla no se duplica y es la que genera esta build",
        motorB.chatMessages.value.count { it.id == "c-1" } == 1 &&
                motorB.chatMessages.value.first { it.id == "c-1" }.text.contains(SEMILLA_ACTUAL),
        "semillas=${motorB.chatMessages.value.count { it.id == "c-1" }}")
    check("el disco no guarda la semilla: es interfaz, no un turno del usuario",
        guardadoA.none { it.id == "c-1" }, "ids_en_disco=${guardadoA.map { it.id }}")

    println()
    println("=== HC-2: el segundo turno no reaparece dos veces ===")
    motorB.sendChatMessage("segundo", null, null, MobileActionEngine(Context()))
    delay(120)
    val guardadoB = store.load()
    check("el historial crece de a dos mensajes por turno",
        guardadoB.count { it.text == "segundo" } == 1 && guardadoB.count { it.text == "hola" } == 1,
        "total=${guardadoB.size}")
    val motorC = engineCon(store, fake.baseUrl)
    check("otro motor con el mismo store reconstruye el orden exacto",
        motorC.chatMessages.value.filter { it.id != "c-1" }.map { it.sender to it.text } ==
                guardadoB.map { it.sender to it.text },
        "pares=${motorC.chatMessages.value.size}")
    val historialAlModelo = fake.peticiones.last()
    check("el turno enviado al modelo trae el historial restaurado, no vacío",
        historialAlModelo.contains("hola") && historialAlModelo.contains("segundo"),
        "chars=${historialAlModelo.length}")

    println()
    println("=== HC-3: SharedPreferences reales y textos con separadores/emojis ===")
    FakePrefsDisk.reset()
    val appContext = Application()
    val prefsStore = PrefsChatHistoryStore(appContext)
    val hostiles = listOf(
        ChatMessage(id = "x1", sender = "USER", text = "tubería | separador \u0001 y \u0002", timestamp = "10:00:00"),
        ChatMessage(id = "x2", sender = "JARVIS", text = "línea1\nlínea2 ñoño 😀 %42 + &", timestamp = "10:00:01",
            attachedFile = "foto | 100%.png", isActionExecuted = true, actionExecutedName = "abrir_app"),
        ChatMessage(id = "x3", sender = "USER", text = "", timestamp = "10:00:02")
    )
    prefsStore.save(hostiles)
    val leidoOtroContexto = PrefsChatHistoryStore(Application()).load()
    check("el texto hostil sobrevive el ida y vuelta en SharedPreferences",
        leidoOtroContexto == hostiles, "leídos=${leidoOtroContexto.size}")
    check("un texto vacío no se confunde con el separador de campos",
        leidoOtroContexto.lastOrNull()?.text == "" && leidoOtroContexto.size == 3,
        "ultimo='${leidoOtroContexto.lastOrNull()?.text}'")

    println()
    println("=== HC-4: el archivo no crece sin límite ===")
    val muchos = (1..120).map { ChatMessage(id = "m$it", sender = "USER", text = "mensaje $it", timestamp = "10:00:0$it") }
    prefsStore.save(muchos)
    val recortado = PrefsChatHistoryStore(Application()).load()
    check("sólo se conservan los últimos 60 mensajes", recortado.size == 60, "conservados=${recortado.size}")
    check("se conservan los más recientes y en orden",
        recortado.first().text == "mensaje 61" && recortado.last().text == "mensaje 120",
        "primero=${recortado.first().text} ultimo=${recortado.last().text}")

    println()
    println("=== HC-5: un historial corrupto no puede descartarse en silencio ===")
    // `load()` usaba mapNotNull y exigía los 8 campos: cualquier otro caso (cola truncada porque el
    // proceso murió en mitad del apply(), un blob de otra versión, un remitente que el motor filtra)
    // se convertía en una lista más corta sin ningún aviso, indistinguible de «aquí no había nada».
    FakePrefsDisk.reset()
    fun campo(valor: String) = java.net.URLEncoder.encode(valor, "UTF-8")
    fun linea(vararg campos: String) = campos.joinToString("|") { campo(it) }
    val blobCorrupto = listOf(
        linea("h1", "USER", "turno bueno uno", "10:00:00", "", "", "false", ""),
        // Cola truncada: sólo los 4 campos obligatorios. Antes se tiraba entero.
        linea("h2", "JARVIS", "turno con cola cortada", "10:00:01"),
        linea("h3", "MODEL_INFERENCE", "remitente que el motor no lee", "10:00:02", "", "", "false", ""),
        "basura|sin|campos",
        linea("h4", "USER", "turno bueno dos", "10:00:04", "", "", "false", "")
    ).joinToString("\u0001")
    FakePrefsDisk.open("claw_chat_history").edit().putString("mensajes", blobCorrupto).apply()

    val storeCorrupto = PrefsChatHistoryStore(Application())
    check("antes de la primera lectura el contador no afirma nada",
        storeCorrupto.registrosDescartados() == 0, "descartados=${storeCorrupto.registrosDescartados()}")
    val leidoCorrupto = storeCorrupto.load()
    check("se recuperan los turnos decodificables, incluida la cola truncada",
        leidoCorrupto.map { it.id } == listOf("h1", "h2", "h4"), "ids=${leidoCorrupto.map { it.id }}")
    check("el turno con la cola cortada vuelve con texto y remitente intactos",
        leidoCorrupto.firstOrNull { it.id == "h2" }?.text == "turno con cola cortada",
        "texto='${leidoCorrupto.firstOrNull { it.id == "h2" }?.text}'")
    check("lo descartado se COUNTA: 2 registros (basura + remitente filtrado)",
        storeCorrupto.registrosDescartados() == 2, "descartados=${storeCorrupto.registrosDescartados()}")

    FakePrefsDisk.reset()
    val storeLimpio = PrefsChatHistoryStore(Application())
    storeLimpio.save(listOf(
        ChatMessage(id = "l1", sender = "USER", text = "unico turno", timestamp = "11:00:00")
    ))
    val releidoLimpio = storeLimpio.load()
    check("con un blob escrito por el propio store no se descarta nada",
        releidoLimpio.size == 1 && storeLimpio.registrosDescartados() == 0,
        "leidos=${releidoLimpio.size} descartados=${storeLimpio.registrosDescartados()}")

    println()
    println("=== HC-6: el límite de 60 cuenta sólo turnos que se vuelven a leer ===")
    FakePrefsDisk.reset()
    val mezclado = (1..100).map { i ->
        if (i % 2 == 1) ChatMessage(id = "u$i", sender = "USER", text = "turno $i", timestamp = "12:00:00")
        else ChatMessage(id = "s$i", sender = "MODEL_INFERENCE", text = "ruido $i", timestamp = "12:00:00")
    }
    val storeCap = PrefsChatHistoryStore(Application())
    storeCap.save(mezclado)
    val leidoCap = PrefsChatHistoryStore(Application()).load()
    check("los 50 turnos recuperables sobreviven (antes el recorte se lo comía el ruido)",
        leidoCap.size == 50 && leidoCap.all { it.sender == "USER" },
        "tamano=${leidoCap.size} remitentes=${leidoCap.map { it.sender }.distinct()}")
    check("el límite se aplica a lo recuperable: el primer id conservado es u1",
        leidoCap.first().id == "u1" && leidoCap.last().id == "u99",
        "primero=${leidoCap.first().id} ultimo=${leidoCap.last().id}")

    println()
    println("=== HC-7: el aviso de descartes llega a la consola del usuario ===")
    FakePrefsDisk.reset()
    FakePrefsDisk.open("claw_chat_history").edit().putString("mensajes", blobCorrupto).apply()
    val vmHistorial = com.example.clawcode.viewmodel.ClawViewModel(Application())
    check("el constructor del motor cargó el historial y quedó constancia del daño",
        vmHistorial.engine.chatMessages.value.filter { it.id != "c-1" }.map { it.id } ==
                listOf("h1", "h2", "h4"),
        "ids=${vmHistorial.engine.chatMessages.value.map { it.id }}")
    // Se lee el StateFlow del motor, no el espejo `stateIn(WhileSubscribed)` del ViewModel: sin un
    // colector suscrito el espejo conserva su valor inicial y el assert sería falso por accidente.
    val logsConsola = vmHistorial.engine.consoleLogs.value
    val lineaConsola = logsConsola.firstOrNull { it.sender == "HISTORY_LOAD" }
    check("la consola dice cuántos registros se perdieron, no que el chat está vacío",
        lineaConsola?.message?.contains("2 registro") == true, "log=${lineaConsola?.message?.take(140)}")
    check("el aviso no se inventa: sólo sale si hubo descartes reales",
        logsConsola.count { it.sender == "HISTORY_LOAD" } == 1,
        "lineas=${logsConsola.count { it.sender == "HISTORY_LOAD" }}")

    println()
    println("=== HC-8: la semilla almacenada por un build anterior no sobrevive a la restauracion ===")
    // Reproduccion exacta de lo medido en el Vivo el 18-10: el blob guardado arrancaba con un c-1
    // que prometia 'qwen3.5:custom-claw en http://10.0.2.2:11434', un runtime que aquella build ya
    // no tenia configurado. El texto viejo se re-leia turno tras turno para siempre.
    val discoRancio = InMemoryChatHistoryStore()
    discoRancio.save(listOf(
        ChatMessage(id = "c-1", sender = "JARVIS", timestamp = "17:45",
            text = "Este chat responde con inferencia REAL contra el runtime local configurado: " +
                    "qwen3.5:custom-claw en http://10.0.2.2:11434."),
        ChatMessage(id = "u-9", sender = "USER", timestamp = "18:00", text = "turno real"),
        ChatMessage(id = "j-9", sender = "JARVIS", timestamp = "18:00", text = RESPUESTA)
    ))
    val motorRancio = engineCon(discoRancio, fake.baseUrl)
    val visible = motorRancio.chatMessages.value
    // Se compara por redaccion, no por host: 'http://10.0.2.2:11434' y 'qwen3.5:custom-claw' son
    // los valores de fabrica de OllamaConfig, asi que la semilla de HOY tambien puede citarlos.
    check("la semilla rancia no se muestra",
        visible.none { it.text.contains("Este chat responde con inferencia REAL") },
        "todos=${visible.map { it.id + ":" + it.text.take(26) }}")
    check("queda un unico c-1, el de esta build, y va delante",
        visible.count { it.id == "c-1" } == 1 && visible.first().id == "c-1" &&
                visible.first { it.id == "c-1" }.text.contains(SEMILLA_ACTUAL),
        "c-1=${visible.count { it.id == "c-1" }}")
    check("los turnos reales del usuario no se tocan",
        visible.any { it.text == "turno real" } && visible.any { it.text == RESPUESTA },
        "total=${visible.size}")
    motorRancio.sendChatMessage("otro", null, null, MobileActionEngine(Context()))
    delay(120)
    check("y el siguiente turno vuelve a persistirse sin la semilla dentro",
        discoRancio.load().none { it.id == "c-1" || it.text.contains("10.0.2.2") },
        "ids=${discoRancio.load().map { it.id }}")

    println()
    println("=== HC-9: el saludo es interfaz y no entra en el historial que ve el modelo ===")
    // La semilla nombra modelo y host. Si viajara en el historial, el modelo leería como
    // conversación propia una linea que nadie dijo, y con un modelo equivocado.
    check("ninguna petición al modelo contiene el saludo",
        fake.peticiones.none { it.contains("Hola, soy JARVIS") },
        "peticiones=${fake.peticiones.size}")
    check("pero el filtro no se pasa de listo: el turno real sí llega",
        fake.peticiones.last().contains("otro") && fake.peticiones.last().contains("turno real"),
        "ultima=${fake.peticiones.last().take(120)}")

    FakePrefsDisk.reset()
    fake.stop()
    println()
    if (failures == 0) println("TODAS LAS PRUEBAS PASARON") else println("$failures PRUEBAS FALLARON")
    if (failures != 0) kotlin.system.exitProcess(1)
}
