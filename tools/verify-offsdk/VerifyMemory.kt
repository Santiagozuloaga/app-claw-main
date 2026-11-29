package verify

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.example.clawcode.core.memory.InMemoryMemoryStore
import com.example.clawcode.core.memory.MemoryStore
import com.example.clawcode.core.storage.InMemoryOllamaConfigStore
import com.example.clawcode.data.model.MemoryItem
import com.example.clawcode.data.model.OllamaConfig
import com.example.clawcode.engine.ClawEngine
import com.example.clawcode.engine.OllamaChatReply
import com.example.clawcode.engine.OllamaChatRequest
import com.example.clawcode.engine.OllamaModelFootprint
import com.example.clawcode.engine.OllamaModelInfo
import com.example.clawcode.engine.ProveedorInferencia
import com.example.clawcode.viewmodel.ClawViewModel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * La bóveda de memoria no persistía nada: `MemoryDatabase` estaba escrito, se compilaba con KSP en
 * cada build y no tenía ni una referencia fuera de su paquete. Aquí se prueba el arreglo por la
 * parte que sí puede probarse sin SDK: la lógica de hidratar sin duplicar y el compactador que
 * llama de verdad al proveedor. El adaptador de Room se queda para el build de Gradle y el
 * dispositivo; lo que NO se prueba aquí es que Room abra el fichero.
 */

private var failures = 0

private fun check(nombre: String, condicion: Boolean, detalle: String) {
    if (condicion) println("  PASS  $nombre -> $detalle")
    else { failures++; println("  FAIL  $nombre -> $detalle") }
}

/** Proveedor falso en proceso: cuenta llamadas y devuelve lo que le digamos, sin HTTP. */
private class ProveedorFalso(
    private val respuesta: String = "RESUMEN UNIFICADO",
    private val fallar: Boolean = false,
    private val vacio: Boolean = false
) : ProveedorInferencia {
    var llamadas = 0
    var ultimoTexto = ""

    override val nombre: String = "proveedor-falso"

    override suspend fun chat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): Result<OllamaChatReply> {
        llamadas++
        ultimoTexto = request.userText
        if (fallar) return Result.failure(IllegalStateException("el runtime no responde (simulado)"))
        val texto = if (vacio) "   " else respuesta
        return Result.success(
            OllamaChatReply(
                text = texto,
                model = request.model,
                thinking = "",
                promptTokens = request.userText.length / 4,
                completionTokens = texto.length / 4,
                tokensPerSecond = 42f,
                latencyMs = 12L,
                stopReason = "stop"
            )
        )
    }

    override suspend fun listCompletionModels(hostUrl: String): Result<List<OllamaModelInfo>> =
        Result.success(emptyList<OllamaModelInfo>())

    override suspend fun loadedModelFootprint(hostUrl: String, model: String): Result<OllamaModelFootprint> =
        Result.failure<OllamaModelFootprint>(UnsupportedOperationException("sin /api/ps"))
}

private fun motor(proveedor: ProveedorInferencia): ClawEngine =
    ClawEngine(
        ollamaClient = proveedor,
        configStore = InMemoryOllamaConfigStore().apply {
            save(OllamaConfig(hostUrl = "http://127.0.0.1:11434", modelName = "qwen2.5:0.5b"))
        }
    )

private fun consola(engine: ClawEngine, prefijo: String): String =
    engine.consoleLogs.value.filter { it.message.contains(prefijo) }.joinToString(" | ") { it.message }

private fun item(id: String, clave: String, valor: String, compactada: Boolean = false) = MemoryItem(
    id = id, key = clave, category = "Core", value = valor,
    tokenCount = (valor.length / 4).coerceAtLeast(1), isCompacted = compactada, updatedAt = "10:00"
)

private class BlockingMemoryStore(private val guardadas: List<MemoryItem>) : MemoryStore {
    val loadEntered = CountDownLatch(1)
    val releaseLoad = CountDownLatch(1)
    val escrituras = CopyOnWriteArrayList<List<MemoryItem>>()

    override fun load(): List<MemoryItem> {
        loadEntered.countDown()
        check(releaseLoad.await(10, TimeUnit.SECONDS)) { "la prueba no liberó load()" }
        return guardadas
    }

    override fun saveAll(items: List<MemoryItem>) {
        escrituras += items
    }
}

fun main() {
    println("=== MC: hidratar la bóveda sin duplicar ni pisar ===")
    run {
        val proveedor = ProveedorFalso()
        val engine = motor(proveedor)
        check("MC-1 arranca vacía (sin semillas inventadas)", engine.memories.value.isEmpty(),
            "tam=${engine.memories.value.size}")

        engine.hidratarMemoria(listOf(item("a", "k1", "uno"), item("b", "k2", "dos")))
        check("MC-2 la carga del disco llena la bóveda", engine.memories.value.size == 2,
            "tam=${engine.memories.value.size}")

        val tokensHidratados = engine.stats.value.totalMemoryTokens
        check("MC-3 hidratar recalcula los tokens (no deja el contador en 0)", tokensHidratados > 0,
            "tokens=$tokensHidratados")

        engine.hidratarMemoria(listOf(item("c", "k3", "tres")))
        check("MC-4 una segunda carga no pisa lo que ya estaba en memoria",
            engine.memories.value.map { it.id } == listOf("a", "b"),
            engine.memories.value.joinToString { it.id })
    }

    println()
    println("=== MC: persistencia a traves del store ===")
    run {
        val store = InMemoryMemoryStore()
        val engine = motor(ProveedorFalso())
        engine.addMemory("preferencia-voz", "Core", "seanet embebida")
        store.saveAll(engine.memories.value)
        val releido = store.load()
        check("MC-5 lo añadido sobrevive a un guardado+lectura del store",
            releido.size == 1 && releido[0].key == "preferencia-voz",
            "leido=${releido.map { it.key }}")
        check("MC-6 y conserva categoria, tokens y el flag de compactada",
            releido[0].category == "Core" && releido[0].tokenCount > 0 && !releido[0].isCompacted,
            "cat=${releido[0].category} tok=${releido[0].tokenCount} compactada=${releido[0].isCompacted}")
    }

    println()
    println("=== MC: el compactador llama al proveedor de verdad ===")
    run {
        val proveedor = ProveedorFalso(respuesta = "Nota A y nota B quedan resumidas aqui.")
        val engine = motor(proveedor)
        engine.hidratarMemoria(listOf(item("a", "nota-a", "texto largo de la nota A"),
                                       item("b", "nota-b", "texto largo de la nota B")))
        val antes = engine.stats.value.totalMemoryTokens
        runBlocking { engine.compactMemory() }

        check("MC-7 se llamo al proveedor exactamente una vez", proveedor.llamadas == 1,
            "llamadas=${proveedor.llamadas}")
        check("MC-8 y le paso el contenido de las dos entradas",
            proveedor.ultimoTexto.contains("nota-a") && proveedor.ultimoTexto.contains("nota-b"),
            proveedor.ultimoTexto.take(60))
        val despues = engine.memories.value
        check("MC-9 las dos originales salen de la bóveda y entra una compactada",
            despues.size == 1 && despues[0].isCompacted,
            "tam=${despues.size} compactada=${despues.firstOrNull()?.isCompacted}")
        check("MC-10 el texto guardado ES el resumen devuelto (no un numero inventado)",
            despues.first().value.contains("resumidas aqui"),
            despues.first().value.take(60))
        check("MC-11 el conteo se recalcula sobre el texto, y baja",
            despues.first().tokenCount == (despues.first().value.length / 4) &&
                engine.stats.value.totalMemoryTokens < antes,
            "$antes -> ${engine.stats.value.totalMemoryTokens}")
        check("MC-12 la consola reporta el antes y el despues medidos",
            consola(engine, "[HECHO]").contains("->"),
            consola(engine, "[HECHO]").take(110))
    }

    println()
    println("=== MC: si el proveedor falla, la bóveda no se toca ===")
    run {
        val proveedor = ProveedorFalso(fallar = true)
        val engine = motor(proveedor)
        engine.hidratarMemoria(listOf(item("a", "nota-a", "uno"), item("b", "nota-b", "dos")))
        runBlocking { engine.compactMemory() }
        check("MC-13 sigue habiendo las dos entradas originales",
            engine.memories.value.map { it.id } == listOf("a", "b"),
            engine.memories.value.joinToString { it.id })
        check("MC-14 la consola dice FALLO con la causa, no '[NO EJECUTADA]'",
            consola(engine, "[FALLIDA]").contains("no responde") &&
                !consola(engine, "MEMORY_COMPACT").contains("[NO EJECUTADA]"),
            consola(engine, "[FALLIDA]").take(110))
    }

    run {
        val proveedor = ProveedorFalso(vacio = true)
        val engine = motor(proveedor)
        engine.hidratarMemoria(listOf(item("a", "nota-a", "uno"), item("b", "nota-b", "dos")))
        runBlocking { engine.compactMemory() }
        check("MC-15 un resumen vacio tampoco reemplaza nada",
            engine.memories.value.size == 2, "tam=${engine.memories.value.size}")
    }

    run {
        val proveedor = ProveedorFalso()
        val engine = motor(proveedor)
        engine.addMemory("unica", "Core", "una sola nota")
        runBlocking { engine.compactMemory() }
        check("MC-16 con una sola entrada no se gasta una llamada al modelo",
            proveedor.llamadas == 0 && engine.memories.value.size == 1,
            "llamadas=${proveedor.llamadas}")
        check("MC-17 y la consola lo dice en vez de fingir trabajo",
            consola(engine, "[NADA QUE HACER]").isNotEmpty(),
            consola(engine, "[NADA QUE HACER]").take(90))
    }

    println()
    println("=== MC: un resumen que no ahorra tokens se rechaza ===")
    run {
        val proveedor = ProveedorFalso(respuesta = "RESUMEN UNIFICADO MUCHO MÁS LARGO")
        val engine = motor(proveedor)
        engine.hidratarMemoria(listOf(item("a", "nota-a", "uno"), item("b", "nota-b", "dos")))
        val idsAntes = engine.memories.value.map { it.id }
        val tokensAntes = engine.stats.value.totalMemoryTokens
        runBlocking { engine.compactMemory() }
        check("MC-18 un resumen más largo conserva las originales",
            engine.memories.value.map { it.id } == idsAntes &&
                    engine.memories.value.none { it.isCompacted },
            "ids=${engine.memories.value.map { it.id }}")
        check("MC-19 el conteo no baja ni se anuncia un ahorro inexistente",
            engine.stats.value.totalMemoryTokens == tokensAntes &&
                    consola(engine, "[RECHAZADO]").contains("$tokensAntes ->") &&
                    consola(engine, "[HECHO]").isEmpty(),
            "tokens=$tokensAntes consola=${consola(engine, "MEMORY_COMPACT").take(180)}")
    }

    println()
    println("=== MC: el ViewModel no borra la bóveda mientras load() sigue bloqueado ===")
    runBlocking {
        val guardadas = listOf(item("persistida-1", "k1", "uno"), item("persistida-2", "k2", "dos"))
        val store = BlockingMemoryStore(guardadas)
        val vm = ClawViewModel.paraVerificacion(Application(), store)
        try {
            check("MC-20 la hidratación llegó al store y quedó bloqueada",
                store.loadEntered.await(5, TimeUnit.SECONDS), "load_entered=${store.loadEntered.count == 0L}")
            delay(250)
            check("MC-21 no se guarda una lista vacía antes de terminar load()",
                store.escrituras.isEmpty(), "escrituras=${store.escrituras.map { it.size }}")
            store.releaseLoad.countDown()
            val deadline = System.currentTimeMillis() + 5_000
            while (vm.engine.memories.value.size != guardadas.size && System.currentTimeMillis() < deadline) {
                delay(25)
            }
            check("MC-22 la bóveda persistida se hidrata completa",
                vm.engine.memories.value.map { it.id } == guardadas.map { it.id },
                "ids=${vm.engine.memories.value.map { it.id }}")
            delay(250)
            check("MC-23 el primer guardado ocurre después de hidratar y conserva los ids",
                store.escrituras.isNotEmpty() && store.escrituras.all { it.map { m -> m.id } == guardadas.map { m -> m.id } },
                "tamaños=${store.escrituras.map { it.size }}")
        } finally {
            store.releaseLoad.countDown()
            vm.viewModelScope.cancel()
        }
    }

    println()
    if (failures == 0) println("RESULTADO MEMORIA: 0 FAIL")
    else println("RESULTADO MEMORIA: $failures FAIL")
    if (failures != 0) kotlin.system.exitProcess(1)
}
