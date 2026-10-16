package com.example.clawcode.core.storage

import android.content.Context
import android.os.Environment
import android.os.StatFs
import java.io.File

data class ModelStorageItem(
    val id: String,
    val name: String,
    val sizeMb: Float,
    val path: String,
    val fileCount: Int,
    val lastModified: String
)

data class StorageOverview(
    val modelsStorageMb: Float,
    val cacheStorageMb: Float,
    val internalDataStorageMb: Float,
    val freeDeviceStorageGb: Float,
    val totalDeviceStorageGb: Float,
    val modelItems: List<ModelStorageItem>
)

/**
 * Medición de un vaciado de caché, no una promesa. `bytesLiberados` es la diferencia real entre el
 * tamaño antes y después de borrar, y `directoriosSinVaciar` cuenta los que siguen teniendo algo.
 */
data class ResultadoLimpieza(
    val bytesAntes: Long,
    val bytesDespues: Long,
    val directoriosSinVaciar: Int
) {
    val bytesLiberados: Long get() = (bytesAntes - bytesDespues).coerceAtLeast(0L)
    val limpio: Boolean get() = directoriosSinVaciar == 0
}

class DiskSpaceManager(private val context: Context) {

    private val modelStorage = ModelStorage(context)

    /** Las tres cachés que la app puede vaciar por su cuenta. */
    fun cachesDelContexto(): List<File> =
        listOfNotNull(context.cacheDir, context.externalCacheDir, context.codeCacheDir)

    fun getStorageOverview(): StorageOverview {
        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        val modelsFolder = File(baseDir, "models")
        val cacheFolder = context.cacheDir

        val modelsMb = calculateFolderSize(modelsFolder) / (1024f * 1024f)
        val cacheMb = calculateFolderSize(cacheFolder) / (1024f * 1024f)
        val internalMb = calculateFolderSize(context.filesDir) / (1024f * 1024f)

        // StatFs for device storage. El fallback anterior era 16,4 / 128,0 GB "típicos de un
        // Vivo": si StatFs lanzaba una excepción, la pantalla mostraba esas dos cifras como si
        // hubieran sido medidas. -1 significa "sin medir" y las pantallas lo traducen así.
        var freeGb = -1f
        var totalGb = -1f
        try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val blockSize = stat.blockSizeLong
            val availableBlocks = stat.availableBlocksLong
            val totalBlocks = stat.blockCountLong

            freeGb = (availableBlocks * blockSize) / (1024f * 1024f * 1024f)
            totalGb = (totalBlocks * blockSize) / (1024f * 1024f * 1024f)
        } catch (e: Exception) {
            // Se conserva -1: sin lectura de StatFs no hay cifra que mostrar.
        }

        // List models
        val modelItems = mutableListOf<ModelStorageItem>()
        if (modelsFolder.exists() && modelsFolder.isDirectory) {
            modelsFolder.listFiles()?.forEach { file ->
                if (file.name != "downloads") {
                    val size = if (file.isDirectory) calculateFolderSize(file) else file.length()
                    val dateStr = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", java.util.Locale.getDefault()).format(java.util.Date(file.lastModified()))
                    
                    modelItems.add(
                        ModelStorageItem(
                            id = file.name,
                            // Se muestra el nombre real de la carpeta del fichero. Antes se traducían
                            // los contenidos por subcadena («qwen» -> «Qwen 3.5 / 2.5 GGUF Local»,
                            // «llama» -> «Llama 3 Instruct 4-bit»), etiquetas de producto que nadie
                            // leyó nunca de la cabecera GGUF: la pantalla afirmaba una identidad y
                            // una cuantización que el disco no demuestra.
                            name = file.name,
                            sizeMb = size / (1024f * 1024f),
                            path = file.absolutePath,
                            // Mismo criterio que sizeMb: ficheros contados en profundidad, no el
                            // número de entradas de primer nivel (que mezclaba carpetas y ficheros).
                            fileCount = countFilesRecursivo(file),
                            lastModified = dateStr
                        )
                    )
                }
            }
        }

        return StorageOverview(
            modelsStorageMb = modelsMb,
            cacheStorageMb = cacheMb,
            internalDataStorageMb = internalMb,
            freeDeviceStorageGb = freeGb,
            totalDeviceStorageGb = totalGb,
            modelItems = modelItems
        )
    }

    /**
     * Vacía las cachés y devuelve si de verdad quedaron vacías.
     *
     * Antes la función terminaba con `true` sin consultar el resultado de `deleteRecursively()`
     * (guardaba el intento en un `var freed` que nadie leía), así que la pantalla podía anunciar
     * «Caché temporal eliminada exitosamente» aunque no se hubiera borrado un solo byte. Ahora el
     * booleano sale de la medición de [ResultadoLimpieza].
     */
    fun clearCache(): Boolean = vaciarCaches(cachesDelContexto()).limpio

    /**
     * Mide el vaciado sobre la lista de directorios que se le pase (por defecto las cachés reales),
     * así el resultado se puede comprobar con ficheros de verdad en lugar de creerle al código.
     */
    fun vaciarCaches(directorios: List<File> = cachesDelContexto()): ResultadoLimpieza {
        val existentes = directorios.filter { it.exists() }
        val antes = existentes.sumOf { calculateFolderSize(it) }
        existentes.forEach { dir ->
            dir.deleteRecursively()
            runCatching { dir.mkdirs() }
        }
        val despues = existentes.sumOf { calculateFolderSize(it) }
        return ResultadoLimpieza(
            bytesAntes = antes,
            bytesDespues = despues,
            directoriosSinVaciar = existentes.count { calculateFolderSize(it) > 0L }
        )
    }

    fun deleteModel(modelId: String): Boolean {
        return modelStorage.deleteModel(modelId)
    }

    private fun calculateFolderSize(folder: File?): Long {
        if (folder == null || !folder.exists()) return 0L
        var size = 0L
        if (folder.isDirectory) {
            folder.listFiles()?.forEach { child ->
                size += if (child.isDirectory) calculateFolderSize(child) else child.length()
            }
        } else {
            size = folder.length()
        }
        return size
    }

    /**
     * Ficheros reales bajo `folder`, en profundidad. Un directorio que el sistema no deja listar
     * cuenta 0: no se le devuelve 1 «por si acaso», que era lo que hacía la versión anterior con
     * `listFiles()?.size ?: 1`.
     */
    private fun countFilesRecursivo(folder: File): Int {
        if (!folder.exists()) return 0
        if (!folder.isDirectory) return 1
        return folder.listFiles()?.sumOf { countFilesRecursivo(it) } ?: 0
    }
}
