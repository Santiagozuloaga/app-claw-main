package verify

import android.content.Context
import com.example.clawcode.engine.ClawEngine
import com.example.clawcode.engine.MobileActionEngine
import kotlinx.coroutines.runBlocking

private var failures = 0

private fun check(name: String, condition: Boolean, detail: String) {
    if (condition) println("  PASS  $name -> $detail")
    else { failures++; println("  FAIL  $name -> $detail") }
}

private const val HOST = "http://127.0.0.1:11434"
private const val WEBHOOK = "https://api.openclaw.io/v1/whatsapp/webhook"
private const val FALLBACK_MARK = "[Runtime local sin respuesta]"

private fun lastJarvis(engine: ClawEngine) =
    engine.chatMessages.value.lastOrNull { it.sender == "JARVIS" }?.text.orEmpty()

private fun logsContaining(engine: ClawEngine, needle: String) =
    engine.consoleLogs.value.filter { it.message.contains(needle) }

private fun respuestaInferenciaReal(reply: String, generados: Int): Boolean =
    generados == 1 && reply.isNotBlank() && !reply.contains(FALLBACK_MARK)

private fun send(engine: ClawEngine, text: String) =
    kotlinx.coroutines.runBlocking { engine.sendChatMessage(text, null, null, MobileActionEngine(Context())) }

fun main() {
    println("=== E2E-0: una respuesta estática nunca cuenta como inferencia real ===")
    check("acepta exactamente una generación real sin reserva",
        respuestaInferenciaReal("MAR", 1), "generados=1 reserva=false")
    check("rechaza la reserva estática aunque exista un log de generación",
        !respuestaInferenciaReal("respuesta $FALLBACK_MARK", 1), "generados=1 reserva=true")
    check("rechaza una respuesta sin log de generación",
        !respuestaInferenciaReal("MAR", 0), "generados=0 reserva=false")
    check("rechaza más de una generación para el mismo turno",
        !respuestaInferenciaReal("MAR", 2), "generados=2 reserva=false")
    check("rechaza una respuesta vacía aunque exista un log de generación",
        !respuestaInferenciaReal("", 1), "generados=1 texto_vacío=true")
    check("rechaza una respuesta compuesta sólo por espacios",
        !respuestaInferenciaReal("   ", 1), "generados=1 texto_sólo_espacios=true")

    val liveModel = runBlocking { primerModeloLocal() }
    println("=== E2E-1: auto-resolución cuando el modelo configurado NO existe ===")
    if (liveModel == null) {
        omitirLive("E2E-1", "sin Ollama real en $HOST")
    } else runBlocking {
        val engine = ClawEngine()
        check("modelo por defecto de la app no existe en el servidor",
            engine.ollamaConfig.value.modelName == "qwen3.5:custom-claw",
            engine.ollamaConfig.value.modelName)
        // El hostUrl por defecto de la app es 127.0.0.1 (el runtime en el propio dispositivo,
        // vía adb reverse en un teléfono real). Aquí se apunta al mismo servidor en localhost.
        engine.updateOllamaConfig(HOST, "qwen3.5:custom-claw", WEBHOOK, false)

        val tpsBefore = engine.hardwareTelemetry.value.tokensPerSecond
        send(engine, "Cuantos planetas tiene el sistema solar? Responde en una sola frase.")

        val reply = lastJarvis(engine)
        println("    ---- RESPUESTA DEL CHAT ----")
        println("    $reply")
        println("    ----------------------------")

        check("el chat produjo respuesta JARVIS", reply.isNotBlank(), "len=${reply.length}")
        check("NO es la plantilla simulada antigua",
            !reply.contains("Comprendido. He procesado tu solicitud"), "sin plantilla")
        check("auto-resolución de modelo activada",
            logsContaining(engine, "[MODEL_AUTORESOLVED]").isNotEmpty(),
            logsContaining(engine, "[MODEL_AUTORESOLVED]").firstOrNull()?.message?.take(160) ?: "ninguno")
        check("inferencia REAL registrada en consola",
            logsContaining(engine, "Inferencia REAL vía Ollama").isNotEmpty(),
            logsContaining(engine, "Inferencia REAL vía Ollama").firstOrNull()?.message?.take(200) ?: "ninguno")
        check("ollamaConfig.isConnected = true (real, no hardcodeado)",
            engine.ollamaConfig.value.isConnected, "isConnected=${engine.ollamaConfig.value.isConnected}")
        val tpsAfter = engine.hardwareTelemetry.value.tokensPerSecond
        check("telemetría t/s sustituida por la medición real (no el 42.8 de fábrica)",
            tpsAfter != tpsBefore && tpsAfter > 0f, "antes=$tpsBefore despues=$tpsAfter")
        check("latencia real registrada (no el '140ms' inventado)",
            logsContaining(engine, "Inferencia REAL vía Ollama")
                .firstOrNull()?.message?.contains("latencia=") == true,
            logsContaining(engine, "Inferencia REAL vía Ollama").firstOrNull()?.message.orEmpty())
    }

    println()
    println("=== E2E-1b: config de fábrica -> el host local responde y el modelo se auto-resuelve ===")
    if (liveModel == null) {
        omitirLive("E2E-1b", "sin Ollama real en $HOST")
    } else runBlocking {
        // Configuración tal y como viene la app: host de fábrica + modelo inexistente.
        val store = com.example.clawcode.core.storage.InMemoryOllamaConfigStore()
        val engine = ClawEngine(configStore = store)
        check("config de fábrica intacta antes de enviar",
            engine.ollamaConfig.value.hostUrl == "http://127.0.0.1:11434" &&
                    engine.ollamaConfig.value.modelName == "qwen3.5:custom-claw",
            "${engine.ollamaConfig.value.hostUrl} | ${engine.ollamaConfig.value.modelName}")

        send(engine, "Di la palabra DESCUBIERTO y nada mas.")
        val reply = lastJarvis(engine)
        println("    ---- RESPUESTA SIN CONFIGURAR NADA ----")
        println("    $reply")

        check("no hace falta descubrir host: el de fábrica ya es el del propio teléfono",
            logsContaining(engine, "[HOST_AUTORESOLVED]").isEmpty(),
            logsContaining(engine, "[HOST_AUTORESOLVED]").firstOrNull()?.message?.take(180) ?: "ninguno")
        check("auto-resolución de modelo activada (el modelo de fábrica no existe)",
            logsContaining(engine, "[MODEL_AUTORESOLVED]").isNotEmpty(),
            logsContaining(engine, "[MODEL_AUTORESOLVED]").firstOrNull()?.message?.take(180) ?: "ninguno")
        check("el chat responde con inferencia REAL usando la config de fábrica",
            reply.isNotBlank() && !reply.contains("Comprendido. He procesado tu solicitud"), "len=${reply.length}")
        check("inferencia REAL registrada",
            logsContaining(engine, "Inferencia REAL vía Ollama").isNotEmpty(),
            logsContaining(engine, "Inferencia REAL vía Ollama").firstOrNull()?.message?.take(190) ?: "ninguno")
        check("el host de fábrica se conserva",
            engine.ollamaConfig.value.hostUrl == "http://127.0.0.1:11434",
            engine.ollamaConfig.value.hostUrl)
        check("modelo real adoptado en la config",
            engine.ollamaConfig.value.modelName == liveModel,
            engine.ollamaConfig.value.modelName)
        check("config resuelta persistida (no se repite en cada mensaje)",
            store.load()?.hostUrl == "http://127.0.0.1:11434" &&
                    store.load()?.modelName == liveModel,
            "${store.load()?.hostUrl} | ${store.load()?.modelName}")

        send(engine, "Di la palabra SEGUNDA y nada mas.")
        check("el segundo mensaje ya no vuelve a auto-resolver",
            logsContaining(engine, "[MODEL_AUTORESOLVED]").size == 1,
            "veces=${logsContaining(engine, "[MODEL_AUTORESOLVED]").size}")
    }

    println()
    println("=== E2E-1b2: host que NO es el de fábrica -> no se reescribe, se avisa ===")
    runBlocking {
        // El alias del emulador ya no es el host de fábrica: si el usuario (o una configuración
        // vieja) lo deja puesto, el motor NO lo cambia por su cuenta y explica por qué no responde.
        val store = com.example.clawcode.core.storage.InMemoryOllamaConfigStore()
        val engine = ClawEngine(configStore = store)
        engine.updateOllamaConfig("http://10.0.2.2:11434", "qwen2.5:0.5b", WEBHOOK, false)

        send(engine, "Di la palabra EMULADOR y nada mas.")
        val reply = lastJarvis(engine)
        check("el host que no es el de fábrica no se toca",
            engine.ollamaConfig.value.hostUrl == "http://10.0.2.2:11434",
            engine.ollamaConfig.value.hostUrl)
        check("no se anuncia ningún descubrimiento de host",
            logsContaining(engine, "[HOST_AUTORESOLVED]").isEmpty(), "ninguno")
        check("el chat explica que ese host sólo existe en el emulador",
            reply.contains("emulador") && reply.contains("127.0.0.1:11434"),
            reply.lineSequence().lastOrNull { it.contains("emulador") }?.take(150).orEmpty())
    }

    println()
    println("=== E2E-1c: host elegido por el usuario nunca se sobrescribe ===")
    runBlocking {
        val engine = ClawEngine()
        engine.updateOllamaConfig("http://127.0.0.1:11499", "qwen2.5:0.5b", WEBHOOK, false)
        send(engine, "Hola")
        val reply = lastJarvis(engine)
        check("no se descubre otro host cuando el usuario fijó uno",
            logsContaining(engine, "[HOST_AUTORESOLVED]").isEmpty(), "ninguno")
        check("se conserva el error del host del usuario",
            reply.contains("11499") && reply.contains("[Runtime local sin respuesta]"),
            reply.lineSequence().lastOrNull { it.contains("Runtime local") }?.take(140).orEmpty())
        check("la config del usuario queda intacta",
            engine.ollamaConfig.value.hostUrl == "http://127.0.0.1:11499",
            engine.ollamaConfig.value.hostUrl)
    }

    println()
    println("=== E2E-2: sendChatMessage() con modelo local explícito ===")
    if (liveModel == null) {
        omitirLive("E2E-2", "sin Ollama real en $HOST")
    } else runBlocking {
        val engine = ClawEngine()
        engine.updateOllamaConfig(HOST, liveModel, WEBHOOK, false)

        send(engine, "Di la palabra MARMOTA y nada mas.")
        val reply = lastJarvis(engine)
        println("    ---- RESPUESTA DEL CHAT ----")
        println("    $reply")
        val generated = logsContaining(engine, "[MODEL_RESPONSE_GENERATED]")
        check("respuesta real del modelo", respuestaInferenciaReal(reply, generated.size),
            "generados=${generated.size} reserva_estatica=${reply.contains(FALLBACK_MARK)} len=${reply.length}")
        check("sin plantilla simulada", !reply.contains("Comprendido. He procesado tu solicitud"), "limpio")
        check("sin auto-resolución (modelo válido)", logsContaining(engine, "[MODEL_AUTORESOLVED]").isEmpty(), "ninguno")

        println("    ---- LOG MODEL_INFERENCE ----")
        logsContaining(engine, "[MODEL_RESPONSE_GENERATED]").forEach { println("    ${it.message}") }
    }

    println()
    println("=== E2E-3: el historial multi-turno llega al runtime real ===")
    if (liveModel == null) {
        omitirLive("E2E-3", "sin Ollama real en $HOST")
    } else runBlocking {
        val engine = ClawEngine()
        engine.updateOllamaConfig(HOST, liveModel, WEBHOOK, false)

        send(engine, "Memoriza este codigo: KIWI-7788. Confirma en una palabra.")
        send(engine, "Cual era el codigo que te dije? Responde solo con el codigo.")
        val second = lastJarvis(engine)
        println("    ---- SEGUNDA RESPUESTA ----")
        println("    $second")

        // No se afirma que qwen2.5:0.5b recuerde el código: un modelo de 0.5B alucina a menudo y
        // eso mide la calidad del modelo, no el puente. Lo que el código de la app controla, y que
        // se puede comprobar sin azar, es que ambos turnos hicieron inferencia real y que el segundo
        // request llevaba el historial dentro — Ollama lo refleja en prompt_eval_count.
        val generated = logsContaining(engine, "[MODEL_RESPONSE_GENERATED]")
        check("los dos turnos hicieron inferencia REAL", generated.size == 2, "generados=${generated.size}")

        val promptTokens = generated.map {
            Regex("tokens=(\\d+) entrada").find(it.message)?.groupValues?.get(1)?.toInt() ?: -1
        }
        check("el segundo request llevó el historial (más tokens de entrada que el primero)",
            promptTokens.size == 2 && promptTokens[1] > promptTokens[0] && promptTokens.none { it < 0 },
            "entrada turno1=${promptTokens.getOrElse(0) { "?" }} turno2=${promptTokens.getOrElse(1) { "?" }}")

        check("mensajes de usuario preservados en el estado",
            engine.chatMessages.value.count { it.sender == "USER" } == 2,
            "user msgs=${engine.chatMessages.value.count { it.sender == "USER" }}")

        println("    (informativo) recuerdo del modelo: " +
                if (second.contains("KIWI", ignoreCase = true)) "ACIERTA"
                else "no acierta — calidad del modelo de 0.5B, no del puente")
    }

    println()
    println("=== E2E-4: runtime caído -> reserva estática (no se pierde funcionalidad) ===")
    runBlocking {
        val engine = ClawEngine()
        engine.updateOllamaConfig("http://127.0.0.1:11499", "qwen2.5:0.5b", WEBHOOK, false)

        send(engine, "Hola Jarvis, todo bien?")
        val reply = lastJarvis(engine)
        println("    ---- RESPUESTA DEL CHAT ----")
        println("    ${reply.take(400)}")
        check("no hay crash", true, "sendChatMessage retornó")
        check("conserva una reserva estática cuando el runtime cae",
            reply.contains("Comprendido.") && reply.contains("Hola Jarvis"), "fallback presente")
        check("la reserva ya no finge haber procesado el texto en NPU/LiteRT",
            !reply.contains("He procesado") && reply.contains("NO se procesó con ningún modelo"),
            reply.take(160))
        check("avisa del fallo real del runtime",
            reply.contains("[Runtime local sin respuesta]"), "aviso presente")
        check("isConnected = false (veraz)", !engine.ollamaConfig.value.isConnected,
            "isConnected=${engine.ollamaConfig.value.isConnected}")
        check("log de fallback en consola",
            logsContaining(engine, "[MODEL_INFERENCE_FALLBACK]").isNotEmpty(), "presente")
    }

    println()
    println("=== E2E-5: intents de acción del SO siguen teniendo prioridad (regresión) ===")
    runBlocking {
        val engine = ClawEngine()
        engine.updateOllamaConfig(HOST, "qwen2.5:0.5b", WEBHOOK, false)
        val before = engine.chatMessages.value.size
        send(engine, "Configura la herramienta Google_AI_Edge_Gallery_Bridge para que use el modelo DeepSeek-R1-Distill-Qwen-1.5B")
        check("baseModel reconfigurado", engine.jarvisModfile.value.baseModel == "DeepSeek-R1-Distill-Qwen-1.5B",
            engine.jarvisModfile.value.baseModel)
        check("no se llamó al modelo en la ruta de acción",
            logsContaining(engine, "Inferencia REAL vía Ollama").isEmpty(), "sin inferencia")
        check("mensajes añadidos", engine.chatMessages.value.size == before + 2,
            "delta=${engine.chatMessages.value.size - before}")
    }

    println()
    if (failures == 0) println("RESULTADO E2E: TODAS LAS PRUEBAS PASARON")
    else println("RESULTADO E2E: $failures PRUEBA(S) FALLARON")
    if (failures != 0) kotlin.system.exitProcess(1)
}
