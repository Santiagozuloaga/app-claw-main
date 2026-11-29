package verify

import android.app.Application
import com.example.clawcode.core.manifest.ManifestParser
import com.example.clawcode.core.manifest.ModelManifest
import com.example.clawcode.core.manifest.ModelManifestFile
import com.example.clawcode.core.repository.ModelRepository
import java.io.File

private var failures = 0

private fun check(nombre: String, condicion: Boolean, detalle: String) {
    if (condicion) println("  PASS  $nombre -> $detalle")
    else {
        failures++
        println("  FAIL  $nombre -> $detalle")
    }
}

private fun rechazoManifiesto(nombre: String, json: String, fragmento: String) {
    val error = runCatching { ManifestParser.parseManifest(json) }.exceptionOrNull()
    check(
        nombre,
        error is IllegalArgumentException && error.message?.contains(fragmento) == true,
        error?.message ?: "el parser aceptó el manifiesto inválido"
    )
}

private fun raizRepo(): File {
    var actual = File("").absoluteFile
    while (true) {
        if (File(actual, "app/src/main/java/com/example/clawcode").isDirectory) return actual
        actual = actual.parentFile ?: error("No se localiza la raíz del repositorio.")
    }
}

fun main() {
    println("=== VM-1: el parser rechaza manifiestos sin fichero válido ===")
    rechazoManifiesto(
        "VM-1a fichero ausente",
        """{"id":"sin-fichero","name":"Sin fichero"}""",
        "no declara ningún fichero"
    )
    rechazoManifiesto(
        "VM-1b lista de ficheros vacía",
        """{"id":"vacio","files":[]}""",
        "no declara ningún fichero"
    )
    rechazoManifiesto(
        "VM-1c nombre ausente",
        """{"id":"sin-nombre","files":[{"size":10,"sha256":""}]}""",
        "nombre"
    )
    rechazoManifiesto(
        "VM-1d nombre vacío",
        """{"id":"nombre-vacio","files":[{"name":"","size":10}]}""",
        "nombre"
    )
    rechazoManifiesto(
        "VM-1e nombre sólo espacios",
        """{"id":"nombre-espacios","files":[{"name":"   ","size":10}]}""",
        "nombre"
    )
    rechazoManifiesto(
        "VM-1f talla ausente",
        """{"id":"sin-talla","files":[{"name":"modelo.gguf"}]}""",
        "talla"
    )
    rechazoManifiesto(
        "VM-1g talla cero",
        """{"id":"talla-cero","files":[{"name":"modelo.gguf","size":0}]}""",
        "talla"
    )
    rechazoManifiesto(
        "VM-1h talla negativa",
        """{"id":"talla-negativa","files":[{"name":"modelo.gguf","size":-1}]}""",
        "talla"
    )

    println()
    println("=== VM-2: un manifiesto válido produce un descriptor sin inventar integridad ===")
    val sha = "a".repeat(64)
    val manifest = ManifestParser.parseManifest(
        """{"id":"valido","name":"Válido","author":"autor/repo","files":[{"name":"modelo.gguf","size":123,"sha256":"$sha"}]}"""
    )
    val descriptor = ManifestParser.toDescriptor(manifest)
    check("VM-2a conserva la talla y el SHA declarados", descriptor.sizeBytes == 123L && descriptor.sha256 == sha,
        "size=${descriptor.sizeBytes} sha=${descriptor.sha256}")
    check("VM-2b construye la URL del fichero real",
        descriptor.downloadUrl == "https://huggingface.co/autor/repo/resolve/main/modelo.gguf",
        descriptor.downloadUrl)

    val sinFichero = ModelManifest("x", "X", "1", "gguf", 1, 1, "a/b", emptyList())
    val errorDescriptor = runCatching { ManifestParser.toDescriptor(sinFichero) }.exceptionOrNull()
    check("VM-2c toDescriptor tampoco inventa un fichero de cero bytes",
        errorDescriptor is IllegalArgumentException && errorDescriptor.message?.contains("fichero") == true,
        errorDescriptor?.message ?: "se aceptó una lista vacía")
    val archivoInvalido = ModelManifestFile("modelo.gguf", 0L, "")
    val errorTalla = runCatching {
        ManifestParser.toDescriptor(sinFichero.copy(files = listOf(archivoInvalido)))
    }.exceptionOrNull()
    check("VM-2d toDescriptor rechaza una talla inválida construida a mano",
        errorTalla is IllegalArgumentException && errorTalla.message?.contains("talla") == true,
        errorTalla?.message ?: "se aceptó talla cero")

    println()
    println("=== VM-3: el catálogo y la UI declaran la ausencia de SHA ===")
    val repo = ModelRepository(Application())
    val modelos = repo.availableModels.value
    check("VM-3a el catálogo de fábrica tiene tres descriptores con talla positiva",
        modelos.size == 3 && modelos.all { it.sizeBytes > 0L }, "modelos=${modelos.size}")
    check("VM-3b los descriptores de fábrica no fingen un SHA",
        modelos.all { it.sha256.isBlank() }, "hashes=${modelos.map { it.sha256 }}")
    val ui = File(raizRepo(), "app/src/main/java/com/example/clawcode/ui/screens/ModelManagerScreen.kt").readText()
    check("VM-3c la UI declara contenido no verificado cuando falta SHA",
        ui.contains("contenido no verificado") && ui.contains("model.sha256.isBlank()"),
        "aviso visible y condición vinculada al descriptor")
    check("VM-3d la UI no anuncia verificación SHA sin referencia",
        !ui.contains("Verificando Hash SHA256"), "sin mensaje hash incondicional")

    println()
    if (failures == 0) println("RESULTADO MANIFIESTO: 0 FAIL") else println("RESULTADO MANIFIESTO: $failures FAIL")
    if (failures != 0) kotlin.system.exitProcess(1)
}
