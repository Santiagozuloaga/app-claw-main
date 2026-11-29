package verify

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.FakePackages
import android.content.pm.ResolveInfo
import android.content.FakeSystemServices
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.widget.Toast
import com.example.clawcode.engine.MobileActionEngine

private var failures = 0

private fun check(name: String, condition: Boolean, detail: String) {
    if (condition) println("  PASS  $name -> $detail")
    else {
        failures++
        println("  FAIL  $name -> $detail")
    }
}

private class ContextoCamara(private val cameraManager: CameraManager) : Context() {
    override fun getSystemService(name: String): Any? =
        if (name == CAMERA_SERVICE) cameraManager else super.getSystemService(name)
}

private class ContextoQueRechaza : Context() {
    override fun startActivity(intent: Intent) {
        throw SecurityException("despacho denegado por el arnés")
    }
}

fun main() {
    println("=== MA-1: Motor REAL, acción desconocida ===")
    val mobile = MobileActionEngine(Context())
    val (okDesconocida, mensajeDesconocida) = mobile.executeActionIntent("accion_inexistente_QA", emptyMap())
    check("MA-1a una acción sin Intent devuelve false",
        !okDesconocida, "ok=$okDesconocida")
    check("MA-1b declara que no ejecutó nada en el dispositivo",
        mensajeDesconocida.contains("no se ejecutó nada en el dispositivo"), mensajeDesconocida)
    check("MA-1c el motor real también lo anuncia por Toast",
        Toast.mensajes.any { it.contains("Sin acción del sistema para: accion_inexistente_QA") },
        Toast.mensajes.joinToString(" | "))

    println("=== MA-2: Motor REAL, OCR sin imagen ===")
    val (okOcr, mensajeOcr) = mobile.executeActionIntent("scan_image_ocr", emptyMap())
    check("MA-2a OCR sin imagen devuelve false", !okOcr, "ok=$okOcr")
    check("MA-2b no inventa texto reconocido",
        mensajeOcr.contains("no hay texto reconocido que informar") &&
            !mensajeOcr.contains("OCR Vision text engine active"), mensajeOcr)

    println("=== MA-3: Motor REAL, cámara sin ActivityResultLauncher ===")
    val (okSinLanzador, mensajeSinLanzador) = mobile.executeActionIntent("take_photo_camera", emptyMap())
    check("MA-3a sin lanzador registrado no finge apertura",
        !okSinLanzador && mensajeSinLanzador.contains("no tiene registrado el"), mensajeSinLanzador)
    var capturas = 0
    mobile.lanzadorCaptura = { capturas++ }
    val (okConLanzador, mensajeConLanzador) = mobile.executeActionIntent("take_photo_camera", emptyMap())
    check("MA-3b con lanzador registrado invoca el contrato de la pantalla",
        okConLanzador && capturas == 1, "ok=$okConLanzador capturas=$capturas")
    check("MA-3c no promete análisis OCR de la foto",
        mensajeConLanzador.contains("Ninguna imagen se analiza"), mensajeConLanzador)

    println("=== MA-4: Motor REAL, apps instaladas ===")
    FakePackages.reset()
    FakeSystemServices.reset()
    val (okSinApp, mensajeSinApp) = mobile.launchAppByName("Aplicación inexistente")
    check("MA-4a una app ausente no se da por lanzada",
        !okSinApp && mensajeSinApp.contains("Ninguna app instalada coincide"), mensajeSinApp)

    FakePackages.manager.resolveInfos += ResolveInfo(
        ActivityInfo("com.ejemplo.sinactivity"),
        "Sin Activity",
        Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
    )
    val (okSinActivity, mensajeSinActivity) = mobile.launchAppByName("Sin Activity")
    check("MA-4b un paquete sin Activity de lanzamiento devuelve false",
        !okSinActivity && mensajeSinActivity.contains("no se abrió nada"), mensajeSinActivity)

    FakePackages.manager.resolveInfos += ResolveInfo(
        ActivityInfo("com.ejemplo.app"),
        "App Real",
        Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setPackage("com.ejemplo.app")
        }
    )
    FakePackages.manager.launchIntents["com.ejemplo.app"] = Intent(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_LAUNCHER)
        setPackage("com.ejemplo.app")
    }
    val (okApp, mensajeApp) = mobile.launchAppByName("App Real")
    check("MA-4c una app instalada con lanzador se despacha de verdad",
        okApp && mensajeApp.contains("Lanzada app 'App Real'"), mensajeApp)
    val despachado = FakeSystemServices.ultimIntent
    check("MA-4d el Intent despachado es MAIN/LAUNCHER, va al paquete exacto y usa NEW_TASK",
        despachado?.action == Intent.ACTION_MAIN &&
            despachado.hasCategory(Intent.CATEGORY_LAUNCHER) &&
            despachado.packageName == "com.ejemplo.app" &&
            despachado.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0,
        "action=${despachado?.action} package=${despachado?.packageName} flags=${despachado?.flags}")

    val intentAnterior = FakeSystemServices.ultimIntent
    FakePackages.manager.resolveInfos += ResolveInfo(
        ActivityInfo("com.ejemplo.vista"),
        "Sólo vista",
        Intent(Intent.ACTION_VIEW)
    )
    val appsVisibles = mobile.getInstalledApps().map { it.packageName }
    val (okFiltrada, mensajeFiltrada) = mobile.launchAppByName("Sólo vista")
    check("MA-4e una Activity sin MAIN/LAUNCHER no aparece ni se intenta abrir",
        "com.ejemplo.vista" !in appsVisibles && !okFiltrada &&
            mensajeFiltrada.contains("Ninguna app instalada coincide") &&
            FakeSystemServices.ultimIntent === intentAnterior,
        "apps=$appsVisibles detalle=$mensajeFiltrada")

    println("=== MA-5: Motor REAL, linterna y fallo de despacho ===")
    val camara = CameraManager()
    val (okSinFlash, mensajeSinFlash) = MobileActionEngine(ContextoCamara(camara))
        .executeActionIntent("toggle_flashlight", mapOf("state" to "on"))
    check("MA-5a sin cámara con flash no enciende nada",
        !okSinFlash && mensajeSinFlash.contains("No camera with flash found"), mensajeSinFlash)

    camara.cameraIdList = arrayOf("0")
    camara.getCameraCharacteristics("0").put(CameraCharacteristics.FLASH_INFO_AVAILABLE, true)
    camara.failSetTorchMode = true
    val (okFlashDenegado, mensajeFlashDenegado) = MobileActionEngine(ContextoCamara(camara))
        .executeActionIntent("toggle_flashlight", mapOf("state" to "on"))
    check("MA-5b si el sistema rechaza el LED no informa éxito",
        !okFlashDenegado && mensajeFlashDenegado.contains("El sistema rechazó"), mensajeFlashDenegado)

    val (okDenegado, mensajeDenegado) = MobileActionEngine(ContextoQueRechaza())
        .executeActionIntent("google_search", mapOf("query" to "CLAW"))
    check("MA-5c una excepción al despachar se convierte en fallo",
        !okDenegado && mensajeDenegado.contains("Intent dispatch error"), mensajeDenegado)

    FakePackages.reset()
    println()
    println(if (failures == 0) "RESULTADO MOTOR-ACCION-REAL: 0 FAIL" else "RESULTADO MOTOR-ACCION-REAL: $failures FAIL")
    if (failures != 0) kotlin.system.exitProcess(1)
}
