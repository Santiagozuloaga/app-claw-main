package verify

import com.example.clawcode.core.AppEvent
import com.example.clawcode.core.EventBus
import com.example.clawcode.core.WidgetEventBridge
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

/**
 * Decision D4, aprobada el 14-10. El `EventBus` estaba escrito y el motor publicaba en el, pero
 * nadie se suscribia: `tryPublish` llenaba un buffer de 10 y lo vaciaba sin que nadie lo leyera.
 * Este arnés fija el primer consumidor de verdad (el widget del launcher) y no deja volver a la
 * situacion anterior: si alguien borra la suscripcion, EB-4 y EB-5 vuelven a fallar.
 *
 * Lo que NO comprueba: que el widget se redibuje en pantalla. Eso exige un launcher con el widget
 * puesto, o sea el telefono. Aqui se prueba el puente bus -> accion, con la accion sustituida por
 * un contador.
 */

private var failures = 0

private fun check(nombre: String, condicion: Boolean, detalle: String) {
    if (condicion) println("  PASS  $nombre -> $detalle")
    else { failures++; println("  FAIL  $nombre -> $detalle") }
}

private fun source(rel: String): String {
    val candidates = listOf(
        "../../app/src/main/java/com/example/clawcode/$rel",
        "../app-claw-main/app/src/main/java/com/example/clawcode/$rel",
        "app-claw-main/app/src/main/java/com/example/clawcode/$rel"
    )
    val file = candidates.map { java.io.File(it) }.firstOrNull { it.isFile }
        ?: error("no se encuentra la fuente real $rel")
    return file.readText().lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")
}

private fun rutaFuente(rel: String): java.io.File? = listOf(
    "../../app/src/main/java/com/example/clawcode/$rel",
    "../app-claw-main/app/src/main/java/com/example/clawcode/$rel",
    "app-claw-main/app/src/main/java/com/example/clawcode/$rel"
).map { java.io.File(it) }.firstOrNull { it.isFile }

private fun existe(rel: String): Boolean = rutaFuente(rel) != null

/** Publica con el puente suscrito y devuelve cuantas veces se invoco la accion. */
private fun refrescosCon(evento: AppEvent): Int {
    var ref = 0
    runBlocking {
        val job: Job = WidgetEventBridge.suscribir(this) { ref++ }
        // El SharedFlow no guarda lo publicado antes de que exista el suscriptor, asi que hay que
        // dejarlo arrancar de verdad; sin esta espera el arnes fallaria por carrera, no por codigo.
        delay(120)
        EventBus.tryPublish(evento)
        repeat(400) { yield() }
        delay(120)
        job.cancel()
        repeat(20) { yield() }
    }
    return ref
}

fun main() {
    println("=== ARNES: consumidores del EventBus (D4) ===")

    // EB-1..EB-3 : comportamiento del puente, con la accion contada en proceso.
    val refrescaTelemetria = refrescosCon(AppEvent.HardwareStatusUpdated(81, false))
    check("EB-1 HardwareStatusUpdated si llega al consumidor",
        refrescaTelemetria > 0, "refrescos=$refrescaTelemetria")

    val refrescoModelo = refrescosCon(AppEvent.ModelChanged("qwen2.5:0.5b"))
    check("EB-2 ModelChanged si llega al consumidor",
        refrescoModelo > 0, "refrescos=$refrescoModelo")

    val refrescoNoInteresa = refrescosCon(AppEvent.UserMessageSent("hola"))
    check("EB-3 un evento que al widget no le interesa no lo despierta",
        refrescoNoInteresa == 0, "refrescos=$refrescoNoInteresa (esperado 0)")

    // EB-4..EB-6 : el cableado sigue existiendo donde debe.
    val aplicacion = source("ClawApplication.kt")
    check("EB-4 la aplicacion suscribe el puente al arrancar el proceso",
        aplicacion.contains("WidgetEventBridge.suscribir"),
        "ClawApplication.kt" + if (aplicacion.contains("WidgetEventBridge.suscribir")) " contiene la suscripcion" else " SIN suscripcion")

    val motor = source("engine/ClawEngine.kt")
    check("EB-5 el motor publica ModelChanged cuando cambia el modelo guardado",
        motor.contains("AppEvent.ModelChanged("),
        "referencia en ClawEngine.updateOllamaConfig")

    val widget = source("widget/ClawAppWidgetProvider.kt")
    check("EB-6 existe una ruta de refresco para todos los widgets colocados",
        widget.contains("getAppWidgetIds") && widget.contains("refrescarTodos"),
        "refrescarTodos + getAppWidgetIds")

    // EB-7 : el doc del bus no puede volver a prometer modulos que no existen.
    val docBus = source("core/EventBus.kt").lowercase()
    check("EB-7 el documento del bus no anuncia modulos que no lo colectan",
        !docBus.contains("plugin"),
        "texto del doc: " + docBus.lines().firstOrNull { it.contains("plugin") }?.take(60) ?: "sin menciones")

    // EB-8 : las dos cajas vacias que sostenian ese anuncio ya no estan.
    val shellsFuera = !existe("engine/plugin/PluginManager.kt") && !existe("engine/automation/AutomationEngine.kt")
    check("EB-8 PluginManager y AutomationEngine (metodos vacios, cero referencias) no vuelven",
        shellsFuera, "ficheros ausentes del arbol")

    // EB-9 : vocabulario muerto. Cada tipo declarado en AppEvent tiene que tener al menos un emisor
    // real en el arbol. Antes de esto habia cuatro tipos sin nadie que los publicara, y dos
    // (FileParsed, PluginTriggered) nombraban capacidades que la app no tiene.
    val ficheroEventos = rutaFuente("core/AppEvent.kt") ?: error("no se encuentra core/AppEvent.kt")
    val raizApp = ficheroEventos.parentFile?.parentFile ?: error("no se resuelve la raiz de la app")
    val declarados = Regex("""data class (\w+)\(""")
        .findAll(ficheroEventos.readText())
        .map { it.groupValues[1] }.toSet()
    val cuerpoApp = raizApp.walkTopDown()
        .filter { it.isFile && it.extension == "kt" && it != ficheroEventos }
        .joinToString("\n") { it.readText() }
    val huerfanos = declarados.filter { !cuerpoApp.contains("AppEvent.$it(") }
    check("EB-9 todo tipo de AppEvent tiene quien lo publique",
        declarados.size >= 2 && huerfanos.isEmpty(),
        "declarados=${declarados.size} huerfanos=$huerfanos")

    println()
    if (failures == 0) println("RESULTADO EVENTBUS: 0 FAIL")
    else println("RESULTADO EVENTBUS: $failures FAIL")
    if (failures != 0) kotlin.system.exitProcess(1)
}
