package verify

import android.app.Application
import android.content.FakePrefsDisk
import android.graphics.Bitmap
import com.example.clawcode.viewmodel.ClawViewModel

// Arnés de la captura de cámara real (tarea #58). Cubre dos cosas distintas:
//
//  1) CONDUCTA, sobre el ClawViewModel y el ClawEngine REALES: la imagen que devuelve el contrato
//     del sistema se escribe en disco y lo que entra al chat son las cifras medidas de ese fichero.
//     El stub de android.graphics.Bitmap es funcional (escribe bytes de verdad y lanza si el bitmap
//     ya se recicló), así que el camino de éxito y el de fallo se pueden ejecutar, no describir.
//
//  2) FUENTE, sobre los ficheros que compile.sh NO compila (MainActivity y el MobileActionEngine
//     real). Que el lanzador esté registrado y que el motor deje de prometer lo que no hace sólo se
//     puede comprobar leyendo el texto: antes de esto la rama hacía context.startActivity() de
//     ACTION_IMAGE_CAPTURE, Android lo denegaba y el chat lo disfrazaba de éxito.
//
// Lo que NO prueba: el selector de cámara real, el permiso efímero que concede el contrato ni que
// la foto se vea en pantalla. Eso es del asedio en el teléfono.
//
// Ejecutar: bash run.sh verify.VerifyCapturaKt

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

private val MEDIDA = Regex("""(\d+) bytes escritos en (\S+\.png)""")
private val DIMENSION = Regex("""(\d+)x(\d+) px""")

/** Burbujas de JARVIS que llegaron después de la instantánea `antes`. */
private fun nuevas(vm: ClawViewModel, antes: Set<String>) =
    vm.engine.chatMessages.value.filter { it.sender == "JARVIS" && it.id !in antes }

/**
 * Cuerpo exacto de una rama de `when`, medido por profundidad de llaves desde la primera `{`
 * tras `desde`. Recortar 2000 caracteres "a ojo" se comería la rama siguiente, y en este fichero
 * la siguiente (`open_github_repository`) sí usa context.startActivity(): el assert aprobaría la
 * mentira por haber leído de más.
 */
private fun cuerpoRama(texto: String, desde: Int): String {
    val apertura = texto.indexOf('{', desde)
    if (apertura < 0) return ""
    var profundidad = 0
    for (i in apertura until texto.length) {
        when (texto[i]) {
            '{' -> profundidad++
            '}' -> profundidad--
        }
        if (profundidad == 0) return texto.substring(apertura, i + 1)
    }
    return texto.substring(apertura)
}

/**
 * Quita las líneas de comentario íntegras (las que empiezan por doble barra o por asterisco). No
 * usa un limpiador genérico porque en el motor esos dos caracteres también aparecen dentro de
 * literales — el esquema https y el MIME de la búsqueda de música terminado en asterisco — y cortar
 * por ellos borraría código. Los comentarios de final de línea se conservan a propósito: si alguien
 * vuelve a escribir "startActivity" en uno dentro de esta rama, el assert debe saltar, no callar.
 */
private fun sinComentariosDeLinea(texto: String): String =
    texto.lines().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
        .joinToString("\n")

fun main() {
    println("=== CA-1..CA-6: la foto real llega al chat con las cifras de su fichero ===")
    FakePrefsDisk.reset()
    val app = Application()
    val vm = ClawViewModel(app)
    val antes = vm.engine.chatMessages.value.map { it.id }.toSet()
    vm.recibirCapturaDeCamara(Bitmap.crearPrueba(anchoPx = 640, altoPx = 480))

    val nuevas1 = nuevas(vm, antes)
    check("CA-1 la captura añade EXACTAMENTE una burbuja de JARVIS",
        nuevas1.size == 1, "${nuevas1.size} burbujas nuevas: ${nuevas1.map { it.text.take(40) }}")
    val texto = nuevas1.firstOrNull()?.text ?: ""
    val medida = MEDIDA.find(texto)
    check("CA-2 el texto reporta ruta y bytes medidos, no una cifra escrita a mano",
        medida != null, medida?.value ?: "sin 'N bytes escritos en ruta' en el texto")

    val fichero = medida?.groupValues?.get(2)?.let { java.io.File(it) }
    val bytesTexto = medida?.groupValues?.get(1)?.toLongOrNull()
    check("CA-3 el fichero existe y su tamaño en disco ES el número que leyó el usuario",
        fichero != null && fichero.isFile && bytesTexto != null && fichero.length() == bytesTexto,
        "disco=" + (fichero?.length() ?: -1L) + " texto=" + bytesTexto)
    val dim = DIMENSION.find(texto)
    check("CA-4 las dimensiones del texto son las del bitmap devuelto por el contrato",
        dim?.groupValues?.get(1) == "640" && dim?.groupValues?.get(2) == "480",
        dim?.value ?: "sin dimensiones")
    check("CA-5 declara que nadie analizó la imagen (no hay OCR ni visión)",
        texto.contains("Nadie la analizó") && texto.contains("no hay OCR"),
        texto.takeLast(70))
    check("CA-6 dice además que es la vista previa, no la foto completa del sensor",
        texto.contains("vista previa") && texto.contains("no la foto completa"),
        "el texto no se calla la limitación del contrato")

    println()
    println("=== CA-7: persistencia — el turno de la foto sobrevive al reinicio ===")
    val vm2 = ClawViewModel(Application())
    check("CA-7 el historial restaurado contiene la burbuja de la captura",
        vm2.engine.chatMessages.value.any { it.text.contains("bytes escritos en") },
        vm2.engine.chatMessages.value.count { it.sender == "JARVIS" } .toString() + " burbujas tras restaurar")

    println()
    println("=== CA-8..CA-10: sin imagen y con la escritura fallida ===")
    val antes2 = vm.engine.chatMessages.value.map { it.id }.toSet()
    vm.recibirCapturaDeCamara(null)
    val cancelada = nuevas(vm, antes2)
    check("CA-8 cerrar la cámara sin foto añade una burbuja y no inventa un fichero",
        cancelada.size == 1 && !cancelada[0].text.contains(".png") &&
            cancelada[0].text.contains("se cerró sin devolver imagen"),
        cancelada.firstOrNull()?.text?.take(80) ?: "${cancelada.size} burbujas")

    val antes3 = vm.engine.chatMessages.value.map { it.id }.toSet()
    val riciclado = Bitmap.crearPrueba(anchoPx = 128, altoPx = 96)
    riciclado.recycle()
    vm.recibirCapturaDeCamara(riciclado)
    val fallida = nuevas(vm, antes3)
    check("CA-9 si el PNG no se puede escribir el chat dice el motivo real (no 'foto guardada')",
        fallida.size == 1 && fallida[0].text.contains("no se pudo escribir") &&
            fallida[0].text.contains("recycled"),
        fallida.firstOrNull()?.text?.take(120) ?: "${fallida.size} burbujas")
    val almacen = app.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES)
        ?: error("el stub no entrega almacén externo")
    val huerfanas = (almacen.listFiles { f -> f.name.startsWith("captura-") && f.length() == 0L })
        ?: emptyArray()
    check("CA-10 el fichero a medio escribir se borra: no queda un PNG de 0 bytes",
        huerfanas.isEmpty(), huerfanas.joinToString { it.name }.ifEmpty { "0 ficheros vacios" })

    println()
    println("=== CA-11..CA-15: invariantes de fuente (compile.sh no compila estas rutas) ===")
    val activity = fuente("MainActivity.kt")
    check("CA-11 MainActivity registra el contrato de cámara del sistema",
        activity.contains("registerForActivityResult(ActivityResultContracts.TakePicturePreview())") &&
            activity.contains("viewModel.recibirCapturaDeCamara(bitmap)"),
        "launcher + entrega del bitmap al ViewModel")
    check("CA-12 el lanzador se inyecta en el motor y se suelta al destruir la pantalla",
        // launch(null), no launch(Unit): TakePicturePreview se resuelve como
        // ActivityResultContract<Void?, Bitmap?> en androidx.activity, y pasarle Unit es un error de
        // tipos que solo ve Gradle — compile.sh no compila MainActivity.
        activity.contains("mobileActionEngine.lanzadorCaptura = { lanzadorCaptura.launch(null) }") &&
            activity.contains("viewModel.mobileActionEngine.lanzadorCaptura = null"),
        "registro en onCreate y limpieza en onDestroy")

    val motor = fuente("engine/MobileActionEngine.kt")
    val inicioRama = Regex("\"take_photo_camera\" ->").find(motor)?.range?.first
        ?: error("no se encuentra la rama take_photo_camera")
    val cuerpo = sinComentariosDeLinea(cuerpoRama(motor, inicioRama))
    check("CA-13 la rama de cámara no lanza su propio Intent: sin startActivity en esa ruta",
        cuerpo.isNotBlank() && !cuerpo.contains("startActivity") &&
            !cuerpo.contains("ACTION_IMAGE_CAPTURE") && !cuerpo.contains("CameraModule"),
        "el intent que el sistema deniega desapareció del código de la rama (${cuerpo.length} chars leidos)")
    check("CA-14 sin lanzador registrado la acción informa false en lugar de simular el éxito",
        Regex("lanzador == null[\\s\\S]{0,700}?Pair\\(\\s*false").containsMatchIn(cuerpo),
        "la pantalla que no registró el lanzador no puede dar un falso positivo")

    val manifiesto = fuente("../../../../AndroidManifest.xml")
        .let { if (it.contains("android.permission.CAMERA")) it else error("CAMERA fuera del manifiesto") }
    val motorCodigo = sinComentariosDeLinea(motor)
    check("CA-15 CAMERA se queda: la linterna la necesita y la captura va por el contrato",
        manifiesto.contains("android.permission.CAMERA") &&
            motorCodigo.contains("setTorchMode") && !motorCodigo.contains("ACTION_IMAGE_CAPTURE"),
        "permiso declarado + CameraManager usado de verdad + cero intents propios de captura")

    println()
    if (failures == 0) println("RESULTADO CAMARA: 0 FAIL")
    else println("RESULTADO CAMARA: $failures FAIL")
    if (failures != 0) kotlin.system.exitProcess(1)
}
