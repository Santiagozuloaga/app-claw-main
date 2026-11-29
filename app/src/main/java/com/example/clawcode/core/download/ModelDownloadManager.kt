package com.example.clawcode.core.download

import android.system.Os
import com.example.clawcode.core.integrity.ResultadoIntegridad
import com.example.clawcode.core.integrity.Sha256Verifier
import com.example.clawcode.core.model.DownloadStatus
import com.example.clawcode.core.model.ModelDescriptor
import com.example.clawcode.core.model.ModelDownloadProgress
import com.example.clawcode.core.storage.ModelStorage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Properties
import java.util.concurrent.TimeUnit

private data class MetadatoParcial(
    val url: String,
    val talla: Long,
    val sha256: String,
    val offset: Long,
    val etag: String,
    val ultimaModificacion: String
) {
    val validador: Pair<String, String>?
        get() = when {
            etag.isNotBlank() -> "ETag" to etag
            ultimaModificacion.isNotBlank() -> "Last-Modified" to ultimaModificacion
            else -> null
        }

    fun compatible(model: ModelDescriptor, offset: Long): Boolean =
        url == model.downloadUrl &&
            talla == model.sizeBytes &&
            sha256 == model.sha256.trim().lowercase() &&
            this.offset in 0..offset
}

class ModelDownloadManager(private val storage: ModelStorage) {

    private val _downloadProgresses = MutableStateFlow<Map<String, ModelDownloadProgress>>(emptyMap())
    val downloadProgresses: StateFlow<Map<String, ModelDownloadProgress>> = _downloadProgresses.asStateFlow()

    private val lifecycleLock = Any()
    private val activeDownloadJobs = mutableMapOf<String, Job>()
    private val pendingDownloadJobs = mutableMapOf<String, Job>()
    private val activeDownloadCalls = mutableMapOf<String, Call>()
    private val pausedStateMap = mutableMapOf<String, Boolean>()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun startOrResumeDownload(
        model: ModelDescriptor,
        scope: CoroutineScope,
        onComplete: (Boolean) -> Unit
    ) {
        synchronized(lifecycleLock) {
            val previousJob = activeDownloadJobs[model.id]
            val pendingJob = pendingDownloadJobs[model.id]
            if (pendingJob?.isActive == true) return
            if (pendingJob != null && !pendingJob.isActive) pendingDownloadJobs.remove(model.id)
            if (previousJob?.isActive == true && pausedStateMap[model.id] != true) return

            val esperarPrevio = previousJob?.isActive == true && pausedStateMap[model.id] == true
            pausedStateMap[model.id] = esperarPrevio
            val nuevoTrabajo = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                val downloadJob = coroutineContext[Job]!!
                previousJob?.join()
                if (esperarPrevio) {
                    synchronized(lifecycleLock) {
                        if (pendingDownloadJobs[model.id] !== downloadJob || !downloadJob.isActive) return@launch
                        pendingDownloadJobs.remove(model.id)
                        activeDownloadJobs[model.id] = downloadJob
                        pausedStateMap[model.id] = false
                    }
                }
                val chunkFile = storage.getDownloadChunkFile(model.id)
                val targetBytes = model.sizeBytes

                synchronized(lifecycleLock) {
                    if (!isDescargaVigente(model.id, downloadJob)) return@launch
                    _downloadProgresses.update { current ->
                        current + (model.id to ModelDownloadProgress(
                            modelId = model.id,
                            bytesDownloaded = 0L,
                            totalBytes = targetBytes,
                            progressPercent = 0f,
                            downloadSpeedKbps = 0L,
                            status = DownloadStatus.DOWNLOADING
                        ))
                    }
                }
                if (targetBytes <= 0L) {
                    failDownload(
                        model.id,
                        downloadJob,
                        "Talla inválida (${targetBytes} bytes): debe ser mayor que cero. " +
                            "No se abre red ni se instala el modelo.",
                        onComplete
                    )
                    return@launch
                }

                var existingBytes = synchronized(lifecycleLock) {
                    if (!isDescargaVigente(model.id, downloadJob)) return@launch
                    val storedBytes = if (chunkFile.exists()) chunkFile.length() else 0L
                    val meta = if (chunkFile.exists()) leerMetadatoParcial(chunkFile) else null
                    val reanudable = storedBytes > 0L && storedBytes < targetBytes &&
                        meta != null && meta.compatible(model, storedBytes) && meta.validador != null
                    if (storedBytes > targetBytes || (storedBytes > 0L && storedBytes < targetBytes && !reanudable)) {
                        if (chunkFile.exists()) FileOutputStream(chunkFile, false).use { }
                        borrarMetadatoParcial(chunkFile)
                        0L
                    } else {
                        storedBytes
                    }
                }

                synchronized(lifecycleLock) {
                    if (!isDescargaVigente(model.id, downloadJob)) return@launch
                    _downloadProgresses.update { current ->
                        current + (model.id to ModelDownloadProgress(
                            modelId = model.id,
                            bytesDownloaded = existingBytes,
                            totalBytes = targetBytes,
                            progressPercent = (existingBytes.toFloat() / targetBytes * 100f).coerceAtMost(100f),
                            downloadSpeedKbps = 0L,
                            status = DownloadStatus.DOWNLOADING
                        ))
                    }
                }

                var currentBytes = existingBytes
                try {
                    if (currentBytes == targetBytes) {
                        finalizarDescarga(model, chunkFile, targetBytes, currentBytes, downloadJob, onComplete)
                        return@launch
                    }
                    val outputStream = synchronized(lifecycleLock) {
                        if (!isDescargaVigente(model.id, downloadJob)) return@launch
                        FileOutputStream(chunkFile, true)
                    }

                    try {
                        if (!model.downloadUrl.startsWith("http")) {
                            failDownload(
                                model.id,
                                downloadJob,
                                "El descriptor '${model.name}' no trae URL de descarga " +
                                    "http(s) real ('${model.downloadUrl}'). Sin URL no hay pesos que instalar; " +
                                    "esta build no simula descargas.",
                                onComplete
                            )
                            return@launch
                        }

                        var permitirReanudacion = existingBytes > 0L
                        var metaVigente = if (permitirReanudacion) leerMetadatoParcial(chunkFile) else null
                        var validadorActual: Pair<String, String>? = null
                        var bytesAlInicio = currentBytes
                        var descargaCompletada = false
                        val downloadStartedAt = System.currentTimeMillis()

                        for (intento in 0..1) {
                            val offset = if (permitirReanudacion) currentBytes else 0L
                            var reiniciar = false
                            var llamadaHttp: Call? = null
                            try {
                                val requestBuilder = Request.Builder().url(model.downloadUrl).get()
                                if (offset > 0L) {
                                    requestBuilder.header("Range", "bytes=$offset-")
                                    metaVigente?.validador?.let { requestBuilder.header("If-Range", it.second) }
                                }
                                val llamada = httpClient.newCall(requestBuilder.build())
                                llamadaHttp = llamada
                                synchronized(lifecycleLock) {
                                    if (!isDescargaVigente(model.id, downloadJob)) return@launch
                                    activeDownloadCalls[model.id] = llamada
                                }

                                llamada.execute().use { respuesta ->
                                    if (!isDescargaVigente(model.id, downloadJob)) return@launch
                                    when {
                                        respuesta.code == 412 && offset > 0L -> reiniciar = true
                                        respuesta.code == 412 -> throw IOException(
                                            "HTTP 412 al descargar '${model.name}' sin una representación previa."
                                        )
                                        respuesta.code == 200 -> reiniciar = offset > 0L
                                        respuesta.code != 206 -> throw IOException(
                                            "Respuesta HTTP ${respuesta.code} inesperada al descargar '${model.name}'."
                                        )
                                    }
                                    if (reiniciar) return@use

                                    val body = respuesta.body
                                        ?: throw IOException("La respuesta HTTP no trae cuerpo descargable")
                                    val contenido = respuesta.header("Content-Range")?.trim().orEmpty()
                                    if (respuesta.code == 206) {
                                        val match = Regex("^bytes (\\d+)-(\\d+)/(\\d+)$").matchEntire(contenido)
                                        val start = match?.groupValues?.get(1)?.toLongOrNull()
                                        val end = match?.groupValues?.get(2)?.toLongOrNull()
                                        val total = match?.groupValues?.get(3)?.toLongOrNull()
                                        if (start != offset || end != targetBytes - 1L || total != targetBytes) {
                                            throw IOException(
                                                "Content-Range inválido '$contenido': se esperaba " +
                                                    "bytes $offset-${targetBytes - 1}/$targetBytes."
                                            )
                                        }
                                        val esperados = end!! - start!! + 1L
                                        if (body.contentLength() >= 0L && body.contentLength() != esperados) {
                                            throw IOException(
                                                "Content-Length ${body.contentLength()} no coincide con los " +
                                                    "$esperados bytes del rango 206."
                                            )
                                        }
                                        val validadorRecibido = validadorDeRespuesta(respuesta)
                                        val validadorSolicitado = metaVigente?.validador
                                        if (offset > 0L && (validadorSolicitado == null ||
                                            validadorRecibido != validadorSolicitado)
                                        ) {
                                            reiniciar = true
                                            return@use
                                        }
                                    } else if (body.contentLength() >= 0L && body.contentLength() > targetBytes) {
                                        throw IOException(
                                            "La respuesta declara ${body.contentLength()} bytes y supera la talla " +
                                                "anunciada de $targetBytes bytes. No se instala."
                                        )
                                    }

                                    validadorActual = validadorDeRespuesta(respuesta)
                                    val meta = MetadatoParcial(
                                        url = model.downloadUrl,
                                        talla = targetBytes,
                                        sha256 = model.sha256.trim().lowercase(),
                                        offset = offset,
                                        etag = respuesta.header("ETag")?.trim().orEmpty(),
                                        ultimaModificacion = respuesta.header("Last-Modified")?.trim().orEmpty()
                                    )
                                    synchronized(lifecycleLock) {
                                        if (!isDescargaVigente(model.id, downloadJob)) return@launch
                                        guardarMetadatoParcial(chunkFile, meta)
                                    }

                                    val inputStream = body.byteStream()
                                    val buffer = ByteArray(8192)
                                    var lastUpdateTime = System.currentTimeMillis()
                                    var lastUpdateBytes = currentBytes
                                    while (currentBytes < targetBytes) {
                                        val limiteLectura = minOf(buffer.size.toLong(), targetBytes - currentBytes).toInt()
                                        val bytesRead = inputStream.read(buffer, 0, limiteLectura)
                                        if (bytesRead == -1) break
                                        synchronized(lifecycleLock) {
                                            if (!isDescargaVigente(model.id, downloadJob)) return@launch
                                            outputStream.write(buffer, 0, bytesRead)
                                        }
                                        currentBytes += bytesRead

                                        val currentTime = System.currentTimeMillis()
                                        if (currentTime - lastUpdateTime > 500L) {
                                            val pct = (currentBytes.toFloat() / targetBytes * 100f).coerceAtMost(100f)
                                            val elapsedMs = (currentTime - lastUpdateTime).coerceAtLeast(1L)
                                            val speedKbps = (currentBytes - lastUpdateBytes) * 1000L / 1024L / elapsedMs
                                            publishProgress(model.id, downloadJob) {
                                                it.copy(
                                                    bytesDownloaded = currentBytes,
                                                    progressPercent = pct,
                                                    downloadSpeedKbps = speedKbps,
                                                    status = DownloadStatus.DOWNLOADING
                                                )
                                            }
                                            lastUpdateBytes = currentBytes
                                            lastUpdateTime = currentTime
                                        }
                                    }
                                    if (inputStream.read() != -1) {
                                        throw IOException("La transferencia supera la talla anunciada de $targetBytes bytes.")
                                    }
                                    if (currentBytes != targetBytes) {
                                        val prefijo = if (respuesta.code == 206) "El cuerpo 206 terminó" else "La transferencia terminó"
                                        throw IOException(
                                            "$prefijo con $currentBytes bytes de $targetBytes anunciados " +
                                                "por el manifiesto. No se instala un fichero incompleto."
                                        )
                                    }
                                }

                                if (reiniciar) {
                                    synchronized(lifecycleLock) {
                                        if (!isDescargaVigente(model.id, downloadJob)) return@launch
                                        outputStream.flush()
                                        outputStream.channel.truncate(0L)
                                        currentBytes = 0L
                                        bytesAlInicio = 0L
                                        borrarMetadatoParcial(chunkFile)
                                    }
                                    permitirReanudacion = false
                                    metaVigente = null
                                    validadorActual = null
                                    continue
                                }

                                descargaCompletada = true
                                val elapsedTotalMs = (System.currentTimeMillis() - downloadStartedAt).coerceAtLeast(1L)
                                val averageKbps = (currentBytes - bytesAlInicio) * 1000L / 1024L / elapsedTotalMs
                                publishProgress(model.id, downloadJob) {
                                    it.copy(
                                        bytesDownloaded = currentBytes,
                                        progressPercent = 100f,
                                        downloadSpeedKbps = averageKbps,
                                        status = DownloadStatus.DOWNLOADING
                                    )
                                }
                                break
                            } catch (ce: CancellationException) {
                                guardarMetadatoTrasFallo(
                                    chunkFile, model, currentBytes,
                                    validadorActual ?: metaVigente?.validador, downloadJob
                                )
                                throw ce
                            } catch (e: Exception) {
                                guardarMetadatoTrasFallo(
                                    chunkFile, model, currentBytes,
                                    validadorActual ?: metaVigente?.validador, downloadJob
                                )
                                failDownload(
                                    model.id,
                                    downloadJob,
                                    "La descarga real falló (${e.javaClass.simpleName}: " +
                                        "${e.message ?: "sin mensaje"}). No se simulan pesos locales.",
                                    onComplete
                                )
                                return@launch
                            } finally {
                                synchronized(lifecycleLock) {
                                    if (activeDownloadCalls[model.id] === llamadaHttp) {
                                        activeDownloadCalls.remove(model.id)
                                    }
                                }
                                runCatching { llamadaHttp?.cancel() }
                            }
                        }

                        if (!descargaCompletada) {
                            throw IOException("No se pudo completar la descarga tras reiniciar la representación.")
                        }
                    } finally {
                        outputStream.close()
                    }

                    if (!isDescargaVigente(model.id, downloadJob)) return@launch
                    finalizarDescarga(model, chunkFile, targetBytes, currentBytes, downloadJob, onComplete)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    failDownload(
                        model.id,
                        downloadJob,
                        e.localizedMessage ?: "Error de descarga en red",
                        onComplete
                    )
                }
            }
            if (esperarPrevio) pendingDownloadJobs[model.id] = nuevoTrabajo
            else activeDownloadJobs[model.id] = nuevoTrabajo
            nuevoTrabajo.start()
        }
    }

    private fun isDescargaVigente(modelId: String, downloadJob: Job): Boolean =
        synchronized(lifecycleLock) {
            activeDownloadJobs[modelId] === downloadJob &&
                downloadJob.isActive &&
                pausedStateMap[modelId] != true
        }

    private fun finalizarDescarga(
        model: ModelDescriptor,
        chunkFile: java.io.File,
        targetBytes: Long,
        downloadedBytes: Long,
        downloadJob: Job,
        onComplete: (Boolean) -> Unit
    ) {
        if (targetBytes <= 0L) {
            failDownload(model.id, downloadJob, "Talla inválida: no se instala el modelo.", onComplete)
            return
        }
        publishProgress(model.id, downloadJob) {
            it.copy(
                status = DownloadStatus.VERIFYING,
                bytesDownloaded = downloadedBytes,
                progressPercent = 100f
            )
        }

        val finalModelFile = storage.getModelFile(model.id, "model.gguf")
        val talla = Sha256Verifier.verifySize(chunkFile, targetBytes)
        val shaDeclarado = model.sha256.isNotBlank()
        val hash = if (shaDeclarado) {
            Sha256Verifier.verifyFileHash(chunkFile, model.sha256)
        } else {
            ResultadoIntegridad.SIN_REFERENCIA
        }
        val rechazado = talla != ResultadoIntegridad.VERIFICADO ||
            (shaDeclarado && hash != ResultadoIntegridad.VERIFICADO)
        val notaIntegridad = if (!shaDeclarado && talla == ResultadoIntegridad.VERIFICADO) {
            "AVISO: sólo se verificó la talla; contenido no verificado porque el manifiesto " +
                "no trae un SHA-256."
        } else {
            null
        }

        synchronized(lifecycleLock) {
            if (activeDownloadJobs[model.id] !== downloadJob ||
                !downloadJob.isActive ||
                pausedStateMap[model.id] == true
            ) return

            if (rechazado) {
                val descartado = !chunkFile.exists() || chunkFile.delete()
                borrarMetadatoParcial(chunkFile)
                val motivo = when {
                    shaDeclarado && hash == ResultadoIntegridad.SIN_REFERENCIA ->
                        "El manifiesto trae un SHA-256 inválido; no se puede verificar el contenido."
                    shaDeclarado -> "El SHA-256 no coincide con el contenido descargado."
                    else -> "La talla no coincide con el manifiesto."
                }
                val mensaje = if (descartado) {
                    "Error de integridad: $motivo Archivo descartado."
                } else {
                    "Error de integridad: $motivo No se pudo eliminar el .part rechazado."
                }
                _downloadProgresses.update { map ->
                    val current = map[model.id] ?: return@update map
                    map + (model.id to current.copy(status = DownloadStatus.ERROR, errorMessage = mensaje))
                }
                onComplete(false)
                return
            }

            if (!borrarMetadatoParcial(chunkFile)) {
                failDownload(
                    model.id,
                    downloadJob,
                    "La descarga se verificó, pero no se pudo eliminar su sidecar. No se instala.",
                    onComplete
                )
                return
            }
            try {
                Os.rename(chunkFile.absolutePath, finalModelFile.absolutePath)
            } catch (e: Exception) {
                failDownload(
                    model.id,
                    downloadJob,
                    "La descarga se verificó, pero no se pudo mover el archivo temporal " +
                        "a la carpeta de modelos. Se conserva el .part para reintentar.",
                    onComplete
                )
                return
            }
            _downloadProgresses.update { map ->
                val current = map[model.id] ?: return@update map
                map + (model.id to current.copy(
                    status = DownloadStatus.INSTALLED,
                    progressPercent = 100f,
                    errorMessage = notaIntegridad
                ))
            }
            onComplete(true)
        }
    }

    private fun publishProgress(
        modelId: String,
        downloadJob: Job,
        update: (ModelDownloadProgress) -> ModelDownloadProgress
    ) {
        synchronized(lifecycleLock) {
            if (activeDownloadJobs[modelId] !== downloadJob || !downloadJob.isActive) return
            _downloadProgresses.update { map ->
                val current = map[modelId] ?: return@update map
                map + (modelId to update(current))
            }
        }
    }

    private fun failDownload(
        modelId: String,
        downloadJob: Job,
        reason: String,
        onComplete: (Boolean) -> Unit
    ) {
        synchronized(lifecycleLock) {
            if (activeDownloadJobs[modelId] !== downloadJob ||
                !downloadJob.isActive ||
                pausedStateMap[modelId] == true
            ) return
            _downloadProgresses.update { map ->
                val current = map[modelId] ?: return@update map
                map + (modelId to current.copy(
                    status = DownloadStatus.ERROR,
                    errorMessage = reason
                ))
            }
            onComplete(false)
        }
    }

    private fun archivoMetadatoParcial(chunkFile: File): File =
        File(chunkFile.parentFile, "${chunkFile.name}.meta")

    private fun leerMetadatoParcial(chunkFile: File): MetadatoParcial? {
        val metaFile = archivoMetadatoParcial(chunkFile)
        if (!metaFile.isFile) return null
        return runCatching {
            val propiedades = Properties()
            metaFile.inputStream().use { propiedades.load(it) }
            MetadatoParcial(
                url = propiedades.getProperty("url") ?: error("url ausente"),
                talla = propiedades.getProperty("size")?.toLongOrNull() ?: error("talla inválida"),
                sha256 = propiedades.getProperty("sha256").orEmpty(),
                offset = propiedades.getProperty("offset")?.toLongOrNull() ?: error("offset inválido"),
                etag = propiedades.getProperty("etag").orEmpty(),
                ultimaModificacion = propiedades.getProperty("lastModified").orEmpty()
            )
        }.getOrNull()
    }

    private fun guardarMetadatoParcial(chunkFile: File, meta: MetadatoParcial) {
        val propiedades = Properties()
        propiedades.setProperty("url", meta.url)
        propiedades.setProperty("size", meta.talla.toString())
        propiedades.setProperty("sha256", meta.sha256)
        propiedades.setProperty("offset", meta.offset.toString())
        propiedades.setProperty("etag", meta.etag)
        propiedades.setProperty("lastModified", meta.ultimaModificacion)
        archivoMetadatoParcial(chunkFile).outputStream().use { propiedades.store(it, null) }
    }

    private fun borrarMetadatoParcial(chunkFile: File): Boolean {
        val metaFile = archivoMetadatoParcial(chunkFile)
        return !metaFile.exists() || metaFile.delete()
    }

    private fun guardarMetadatoTrasFallo(
        chunkFile: File,
        model: ModelDescriptor,
        offset: Long,
        validador: Pair<String, String>?,
        downloadJob: Job
    ) {
        if (offset <= 0L) return
        synchronized(lifecycleLock) {
            if (activeDownloadJobs[model.id] !== downloadJob) return
            runCatching {
                guardarMetadatoParcial(
                    chunkFile,
                    MetadatoParcial(
                        url = model.downloadUrl,
                        talla = model.sizeBytes,
                        sha256 = model.sha256.trim().lowercase(),
                        offset = offset,
                        etag = validador?.takeIf { it.first == "ETag" }?.second.orEmpty(),
                        ultimaModificacion = validador?.takeIf { it.first == "Last-Modified" }?.second.orEmpty()
                    )
                )
            }
        }
    }

    private fun validadorDeRespuesta(respuesta: Response): Pair<String, String>? =
        respuesta.header("ETag")?.trim()?.takeIf { it.isNotBlank() }?.let { "ETag" to it }
            ?: respuesta.header("Last-Modified")?.trim()?.takeIf { it.isNotBlank() }
                ?.let { "Last-Modified" to it }

    fun pauseDownload(modelId: String) {
        val llamada: Call?
        synchronized(lifecycleLock) {
            pausedStateMap[modelId] = true
            activeDownloadJobs[modelId]?.cancel()
            pendingDownloadJobs.remove(modelId)?.cancel()
            llamada = activeDownloadCalls.remove(modelId)
            _downloadProgresses.update { map ->
                val current = map[modelId]
                if (current != null) {
                    map + (modelId to current.copy(status = DownloadStatus.PAUSED))
                } else map
            }
        }
        llamada?.cancel()
    }

    fun cancelAndDeleteDownload(modelId: String) {
        val llamada: Call?
        synchronized(lifecycleLock) {
            pausedStateMap[modelId] = true
            activeDownloadJobs.remove(modelId)?.cancel()
            pendingDownloadJobs.remove(modelId)?.cancel()
            llamada = activeDownloadCalls.remove(modelId)
            borrarMetadatoParcial(storage.getDownloadChunkFile(modelId))
            storage.deleteModel(modelId)
            _downloadProgresses.update { map ->
                map - modelId
            }
        }
        llamada?.cancel()
    }
}
