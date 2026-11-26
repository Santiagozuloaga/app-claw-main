package verify

import android.content.Context
import com.example.clawcode.core.storage.InMemoryOllamaConfigStore
import com.example.clawcode.engine.ClawEngine
import com.example.clawcode.engine.MobileActionEngine
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

private var failures = 0

private fun check(nombre: String, condicion: Boolean, detalle: String) {
    if (condicion) println("  PASS  $nombre -> $detalle")
    else { failures++; println("  FAIL  $nombre -> $detalle") }
}

private val json = Json { ignoreUnknownKeys = true }
private const val MODELO = "modelo-contexto:1"

private fun tokensAproximados(texto: String): Int =
    if (texto.isEmpty()) 0 else (texto.length + 3) / 4

private class ServidorDeContexto {
    val peticiones = CopyOnWriteArrayList<String>()

    val servidor: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/chat") { intercambio ->
            peticiones += intercambio.requestBody.readBytes().decodeToString()
            responder(
                intercambio,
                """{"model":"$MODELO","message":{"role":"assistant","content":"RESPUESTA_DE_PRUEBA"},"done":true,"done_reason":"stop","prompt_eval_count":20,"prompt_eval_duration":100000000,"eval_count":5,"eval_duration":250000000}"""
            )
        }
        createContext("/api/tags") { intercambio ->
            responder(
                intercambio,
                """{"models":[{"name":"$MODELO","model":"$MODELO","size":1200000000,"details":{"quantization_level":"Q4_K_M","context_length":8192},"capabilities":["completion"]}]}"""
            )
        }
        createContext("/api/ps") { intercambio ->
            responder(
                intercambio,
                """{"models":[{"name":"$MODELO","model":"$MODELO","size":1200000000,"size_vram":0,"context_length":8192,"details":{"quantization_level":"Q4_K_M"}}]}"""
            )
        }
        start()
    }

    val url: String get() = "http://127.0.0.1:${servidor.address.port}"
    fun detener() = servidor.stop(0)

    private fun responder(intercambio: HttpExchange, cuerpo: String) {
        val bytes = cuerpo.toByteArray()
        intercambio.responseHeaders.add("Content-Type", "application/json")
        intercambio.sendResponseHeaders(200, bytes.size.toLong())
        intercambio.responseBody.use { it.write(bytes) }
    }
}

private fun mensaje(texto: String, tamanoAproximado: Int): String =
    "$texto ${"x".repeat(tamanoAproximado)}"

private fun analizar(payload: String): AnalisisContexto {
    val raiz = json.parseToJsonElement(payload).jsonObject
    val mensajes = raiz["messages"]?.jsonArray.orEmpty().map {
        val objeto = it.jsonObject
        (objeto["role"]?.jsonPrimitive?.contentOrNull.orEmpty()) to
            (objeto["content"]?.jsonPrimitive?.contentOrNull.orEmpty())
    }
    val opciones = raiz["options"]?.jsonObject
    return AnalisisContexto(
        mensajes = mensajes,
        contextTokens = opciones?.get("num_ctx")?.jsonPrimitive?.intOrNull ?: 0,
        generatedTokens = opciones?.get("num_predict")?.jsonPrimitive?.intOrNull ?: 0,
        estimatedTokens = mensajes.sumOf { (role, contenido) ->
            tokensAproximados(role) + tokensAproximados(contenido)
        } + (opciones?.get("num_predict")?.jsonPrimitive?.intOrNull ?: 0)
    )
}

private data class AnalisisContexto(
    val mensajes: List<Pair<String, String>>,
    val contextTokens: Int,
    val generatedTokens: Int,
    val estimatedTokens: Int
)

fun main() = runBlocking {
    val servidor = ServidorDeContexto()
    try {
        println("=== CB-1: el primer turno usa un presupuesto conservador y luego el contexto medido ===")
        val motor = ClawEngine(configStore = InMemoryOllamaConfigStore())
        motor.updateOllamaConfig(servidor.url, MODELO, "https://api.openclaw.io/v1/whatsapp/webhook", false)
        val accion = MobileActionEngine(Context())
        val mensajesGrandes = (1..12).map { i ->
            mensaje("mensaje de contexto numero $i con contenido largo para forzar el recorte", 12_000)
        }
        mensajesGrandes.forEach { motor.sendChatMessage(it, null, null, accion) }

        check("CB-1a el runtime sin medir recibe el fallback declarado de 4096",
            analizar(servidor.peticiones.first()).contextTokens == 4096,
            "contexto=${analizar(servidor.peticiones.first()).contextTokens}")
        check("CB-1b tras leer /api/ps el runtime recibe su contexto real de 8192",
            analizar(servidor.peticiones.last()).contextTokens == 8192,
            "contexto=${analizar(servidor.peticiones.last()).contextTokens}")

        println()
        println("=== CB-2: el presupuesto recorta turnos completos, no deja pasar el historial entero ===")
        val ultimo = analizar(servidor.peticiones.last())
        val turnosAlModelo = ultimo.mensajes.count { it.first != "system" }
        check("CB-2a el historial enviado cabe dentro del presupuesto estimado",
            ultimo.estimatedTokens <= ultimo.contextTokens,
            "estimados=${ultimo.estimatedTokens} num_ctx=${ultimo.contextTokens}")
        check("CB-2b se descartaron turnos viejos tras acumular contexto",
            motor.consoleLogs.value.any { it.message.contains("[RECORTADO]") } && turnosAlModelo < mensajesGrandes.size,
            "turnos_en_payload=$turnosAlModelo mensajes=${mensajesGrandes.size}")
        check("CB-2c el turno actual sigue llegando al modelo",
            ultimo.mensajes.last().first == "user" && ultimo.mensajes.last().second.contains("mensaje de contexto numero 12"),
            ultimo.mensajes.last().second.take(100))
        check("CB-2d el registro distingue que la cuenta es una estimación",
            motor.consoleLogs.value.last { it.message.contains("[RECORTADO]") }.message.contains("estimada"),
            motor.consoleLogs.value.last { it.message.contains("[RECORTADO]") }.message.take(180))

        println()
        println("=== CB-3: la generación nunca se infla por encima del presupuesto ===")
        val analisisConPocos = analizar(servidor.peticiones.first())
        check("CB-3a num_predict no excede el espacio disponible",
            analisisConPocos.generatedTokens in 64..512 &&
                analisisConPocos.estimatedTokens <= analisisConPocos.contextTokens,
            "num_predict=${analisisConPocos.generatedTokens} total=${analisisConPocos.estimatedTokens} contexto=${analisisConPocos.contextTokens}")
    } finally {
        servidor.detener()
    }

    println()
    if (failures == 0) println("RESULTADO PRESUPUESTO: 0 FAIL")
    else println("RESULTADO PRESUPUESTO: $failures FAIL")
    if (failures != 0) kotlin.system.exitProcess(1)
}