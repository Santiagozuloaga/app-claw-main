package verify

import com.example.clawcode.data.model.ChatMessage
import com.example.clawcode.service.AnunciadorAccesibilidad

// Arnés de la accesibilidad v1 (tarea #52).
//
// El diseño cambió a mitad de tarea por una medida, no por una opinión: `announceForAccessibility`
// está en `android.view.View` y NO en `android.accessibilityservice.AccessibilityService` (javap
// sobre el android.jar de API 35). El AccessibilityService que se había escrito no podía hacer lo
// que su propio manifiesto anunciaba, y esa es exactamente la clase de fachada que esta app ya tenía.
// Queda por tanto un Announcement desde la ventana propia, sin servicio, sin permiso y sin que el
// usuario habilite nada en Ajustes.
//
// Dos bloques:
//  1) CONDUCTA de la regla de selección, sobre la lista de mensajes real del chat: qué burbuja toca
//     anunciar y cuál no. Es código puro y se ejecuta de verdad, no se lee.
//  2) FUENTE del tendido que compile.sh no compila (MainActivity) y de la ausencia declarada en el
//     manifiesto, que es la garantía de alcance: sin servicio no hay forma de pulsar ni de leer a
//     otras apps, pase lo que pase con el resto del código.
//
// Lo que NO prueba: que un lector de pantalla concreto recite el texto (el teléfono con TalkBack
// puesto) ni el orden de anuncios bajo rotación de pantalla. Eso es del asedio en el Vivo.
//
// Ejecutar: bash run.sh verify.VerifyAccesibilidadKt

private var failures = 0

private fun check(name: String, condition: Boolean, detail: String) {
    if (condition) println("  PASS  $name -> $detail")
    else { failures++; println("  FAIL  $name -> $detail") }
}

private val RAICES_APP = listOf(
    "../../app/src/main/java/com/example/clawcode",
    "../app-claw-main/app/src/main/java/com/example/clawcode",
    "app-claw-main/app/src/main/java/com/example/clawcode"
)

private fun raizApp(): java.io.File =
    RAICES_APP.map { java.io.File(it) }.firstOrNull { it.isDirectory }
        ?: error("no se encuentra el arbol de la app desde ${System.getProperty("user.dir")}")

private fun fuente(rel: String): String {
    val f = java.io.File(raizApp(), rel)
    return if (f.isFile) f.readText() else error("falta la fuente $rel")
}

private fun sinComentarios(texto: String): String = texto
    .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), " ")
    .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), " ")
    .lines().joinToString("\n") { it.substringBefore("//") }

private fun mensaje(id: String, remitente: String, texto: String) =
    ChatMessage(id = id, sender = remitente, text = texto, timestamp = "00:00:00")

private val CHAT = listOf(
    mensaje("s-1", "JARVIS", "semilla de arranque"),
    mensaje("u-1", "USER", "¿cómo va?"),
    mensaje("j-1", "JARVIS", "respuesta vieja"),
    mensaje("j-2", "JARVIS", "  "),
    mensaje("u-2", "USER", "otra pregunta"),
    mensaje("j-3", "JARVIS", "ultima respuesta")
)

fun main() {
    println("=== AC-1..AC-6: la regla de qué se anuncia ===")
    check("AC-1 mientras el runtime escribe NO se anuncia: la burbuja está a medias",
        AnunciadorAccesibilidad.siguienteAnuncio(CHAT, "esperando", null) == null,
        "turnoEnCurso != null corta antes de mirar el chat")
    val turno = AnunciadorAccesibilidad.siguienteAnuncio(CHAT, null, null)
    check("AC-2 terminado el turno se anuncia la última JARVIS con texto, no la semilla",
        turno?.first == "j-3" && turno.second == "ultima respuesta", turno.toString())
    check("AC-3 la misma burbuja no se repite una vez anunciada",
        AnunciadorAccesibilidad.siguienteAnuncio(CHAT, null, "j-3") == null,
        "el id ya anunciado corta la selección")
    val conCola = CHAT.take(4) + mensaje("j-5", "USER", "hola") + mensaje("j-6", "JARVIS", "va")
    check("AC-4 una burbuja vacía no consume el turno: se anuncia la siguiente con texto",
        AnunciadorAccesibilidad.siguienteAnuncio(conCola, null, "j-1")?.second == "va",
        "se salta la burbuja en blanco y el turno de usuario")
    check("AC-5 un chat de solo usuario no anuncia nada",
        AnunciadorAccesibilidad.siguienteAnuncio(
            listOf(mensaje("u-9", "USER", "solo yo hablo")), null, null) == null,
        "sin JARVIS no hay anuncio")
    check("AC-6 un chat vacío no anuncia nada ni revienta",
        AnunciadorAccesibilidad.siguienteAnuncio(emptyList(), null, null) == null, "lista vacia")

    println()
    println("=== AC-7..AC-9: el anuncio sale de la ventana propia ===")
    val activity = fuente("MainActivity.kt")
    val activityCodigo = sinComentarios(activity)
    check("AC-7 MainActivity usa View.announceForAccessibility sobre la vista de la composición",
        activityCodigo.contains("androidx.compose.ui.platform.LocalView.current") &&
            activityCodigo.contains("vistaAnclaje.announceForAccessibility(anuncio.second)"),
        "LocalView + announceForAccessibility en el anclaje")
    check("AC-8 el effect está atado al estado de carga del turno, no sólo a los mensajes",
        Regex("LaunchedEffect\\(mensajesChat, turnoEnCurso\\)").containsMatchIn(activityCodigo) &&
            activityCodigo.contains("viewModel.chatAwaitingRuntime.collectAsStateWithLifecycle()"),
        "se re-evalúa cuando el turno termina")
    check("AC-9 el id se marca aunque nadie escuche (no recita el historial al activar TalkBack)",
        Regex("ultimoAnuncioId = anuncio\\.first[\\s\\S]{0,120}announceForAccessibility")
            .containsMatchIn(activityCodigo),
        "marca antes de anunciar")

    println()
    println("=== AC-10..AC-12: sin servicio no hay forma de tocar otras apps ===")
    val manifiesto = fuente("../../../../AndroidManifest.xml")
    val manifiestoLimpio = sinComentarios(manifiesto)
    check("AC-10 el manifiesto no declara ningún AccessibilityService ni su permiso de enlace",
        !manifiestoLimpio.contains("BIND_ACCESSIBILITY_SERVICE") &&
            !manifiestoLimpio.contains("android.accessibilityservice.AccessibilityService") &&
            !manifiestoLimpio.contains("ClawAccesibilidadServicio"),
        "cero servicios de accesibilidad en el manifiesto")
    val arbolApp = raizApp()
    val kotlinApp = arbolApp.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    val usosServicio = kotlinApp.flatMap { f ->
        val limpio = sinComentarios(f.readText())
        listOf("AccessibilityService", "performGlobalAction", "dispatchGesture",
            "findAccessibilityNodeInfos")
            .filter { limpio.contains(it) }.map { "${f.name}:$it" }
    }
    check("AC-11 ningún fichero de la app invoca la API de control del sistema",
        usosServicio.isEmpty(),
        usosServicio.joinToString().ifEmpty { "0 referencias en " + kotlinApp.size + " ficheros" })
    val configAccesibilidad = java.io.File(arbolApp, "../../../../res/xml/accesibilidad_claw.xml")
    check("AC-12 no queda el XML de configuración del servicio que ya no existe",
        !configAccesibilidad.isFile, configAccesibilidad.path)

    println()
    println("=== AC-13..AC-14: lo que se dice de sí mismo es cierto ===")
    val regla = fuente("service/AnunciadorAccesibilidad.kt")
    val reglaCodigo = sinComentarios(regla)
    check("AC-13 la regla declara que sin lector de pantalla activo no suena nada",
        regla.contains("Sin ninguno puesto") && regla.contains("no hace nada") &&
            !Regex("se ley|se anuncio|anunciado correctamente").containsMatchIn(reglaCodigo),
        "el doc pone la limitación y el código no devuelve ningún éxito que proclamar")
    check("AC-14 y registra por qué no hay servicio (la medida, no una preferencia)",
        regla.contains("javap") && regla.contains("android.accessibilityservice.AccessibilityService"),
        "el motivo queda en el propio fichero")

    println()
    if (failures == 0) println("RESULTADO ACCESIBILIDAD: 0 FAIL")
    else println("RESULTADO ACCESIBILIDAD: $failures FAIL")
    if (failures != 0) kotlin.system.exitProcess(1)
}
