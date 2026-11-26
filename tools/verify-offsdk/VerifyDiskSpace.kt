package verify

import android.app.Application
import android.content.FakeFileDirs
import com.example.clawcode.core.storage.DiskSpaceManager
import java.io.File

/**
 * DiskSpaceManager llevaba un contador de estado que nadie medía: `clearCache()` guardaba el intento
 * en un `var freed` que no se leía, descartaba el `Boolean` de `deleteRecursively()` y devolvía
 * `true` siempre. La pantalla de almacenamiento traducía ese `true` en «Caché temporal eliminada
 * exitosamente», anunciando un resultado que nunca se calculó. Aquí se mide el borrado sobre
 * ficheros reales del arnés.
 *
 * Dos cosas más, por el mismo criterio («existe != funciona»):
 *  - El nombre de un modelo instalado se inventaba por subcadena del nombre de la carpeta
 *    («qwen» -> «Qwen 3.5 / 2.5 GGUF Local»). Nadie lee la cabecera GGUF, así que la pantalla
 *    afirmaba una identidad y una cuantización no medidas.
 *  - `fileCount` mezclaba criterios con `sizeMb` (conteo de primer nivel frente a tamaño recursivo) y
 *    devolvía 1 cuando el directorio no se podía listar.
 *
 * Lo que este arnés NO prueba: la rama en la que el sistema operativo rechaza un borrado. La JVM
 * abre los ficheros con `FILE_SHARE_DELETE` y `File.setReadOnly()` tampoco impide que `File.delete()`
 * borre, así que no se puede fabricar el fallo sin mentir. Se comprueba la proyección
 * (`directoriosSinVaciar > 0` implica `limpio == false`) y que las cifras salen del disco midiendo
 * dos veces sobre la misma caché. Que un `/data/data/...` real no se pueda vaciar queda
 * NO VERIFICADO fuera del dispositivo.
 */

private var failures = 0

private fun check(nombre: String, condicion: Boolean, detalle: String) {
    if (condicion) println("  PASS  $nombre -> $detalle")
    else { failures++; println("  FAIL  $nombre -> $detalle") }
}

private fun escribir(file: File, bytes: Int): File {
    file.parentFile?.mkdirs()
    file.writeText("x".repeat(bytes))
    return file
}

fun main() {
    println("=== DS-1: vaciarCaches mide los bytes que de verdad se liberan ===")
    FakeFileDirs.clearAll()
    val contexto = Application()
    val gestor = DiskSpaceManager(contexto)
    val caches = gestor.cachesDelContexto()
    check("el manager expone las cachés que dice vaciar", caches.size == 3, "caches=${caches.map { it.name }}")

    caches.forEachIndexed { i, dir -> escribir(File(dir, "bloque-$i.bin"), 1000) }
    escribir(File(caches[0], "sub/nivel-profundo.bin"), 500)
    val esperado = caches.sumOf { dir -> dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } }
    check("hay bytes que liberar antes de limpiar", esperado == 3500L, "bytes en caché=$esperado")

    val resultado = gestor.vaciarCaches(caches)
    check("bytesAntes es la suma real de lo que había", resultado.bytesAntes == esperado,
        "bytesAntes=${resultado.bytesAntes}")
    check("bytesLiberados es la diferencia medida, no una cifra fija",
        resultado.bytesLiberados == esperado && resultado.bytesDespues == 0L,
        "liberados=${resultado.bytesLiberados} despues=${resultado.bytesDespues}")
    check("ningún directorio quedó sin vaciar", resultado.directoriosSinVaciar == 0,
        "sinVaciar=${resultado.directoriosSinVaciar}")
    check("los ficheros desaparecieron del disco",
        caches.all { it.walkTopDown().filter { f -> f.isFile }.toList().isEmpty() },
        "ficheros restantes por caché=" +
            caches.joinToString(",") { it.walkTopDown().count { f -> f.isFile }.toString() })
    check("clearCache() sale del resultado medido, no de un literal",
        resultado.limpio && gestor.clearCache(), "limpio=${resultado.limpio}")

    println()
    println("=== DS-2: `limpio` es una proyección del conteo, no un literal ===")
    // Se comprueba por las dos mitades del arreglo: (a) la proyección --si algún directorio no se
    // vació, `limpio` tiene que ser false--, y (b) que las cifras salen del disco: el segundo
    // vaciado sobre la misma caché ya no puede anunciar los mismos bytes liberados.
    val retenido = com.example.clawcode.core.storage.ResultadoLimpieza(
        bytesAntes = 1000L, bytesDespues = 800L, directoriosSinVaciar = 1
    )
    check("un directorio sin vaciar hace limpio = false", !retenido.limpio, "limpio=${retenido.limpio}")
    check("bytesLiberados es la resta de lo medido", retenido.bytesLiberados == 200L,
        "liberados=${retenido.bytesLiberados}")
    check("sin directorios sin vaciar es lo único que da éxito",
        com.example.clawcode.core.storage.ResultadoLimpieza(0L, 0L, 0).limpio,
        "sinVaciar=0 -> limpio=true")

    FakeFileDirs.clearAll()
    val contexto2 = Application()
    val gestor2 = DiskSpaceManager(contexto2)
    val caches2 = gestor2.cachesDelContexto()
    caches2.forEach { escribir(File(it, "dos.bin"), 700) }
    val primera = gestor2.vaciarCaches(caches2)
    val segunda = gestor2.vaciarCaches(caches2)
    check("el primer vaciado libera lo que había (2100 bytes)", primera.bytesLiberados == 2100L,
        "primera=${primera.bytesLiberados}")
    check("el segundo no inventa nada: no quedaba nada que liberar",
        segunda.bytesAntes == 0L && segunda.bytesLiberados == 0L,
        "segunda antes=${segunda.bytesAntes} liberados=${segunda.bytesLiberados}")
    check("las dos lecturas son distintas, o sea que miden el disco y no un constante",
        primera.bytesLiberados != segunda.bytesLiberados,
        "${primera.bytesLiberados} vs ${segunda.bytesLiberados}")

    println()
    println("=== DS-3: el nombre y el conteo de un modelo instalado son los reales ===")
    FakeFileDirs.clearAll()
    val contexto3 = Application()
    val gestor3 = DiskSpaceManager(contexto3)
    val base = File(contexto3.getExternalFilesDir(null), "models")
    val carpeta = File(base, "qwen3.5-3b-q4_k_m")
    escribir(File(carpeta, "model.gguf"), 4096)
    escribir(File(carpeta, "extra/tokenizer.dat"), 1024)
    escribir(File(base, "downloads/otro.part"), 128)

    val resumen = gestor3.getStorageOverview()
    val item = resumen.modelItems.firstOrNull { it.id == "qwen3.5-3b-q4_k_m" }
    check("la carpeta aparece con el nombre real del disco", item?.name == "qwen3.5-3b-q4_k_m",
        "name=${item?.name}")
    check("ya no se inventa una etiqueta de producto por subcadena",
        item?.name?.contains("GGUF Local") == false, "name=${item?.name}")
    check("fileCount cuenta ficheros en profundidad, igual que sizeMb", item?.fileCount == 2,
        "fileCount=${item?.fileCount}")
    check("sizeMb sale del tamaño real de la carpeta", item != null && item.sizeMb > 0f,
        "sizeMb=${item?.sizeMb}")
    check("la carpeta downloads no se lista como modelo instalado",
        resumen.modelItems.none { it.id == "downloads" }, "ids=${resumen.modelItems.map { it.id }}")

    println()
    println("=== DS-4: StatFs se consulta; si falla, la cifra dice 'sin medir' ===")
    val stat = android.os.StatFs(android.os.Environment.getDataDirectory().path)
    val blockSize = stat.blockSizeLong
    val totalEsperado = (stat.blockCountLong * blockSize) / (1024f * 1024f * 1024f)
    val libreEsperado = (stat.availableBlocksLong * blockSize) / (1024f * 1024f * 1024f)
    check("el total del dispositivo coincide con la lectura directa de StatFs",
        resumen.totalDeviceStorageGb > 0f &&
            kotlin.math.abs(resumen.totalDeviceStorageGb - totalEsperado) < 0.02f,
        "totalGb=${resumen.totalDeviceStorageGb} statFs=$totalEsperado")
    check("el libre coincide con StatFs dentro de lo que puede cambiar durante la prueba",
        resumen.freeDeviceStorageGb >= 0f &&
            kotlin.math.abs(resumen.freeDeviceStorageGb - libreEsperado) < 1f,
        "libreGb=${resumen.freeDeviceStorageGb} statFs=$libreEsperado")

    FakeFileDirs.clearAll()
    println()
    if (failures == 0) println("TODAS LAS PRUEBAS PASARON") else println("$failures PRUEBAS FALLARON")
    if (failures != 0) kotlin.system.exitProcess(1)
}
