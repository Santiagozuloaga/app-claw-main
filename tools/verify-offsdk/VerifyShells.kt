package verify

import com.example.clawcode.data.model.McpTool
import com.example.clawcode.data.model.OllamaConfig
import com.example.clawcode.engine.ClawEngine
import java.io.File

/**
 * Auditor de «cáscaras»: código declarado que no tiene nada detrás.
 *
 * Este repo viene de un prototipo de AI Studio y su defecto característico en `core/` eran clases
 * completas, compilables, con un docstring ambicioso y cero instanciadores: `PersonalityManager`
 * («Gestiona el system_prompt, personality.json, rules, etc.»), `ConversationManager` («Encargado de
 * Prompt, Historial, Streaming, Tokens y Contexto») y su `Message`/`Role`. Las tres se borraron con
 * `git rm` y son recuperables en el commit baseline `14d1494`.
 *
 * Los asserts de este fichero comprueban la propiedad, no el recuerdo: escanean las fuentes REALES
 * (app/src/main, app/src/test y el propio arnés) después de quitar los comentarios, y declaran
 * cáscara todo fichero de `core/` cuyos tipos no aparezcan en ningún otro fichero. Se limpian los
 * comentarios primero porque un `contains(...)` contra un texto que uno mismo escribió en un
 * comentario se aprueba solo.
 */

private var failures = 0

private fun check(nombre: String, condicion: Boolean, detalle: String) {
    if (condicion) println("  PASS  $nombre -> $detalle")
    else { failures++; println("  FAIL  $nombre -> $detalle") }
}

/** Mismas raíces que tantea `compile.sh`: el arnés vive versionado y también en el árbol de trabajo. */
private fun primeroExistente(candidatos: List<String>, exigir: (File) -> Boolean): File =
    candidatos.map { File(it) }.firstOrNull(exigir) ?: error("no se localiza: ${candidatos.joinToString()}")

private val appSrc = "app/src/main/java/com/example/clawcode"
private val testSrc = "app/src/test/java/com/example/clawcode"
private val arnesSrc = "tools/verify-offsdk"

private fun raices(): Pair<File, List<File>> {
    val bases = listOf("../../", "../app-claw-main/", "app-claw-main/", "")
    val prefijos = bases.map { it + appSrc }
    val app = primeroExistente(prefijos) { it.isDirectory }
    val otros = bases.flatMap { b ->
        listOf(b + testSrc, b + arnesSrc).map { File(it) }
    }.filter { it.isDirectory }
    return app to otros
}

/**
 * Elimina los bloques de comentario y las líneas de comentario de fin de línea sin romper literales:
 * una barra doble dentro de una comilla (por ejemplo una URL) no abre un comentario.
 */
private fun sinComentarios(texto: String): String {
    val sinBloque = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL).replace(texto) { " " }
    return sinBloque.lines().joinToString("\n") { linea ->
        val indice = indiceDeComentario(linea)
        if (indice < 0) linea else linea.substring(0, indice)
    }
}

private fun indiceDeComentario(linea: String): Int {
    var dentroDeComillas = false
    var escapado = false
    for (i in linea.indices) {
        val c = linea[i]
        when {
            escapado -> escapado = false
            c == '\\' -> escapado = true
            c == '"' -> dentroDeComillas = !dentroDeComillas
            c == '/' && !dentroDeComillas && i + 1 < linea.length && linea[i + 1] == '/' -> return i
        }
    }
    return -1
}

private val DECLARACION_DE_TIPO = Regex(
    """^(?:@[\w.]+(?:\([^)]*\))?\s*)*(?:(?:public|private|internal|abstract|open|sealed|data|enum|annotation)\s+)*""" +
        """(?:class|interface|object)\s+([A-Za-z_][A-Za-z0-9_]*)""",
    RegexOption.MULTILINE
)

private val PROPIEDAD = Regex(
    """^\s*(?:@\w+\s+)*(?:val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*[:=]""",
    RegexOption.MULTILINE
)

/**
 * Funciones de fichero (no miembros): `memoryStorePara(context)` es la puerta real de la bóveda de
 * Room, y `RoomMemoryStore` sólo se instancia ahí dentro. Sin contarlas, el escáner marcaría como
 * cáscara un fichero que sí se usa.
 */
private val FUNCION_TOP_LEVEL = Regex(
    """^(?:@[\w.]+(?:\([^)]*\))?\s*)*(?:(?:public|internal|private)\s+)*(?:suspend\s+)?fun\s+(?:<[^>]+>\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*\(""",
    RegexOption.MULTILINE
)

private fun contribuciones(texto: String): Set<String> =
    DECLARACION_DE_TIPO.findAll(texto).map { it.groupValues[1] }.toSet() +
        FUNCION_TOP_LEVEL.findAll(texto).map { it.groupValues[1] }.toSet()

private fun menciones(texto: String, nombre: String): Int =
    Regex("""(?<![\w])${Regex.escape(nombre)}\b""").findAll(texto).count()

fun main() {
    val (app, otras) = raices()
    println("raíz analizada = ${app.invariantSeparatorsPath}")

    val ficheros = buildList {
        addAll(app.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList())
        otras.forEach { dir ->
            addAll(dir.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "VerifyShells.kt" }.toList())
        }
    }.distinctBy { fichero -> runCatching { fichero.canonicalPath }.getOrElse { fichero.path } }
        .associateWith { sinComentarios(runCatching { it.readText() }.getOrDefault("")) }

    println()
    println("=== S-1: ningún fichero de core/ es una cáscara sin instanciadores ===")
    val core = File(app, "core")
    val ficherosCore = core.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    val cascara = ficherosCore.mapNotNull { fichero ->
        val tipos = contribuciones(ficheros.getValue(fichero))
        if (tipos.isEmpty()) return@mapNotNull null
        val referenciasFuera = tipos.sumOf { tipo ->
            ficheros.entries.filter { it.key != fichero }.sumOf { menciones(it.value, tipo) }
        }
        if (referenciasFuera == 0) "${fichero.name} -> ${tipos.joinToString()}" else null
    }
    check(
        "cada fichero de core/ expone al menos un tipo usado fuera de sí",
        cascara.isEmpty() && ficherosCore.isNotEmpty(),
        if (cascara.isEmpty()) "${ficherosCore.size} ficheros analizados, 0 cáscaras"
        else "cáscaras: ${cascara.joinToString(" | ")}"
    )

    println()
    println("=== S-2: las tres cáscaras borradas no resucitan (recuperables en 14d1494) ===")
    val borrados = listOf(
        File(app, "core/personality/PersonalityManager.kt"),
        File(app, "core/conversation/ConversationManager.kt"),
        File(app, "core/conversation/Message.kt")
    )
    check(
        "ninguna de las tres fuentes vuelve a existir",
        borrados.none { it.isFile },
        borrados.joinToString { if (it.isFile) "VOLVIÓ ${it.name}" else "ausente ${it.parentFile.name}/${it.name}" }
    )
    val referencias = listOf("PersonalityManager", "ConversationManager").mapNotNull { nombre ->
        val donde = ficheros.entries.filter { menciones(it.value, nombre) > 0 }.map { it.key.name }
        if (donde.isEmpty()) null else "$nombre en $donde"
    }
    check(
        "ningún archivo importa ni instancia esas dos clases",
        referencias.isEmpty(),
        if (referencias.isEmpty()) "0 referencias sobre ${ficheros.size} ficheros limpios" else referencias.joinToString()
    )

    println()
    println("=== S-3: ModelRuntimeConfig no conserva campos que nadie lee ===")
    val config = File(app, "core/config/ModelRuntimeConfig.kt")
    val propiedades = PROPIEDAD.findAll(ficheros.getValue(config)).map { it.groupValues[1] }.toList()
    val huerfanas = propiedades.filter { p ->
        ficheros.entries.filter { it.key != config }.sumOf { menciones(it.value, p) } == 0
    }
    check(
        "todas las propiedades de ModelRuntimeConfig se leen fuera de su fichero",
        huerfanas.isEmpty(),
        "propiedades=${propiedades.size}, huérfanas=${huerfanas.joinToString().ifEmpty { "ninguna" }}"
    )
    check(
        "cpuThreads y useNpuGpuAccelerator siguen fuera: no hay hilos ni acelerador que configurar",
        propiedades.none { it == "cpuThreads" || it == "useNpuGpuAccelerator" },
        "listado=${propiedades.joinToString()}"
    )

    println()
    println("=== S-4: valores de fábrica que afirman una medición ===")
    val tool = McpTool("t", "n", "d", "c")
    check(
        "McpTool de fábrica no afirma latencia ni llamadas",
        tool.callCount == 0 && tool.latencyMs == 0,
        "callCount=${tool.callCount} latencyMs=${tool.latencyMs} (latencyMs valía 12: una latencia inventada)"
    )
    check(
        "OllamaConfig de fábrica no afirma conexión sin haber sondeado",
        !OllamaConfig().isConnected,
        "isConnected=${OllamaConfig().isConnected} (con true la pantalla Terminal encendía CONECTADO al primer arranque)"
    )
    val motorSinStore = ClawEngine()
    check(
        "un motor sin store arranca en 'sin sondear'",
        !motorSinStore.ollamaConfig.value.isConnected,
        "engine sin configStore -> isConnected=${motorSinStore.ollamaConfig.value.isConnected}"
    )

    println()
    if (failures == 0) println("TODAS LAS PRUEBAS PASARON") else println("$failures PRUEBAS FALLARON")
    if (failures != 0) kotlin.system.exitProcess(1)
}
