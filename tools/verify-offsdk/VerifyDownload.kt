package verify

import android.app.Application
import android.system.Os
import com.example.clawcode.core.download.ModelDownloadManager
import com.example.clawcode.core.model.DownloadStatus
import com.example.clawcode.core.model.ModelDescriptor
import com.example.clawcode.core.storage.ModelStorage
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * `ModelDownloadManager` escribía bytes de relleno con `runSimulation()` y una velocidad de
 * `(15000..25000).random()` cuando el descriptor no tenía URL, y la app mostraba eso como
 * "modelo instalado". Aquí se comprueba que sólo se instala lo que llega por HTTP de verdad,
 * que la velocidad es medida y que sin URL real la descarga falla en lugar de fingirse.
 */

private var failures = 0

private fun check(name: String, condition: Boolean, detail: String) {
    if (condition) println("  PASS  $name -> $detail")
    else { failures++; println("  FAIL  $name -> $detail") }
}

private fun precondicion(name: String, condition: Boolean, detail: String) {
    check(name, condition, detail)
    if (!condition) throw IllegalStateException("Precondición fatal: $name -> $detail")
}

/**
 * Espera con tope a que el manager invoque onComplete. El estado terminal (INSTALLED / ERROR) se
 * escribe en el StateFlow antes de notificar al llamador, así que leer el booleano justo después de
 * ver el status competía con el callback y daba falsos FAIL intermitentes.
 */
private suspend fun awaitFlag(flag: java.util.concurrent.atomic.AtomicBoolean, capMs: Long = 5_000L): Boolean {
    val until = System.currentTimeMillis() + capMs
    while (!flag.get() && System.currentTimeMillis() < until) kotlinx.coroutines.delay(25)
    return flag.get()
}

private const val TOTAL_BYTES = 300_000

/** Bytes deterministas: si el fichero final no coincide byte a byte, nadie descargó nada. */
private fun expectedByte(index: Int): Byte = ((index * 31 + 7) % 251).toByte()

private fun sha256Real(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

private val HASH_FIXTURE = sha256Real(ByteArray(TOTAL_BYTES) { expectedByte(it) })

private fun cuerpoDeFuncion(fuente: String, nombre: String): String? =
    Regex("(?ms)^    fun ${Regex.escape(nombre)}\\([^\\n]*\\) \\{.*?^    \\}")
        .find(fuente)?.value

private fun cancelaLlamadaActiva(fuente: String, nombre: String): Boolean =
    cuerpoDeFuncion(fuente, nombre)?.contains("llamada?.cancel()") == true

private class FakeModelServer {
    val requests = mutableListOf<String>()
    private val executor = java.util.concurrent.Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable).apply { isDaemon = true }
    }

    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/modelo.gguf") { exchange ->
            requests.add(exchange.requestHeaders.getFirst("Range") ?: "sin Range")
            val from = requests.last().takeIf { it.startsWith("bytes=") }
                ?.removePrefix("bytes=")?.takeWhile { it.isDigit() }?.toLongOrNull() ?: 0L
            val bytes = ByteArray((TOTAL_BYTES - from).toInt()) { i -> expectedByte(from.toInt() + i) }
            exchange.sendResponseHeaders(if (from > 0L) 206 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        setExecutor(executor)
        start()
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/modelo.gguf"
    fun stop() {
        server.stop(0)
        executor.shutdownNow()
    }
}

private class RangeResponseServer(
    private val ignoreRange: Boolean = false,
    private val invalidContentRange: Boolean = false
) {
    val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
    val ifRanges = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val executor = java.util.concurrent.Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable).apply { isDaemon = true }
    }

    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/rango.gguf") { exchange ->
            requests.add(exchange.requestHeaders.getFirst("Range") ?: "sin Range")
            ifRanges.add(exchange.requestHeaders.getFirst("If-Range") ?: "sin If-Range")
            val bytes = if (invalidContentRange) {
                ByteArray(FIRST_CHUNK_BYTES) { expectedByte(it) }
            } else {
                ByteArray(TOTAL_BYTES) { expectedByte(it) }
            }
            val status = if (ignoreRange || requests.last() == "sin Range") 200 else 206
            if (invalidContentRange) {
                exchange.responseHeaders.add("Content-Range", "bytes 0-${FIRST_CHUNK_BYTES - 1}/$TOTAL_BYTES")
            }
            exchange.responseHeaders.add("ETag", "\"v1\"")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        setExecutor(executor)
        start()
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/rango.gguf"
    fun stop() {
        server.stop(0)
        executor.shutdownNow()
    }
}

private class OversizedResponseServer(private val chunked: Boolean) {
    private val executor = java.util.concurrent.Executors.newFixedThreadPool(1) { runnable ->
        Thread(runnable).apply { isDaemon = true }
    }

    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/grande.gguf") { exchange ->
            val bytes = ByteArray(TOTAL_BYTES + 100) { expectedByte(it) }
            exchange.sendResponseHeaders(200, if (chunked) 0L else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        setExecutor(executor)
        start()
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/grande.gguf"
    fun stop() {
        server.stop(0)
        executor.shutdownNow()
    }
}

/**
 * Repartidor que corta la transferencia: sirve la mitad de los bytes que anuncia el manifiesto y
 * cierra el stream sin error de lectura. Se responde en chunked (largo desconocido) para que el
 * lector termine con `-1` limpio en lugar de lanzar: la talla de referencia la da el descriptor
 * (`ModelDescriptor.sizeBytes`, o sea el manifiesto), no una cabecera HTTP, y así es como el caso
 * se presentaba en el teléfono. Era el caso que dejaba el progreso colgado en DOWNLOADING para
 * siempre, sin llamar a `onComplete`.
 */
private class TruncatedModelServer(private val servedBytes: Int) {
    private val executor = java.util.concurrent.Executors.newFixedThreadPool(1) { runnable ->
        Thread(runnable).apply { isDaemon = true }
    }

    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/corte.gguf") { exchange ->
            val bytes = ByteArray(servedBytes) { i -> expectedByte(i) }
            exchange.sendResponseHeaders(200, 0L)
            exchange.responseBody.use { it.write(bytes) }
        }
        setExecutor(executor)
        start()
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/corte.gguf"
    fun stop() {
        server.stop(0)
        executor.shutdownNow()
    }
}

private class ResumeScenarioServer(
    private val mode: String,
    private val partialValidator: String? = "\"v1\"",
    private val chunked: Boolean = true,
    private val bodyDelta: Int = 0,
    private val rangeEnd: Long = TOTAL_BYTES - 1L,
    private val rangeTotal: String = TOTAL_BYTES.toString(),
    private val contentLengthOverride: Long? = null,
    private val responseETag: String = "\"v1\"",
    private val validatorHeader: String = "ETag",
    private val prepararParcial: Boolean = true
) {
    val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
    val ifRanges = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val executor = java.util.concurrent.Executors.newFixedThreadPool(1) { runnable ->
        Thread(runnable).apply { isDaemon = true }
    }

    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/escenario.gguf") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range") ?: "sin Range"
            requests.add(range)
            ifRanges.add(exchange.requestHeaders.getFirst("If-Range") ?: "sin If-Range")
            val from = range.takeIf { it.startsWith("bytes=") }
                ?.removePrefix("bytes=")?.takeWhile { it.isDigit() }?.toLongOrNull() ?: 0L
            if (prepararParcial && requests.size == 1) {
                val bytes = ByteArray(FIRST_CHUNK_BYTES) { expectedByte(it) }
                if (partialValidator != null) exchange.responseHeaders.add("ETag", partialValidator)
                exchange.sendResponseHeaders(200, 0L)
                exchange.responseBody.use { it.write(bytes) }
                return@createContext
            }
            if (range == "sin Range" || mode == "200") {
                val bytes = ByteArray(TOTAL_BYTES) { expectedByte(it) }
                exchange.responseHeaders.add("ETag", "\"v2\"")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                return@createContext
            }
            if (mode == "412") {
                exchange.sendResponseHeaders(412, -1L)
                exchange.close()
                return@createContext
            }
            val tamano = (rangeEnd - from + 1L + bodyDelta).toInt()
            val bytes = ByteArray(tamano) { expectedByte(from.toInt() + it) }
            exchange.responseHeaders.add("Content-Range", "bytes $from-$rangeEnd/$rangeTotal")
            exchange.responseHeaders.add(validatorHeader, responseETag)
            val largo = if (chunked) 0L else contentLengthOverride ?: bytes.size.toLong()
            exchange.sendResponseHeaders(206, largo)
            exchange.responseBody.use { it.write(bytes) }
        }
        setExecutor(executor)
        start()
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/escenario.gguf"
    fun stop() {
        server.stop(0)
        executor.shutdownNow()
    }
}

private class BlockingResumeServer {
    val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
    val ifRanges = java.util.concurrent.CopyOnWriteArrayList<String>()
    val firstChunkWritten = CountDownLatch(1)
    val releaseFirst = CountDownLatch(1)
    val secondRequestStarted = CountDownLatch(1)
    @Volatile var onSecondRequest: (() -> Unit)? = null
    private val sockets = java.util.concurrent.CopyOnWriteArrayList<Socket>()
    private val firstRequestHandled = AtomicBoolean(false)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val acceptThread = thread(start = true, isDaemon = true, name = "servidor-reanudacion") {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            sockets.add(socket)
            thread(start = true, isDaemon = true, name = "cliente-reanudacion") {
                atender(socket)
            }
        }
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.localPort}/reanudacion.gguf"

    private fun atender(socket: Socket) {
        socket.use {
            val reader = it.getInputStream().bufferedReader(Charsets.US_ASCII)
            val requestLine = reader.readLine() ?: throw IOException("petición vacía")
            if (!requestLine.startsWith("GET /reanudacion.gguf ")) {
                throw IOException("petición inesperada: $requestLine")
            }
            var range = "sin Range"
            var ifRange = "sin If-Range"
            while (true) {
                val line = reader.readLine() ?: throw IOException("cabeceras incompletas")
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    range = line.substringAfter(':').trim()
                }
                if (line.startsWith("If-Range:", ignoreCase = true)) {
                    ifRange = line.substringAfter(':').trim()
                }
            }
            requests.add(range)
            ifRanges.add(ifRange)
            val from = range.takeIf { it.startsWith("bytes=") }
                ?.removePrefix("bytes=")?.takeWhile { it.isDigit() }?.toLongOrNull() ?: 0L
            val primera = firstRequestHandled.compareAndSet(false, true)
            val bytes = if (primera) {
                ByteArray(FIRST_CHUNK_BYTES) { expectedByte(it) }
            } else {
                onSecondRequest?.invoke()
                secondRequestStarted.countDown()
                ByteArray((TOTAL_BYTES - from).toInt()) { i -> expectedByte(from.toInt() + i) }
            }
            val contentLength = if (primera) TOTAL_BYTES.toLong() else bytes.size.toLong()
            val contentRange = if (primera) "" else
                "Content-Range: bytes $from-${from + contentLength - 1}/$TOTAL_BYTES\r\n"
            val status = if (primera) "200 OK" else "206 Partial Content"
            val headers = "HTTP/1.1 $status\r\n" +
                "Content-Type: application/octet-stream\r\n" +
                "Content-Length: $contentLength\r\n" +
                contentRange +
                "ETag: \"v1\"\r\n" +
                "Connection: close\r\n\r\n"
            val output = it.getOutputStream()
            output.write(headers.toByteArray(Charsets.US_ASCII))
            output.write(bytes)
            output.flush()
            if (primera) {
                firstChunkWritten.countDown()
                releaseFirst.await()
            }
        }
    }

    fun stop() {
        releaseFirst.countDown()
        server.close()
        sockets.forEach { runCatching { it.close() } }
        acceptThread.join(1_000)
    }
}

private const val FIRST_CHUNK_BYTES = 40_000

private fun descriptor(url: String, id: String = "m-real") = ModelDescriptor(
    id = id,
    name = "Modelo de prueba",
    version = "1",
    sizeBytes = TOTAL_BYTES.toLong(),
    sha256 = HASH_FIXTURE,
    downloadUrl = url
)

private fun archivoMeta(parte: File): File = File(parte.parentFile, "${parte.name}.meta")

private fun offsetMeta(parte: File): Long? = runCatching {
    val propiedades = Properties()
    archivoMeta(parte).inputStream().use { propiedades.load(it) }
    propiedades.getProperty("offset")?.toLongOrNull()
}.getOrNull()

private fun escribirMeta(
    parte: File,
    model: ModelDescriptor,
    offset: Long,
    etag: String = "\"v1\"",
    ultimaModificacion: String = "",
    url: String = model.downloadUrl,
    talla: Long = model.sizeBytes,
    sha256: String = model.sha256
) {
    val propiedades = Properties()
    propiedades.setProperty("url", url)
    propiedades.setProperty("size", talla.toString())
    propiedades.setProperty("sha256", sha256.trim().lowercase())
    propiedades.setProperty("offset", offset.toString())
    propiedades.setProperty("etag", etag)
    propiedades.setProperty("lastModified", ultimaModificacion)
    archivoMeta(parte).outputStream().use { propiedades.store(it, null) }
}

private suspend fun awaitCondition(timeoutMs: Long, condition: () -> Boolean): Boolean {
    val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (System.nanoTime() < until) {
        if (condition()) return true
        delay(25)
    }
    return condition()
}

private fun aperturaBajoLock(fuente: String): Boolean = Regex(
    """synchronized\(lifecycleLock\)\s*\{\s*if\s*\(!isDescargaVigente\(model\.id,\s*downloadJob\)\)\s*return@launch\s*FileOutputStream\(chunkFile,\s*true\)\s*\}"""
).containsMatchIn(fuente)

private fun reanudacionEsperaIntentoPrevio(fuente: String): Boolean = Regex(
    """val downloadJob = coroutineContext\[Job\]!!\s*previousJob\?\.join\(\)"""
).containsMatchIn(fuente)

private fun relevoPendienteSeguro(fuente: String): Boolean {
    val arranque = fuente.indexOf("nuevoTrabajo.start()")
    val inicio = fuente.lastIndexOf("if (esperarPrevio)", arranque)
    val join = fuente.indexOf("previousJob?.join()")
    if (inicio < 0 || arranque < 0 || join < 0) return false
    val publicacion = fuente.substring(inicio, arranque)
    val fin = fuente.indexOf("val chunkFile", join).takeIf { it >= 0 } ?: fuente.length
    val bloque = fuente.substring(join, fin)
    val retirada = bloque.indexOf("pendingDownloadJobs.remove(model.id)")
    val promocion = bloque.indexOf("activeDownloadJobs[model.id] = downloadJob")
    val pendientePublicado = Regex(
        """if\s*\(esperarPrevio\)\s*pendingDownloadJobs\[model\.id\]\s*=\s*nuevoTrabajo\s*else\s*activeDownloadJobs\[model\.id\]\s*=\s*nuevoTrabajo"""
    ).containsMatchIn(publicacion)
    return pendientePublicado &&
        bloque.contains("pendingDownloadJobs[model.id] !== downloadJob") &&
        retirada >= 0 && promocion > retirada &&
        bloque.contains("pausedStateMap[model.id] = false")
}

private fun retiraTrabajoPendiente(fuente: String, nombre: String): Boolean =
    cuerpoDeFuncion(fuente, nombre)?.contains("pendingDownloadJobs.remove(modelId)?.cancel()") == true

private suspend fun awaitStatus(
    manager: ModelDownloadManager,
    modelId: String,
    timeoutMs: Long = 30_000
): ModelDownloadManagerProgressSnapshot {
    var waited = 0
    while (waited < timeoutMs) {
        val progress = manager.downloadProgresses.value[modelId]
        if (progress != null && progress.status != DownloadStatus.DOWNLOADING && progress.status != DownloadStatus.VERIFYING) {
            return ModelDownloadManagerProgressSnapshot(progress.bytesDownloaded, progress.totalBytes,
                progress.downloadSpeedKbps, progress.status, progress.errorMessage.orEmpty())
        }
        delay(100)
        waited += 100
    }
    val last = manager.downloadProgresses.value[modelId]
    return ModelDownloadManagerProgressSnapshot(
        last?.bytesDownloaded ?: -1L, last?.totalBytes ?: -1L, last?.downloadSpeedKbps ?: -1L,
        DownloadStatus.ERROR, "tiempo de espera agotado", timedOut = true
    )
}

data class ModelDownloadManagerProgressSnapshot(
    val bytes: Long,
    val total: Long,
    val speedKbps: Long,
    val status: DownloadStatus,
    val error: String,
    val timedOut: Boolean = false
)

private data class ResultadoDescarga(
    val snapshot: ModelDownloadManagerProgressSnapshot,
    val ok: Boolean,
    val callback: Boolean,
    val jobTerminado: Boolean
)

private suspend fun ejecutarDescarga(
    manager: ModelDownloadManager,
    model: ModelDescriptor,
    scope: CoroutineScope
): ResultadoDescarga {
    val ok = AtomicBoolean(false)
    val callback = AtomicBoolean(false)
    val job = scope.launch {
        manager.startOrResumeDownload(model, this) { exito ->
            ok.set(exito)
            callback.set(true)
        }
    }
    val notificado = awaitFlag(callback, capMs = 30_000L)
    val terminado = kotlinx.coroutines.withTimeoutOrNull(2_000L) {
        job.join()
        true
    } == true
    val progress = manager.downloadProgresses.value[model.id]
    val snapshot = ModelDownloadManagerProgressSnapshot(
        progress?.bytesDownloaded ?: -1L,
        progress?.totalBytes ?: -1L,
        progress?.downloadSpeedKbps ?: -1L,
        progress?.status ?: DownloadStatus.ERROR,
        progress?.errorMessage.orEmpty(),
        timedOut = !notificado
    )
    return ResultadoDescarga(snapshot, ok.get(), notificado, terminado)
}

private suspend fun verificarRechazo206(
    scope: CoroutineScope,
    id: String,
    caso: String,
    fragmentoError: String,
    tallaFinalEsperada: Long,
    chunked: Boolean = true,
    bodyDelta: Int = 0,
    rangeEnd: Long = TOTAL_BYTES - 1L,
    rangeTotal: String = TOTAL_BYTES.toString(),
    contentLengthOverride: Long? = null
) {
    val servidor = ResumeScenarioServer(
        mode = "206",
        chunked = chunked,
        bodyDelta = bodyDelta,
        rangeEnd = rangeEnd,
        rangeTotal = rangeTotal,
        contentLengthOverride = contentLengthOverride
    )
    val storage = ModelStorage(Application())
    val manager = ModelDownloadManager(storage)
    val model = descriptor(servidor.baseUrl, id)
    val parte = storage.getDownloadChunkFile(id)
    try {
        val primero = ejecutarDescarga(manager, model, scope)
        precondicion(
            "$caso preparación",
            primero.snapshot.status == DownloadStatus.ERROR && primero.callback && !primero.ok &&
                parte.length() == FIRST_CHUNK_BYTES.toLong() && offsetMeta(parte) == FIRST_CHUNK_BYTES.toLong(),
            "status=${primero.snapshot.status} part=${parte.length()} offset=${offsetMeta(parte)}"
        )
        val segundo = ejecutarDescarga(manager, model, scope)
        val destino = storage.getModelFile(id, "model.gguf")
        val bytes = parte.takeIf { it.isFile }?.readBytes() ?: ByteArray(0)
        check("$caso el 206 inválido publica ERROR y notifica fracaso",
            segundo.snapshot.status == DownloadStatus.ERROR && segundo.callback && !segundo.ok &&
                segundo.jobTerminado && segundo.snapshot.error.contains(fragmentoError),
            "status=${segundo.snapshot.status} callback=${segundo.callback} error=${segundo.snapshot.error.take(180)}")
        check("$caso no se instala el cuerpo inválido", !destino.exists(), "destino=${destino.exists()}")
        check("$caso el temporal no pasa del rango ni mezcla bytes",
            bytes.size.toLong() == tallaFinalEsperada && bytes.indices.all { bytes[it] == expectedByte(it) },
            "part=${bytes.size} esperado=$tallaFinalEsperada")
        check("$caso se enviaron Range e If-Range sin reintento oculto",
            servidor.requests.toList() == listOf("sin Range", "bytes=$FIRST_CHUNK_BYTES-") &&
                servidor.ifRanges.toList() == listOf("sin If-Range", "\"v1\""),
            "ranges=${servidor.requests.toList()} if_ranges=${servidor.ifRanges.toList()}")
    } finally {
        servidor.stop()
    }
}

private suspend fun verificarReinicioRepresentacion(
    scope: CoroutineScope,
    esperado: ByteArray,
    id: String,
    caso: String,
    mode: String,
    responseETag: String = "\"v1\""
) {
    val servidor = ResumeScenarioServer(
        mode = mode, responseETag = responseETag, prepararParcial = false
    )
    val storage = ModelStorage(Application())
    val manager = ModelDownloadManager(storage)
    val model = descriptor(servidor.baseUrl, id)
    val parte = storage.getDownloadChunkFile(id)
    parte.writeBytes(esperado.copyOf(FIRST_CHUNK_BYTES))
    escribirMeta(parte, model, FIRST_CHUNK_BYTES.toLong())
    try {
        val resultado = ejecutarDescarga(manager, model, scope)
        val destino = storage.getModelFile(id, "model.gguf")
        val bytes = destino.takeIf { it.isFile }?.readBytes()
        check("$caso reinicia y termina instalado con bytes exactos",
            resultado.snapshot.status == DownloadStatus.INSTALLED && resultado.callback && resultado.ok &&
                resultado.jobTerminado && bytes?.contentEquals(esperado) == true,
            "status=${resultado.snapshot.status} bytes=${destino.length()} exactos=${bytes?.contentEquals(esperado)}")
        check("$caso la segunda petición es completa y sin If-Range",
            servidor.requests.toList() == listOf("bytes=$FIRST_CHUNK_BYTES-", "sin Range") &&
                servidor.ifRanges.toList() == listOf("\"v1\"", "sin If-Range"),
            "ranges=${servidor.requests.toList()} if_ranges=${servidor.ifRanges.toList()}")
        check("$caso el reinicio consume temporal y sidecar",
            !parte.exists() && !archivoMeta(parte).exists(),
            "part=${parte.exists()} meta=${archivoMeta(parte).exists()}")
    } finally {
        servidor.stop()
    }
}

private suspend fun verificarLimitesDeTalla(scope: CoroutineScope, esperado: ByteArray) {
    println()
    println("=== DL-16: un .part sobredimensionado se reinicia sin pedir un rango imposible ===")
    val srvSobredimensionado = FakeModelServer()
    val storSobredimensionado = ModelStorage(Application())
    val mgrSobredimensionado = ModelDownloadManager(storSobredimensionado)
    val modSobredimensionado = descriptor(srvSobredimensionado.baseUrl, id = "m-part-sobredimensionado")
    val parteSobredimensionada = storSobredimensionado.getDownloadChunkFile(modSobredimensionado.id)
    parteSobredimensionada.writeBytes(ByteArray(TOTAL_BYTES + 100) { 9 })
    val okSobredimensionado = AtomicBoolean(false)
    val callbackSobredimensionado = AtomicBoolean(false)
    val jobSobredimensionado = scope.launch {
        mgrSobredimensionado.startOrResumeDownload(modSobredimensionado, this) { ok ->
            okSobredimensionado.set(ok)
            callbackSobredimensionado.set(true)
        }
    }
    val snapSobredimensionado = awaitStatus(mgrSobredimensionado, modSobredimensionado.id)
    awaitFlag(callbackSobredimensionado)
    jobSobredimensionado.join()
    val destinoSobredimensionado = storSobredimensionado.getModelFile(modSobredimensionado.id, "model.gguf")
    check("DL-16a el temporal reiniciado termina instalado con bytes exactos",
        snapSobredimensionado.status == DownloadStatus.INSTALLED && okSobredimensionado.get() &&
            destinoSobredimensionado.readBytes().contentEquals(esperado),
        "status=${snapSobredimensionado.status} bytes=${destinoSobredimensionado.length()}")
    check("DL-16b no se solicita Range desde una posición posterior a la talla",
        srvSobredimensionado.requests == listOf("sin Range"), "ranges=${srvSobredimensionado.requests}")
    check("DL-16c la instalación consume el temporal anterior", !parteSobredimensionada.exists(),
        "part=${parteSobredimensionada.length()} bytes")
    srvSobredimensionado.stop()

    println()
    println("=== DL-17: un Content-Length mayor que la talla falla antes de escribir ===")
    val srvContentLength = OversizedResponseServer(chunked = false)
    val storContentLength = ModelStorage(Application())
    val mgrContentLength = ModelDownloadManager(storContentLength)
    val modContentLength = descriptor(srvContentLength.baseUrl, id = "m-content-length-grande")
    val parteContentLength = storContentLength.getDownloadChunkFile(modContentLength.id)
    val okContentLength = AtomicBoolean(true)
    val callbackContentLength = AtomicBoolean(false)
    val jobContentLength = scope.launch {
        mgrContentLength.startOrResumeDownload(modContentLength, this) { ok ->
            okContentLength.set(ok)
            callbackContentLength.set(true)
        }
    }
    val snapContentLength = awaitStatus(mgrContentLength, modContentLength.id)
    awaitFlag(callbackContentLength)
    jobContentLength.join()
    check("DL-17a la cabecera sobredimensionada publica ERROR y notifica fracaso",
        snapContentLength.status == DownloadStatus.ERROR && callbackContentLength.get() && !okContentLength.get() &&
            snapContentLength.error.contains("supera la talla"),
        "status=${snapContentLength.status} error=${snapContentLength.error.take(180)}")
    check("DL-17b no se escribe ningún byte antes de rechazar la cabecera",
        parteContentLength.length() == 0L, "part=${parteContentLength.length()} bytes")
    check("DL-17c no aparece un modelo instalado",
        !storContentLength.getModelFile(modContentLength.id, "model.gguf").exists(),
        "destino=${storContentLength.getModelFile(modContentLength.id, "model.gguf").exists()}")
    srvContentLength.stop()

    println()
    println("=== DL-18: una transferencia chunked no puede superar la talla anunciada ===")
    val srvChunked = OversizedResponseServer(chunked = true)
    val storChunked = ModelStorage(Application())
    val mgrChunked = ModelDownloadManager(storChunked)
    val modChunked = descriptor(srvChunked.baseUrl, id = "m-chunked-grande")
    val parteChunked = storChunked.getDownloadChunkFile(modChunked.id)
    val okChunked = AtomicBoolean(true)
    val callbackChunked = AtomicBoolean(false)
    val jobChunked = scope.launch {
        mgrChunked.startOrResumeDownload(modChunked, this) { ok ->
            okChunked.set(ok)
            callbackChunked.set(true)
        }
    }
    val snapChunked = awaitStatus(mgrChunked, modChunked.id)
    awaitFlag(callbackChunked)
    jobChunked.join()
    val bytesChunked = parteChunked.takeIf { it.isFile }?.readBytes() ?: ByteArray(0)
    check("DL-18a el exceso detectado durante la lectura publica ERROR y notifica fracaso",
        snapChunked.status == DownloadStatus.ERROR && callbackChunked.get() && !okChunked.get() &&
            snapChunked.error.contains("supera la talla"),
        "status=${snapChunked.status} error=${snapChunked.error.take(180)}")
    check("DL-18b el temporal conserva exactamente la talla anunciada y su contenido coherente",
        bytesChunked.size == TOTAL_BYTES &&
            bytesChunked.indices.all { bytesChunked[it] == expectedByte(it) },
        "part=${bytesChunked.size} de $TOTAL_BYTES bytes")
    check("DL-18c no se instala el cuerpo sobredimensionado",
        !storChunked.getModelFile(modChunked.id, "model.gguf").exists(),
        "destino=${storChunked.getModelFile(modChunked.id, "model.gguf").exists()}")
    srvChunked.stop()
}

fun main() = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val esperado = ByteArray(TOTAL_BYTES) { expectedByte(it) }
    val hashCorrecto = java.security.MessageDigest.getInstance("SHA-256").digest(esperado)
        .joinToString("") { "%02x".format(it) }
    val fuenteDescargas = java.io.File(
        "../../app/src/main/java/com/example/clawcode/core/download/ModelDownloadManager.kt"
    ).takeIf { it.isFile }?.readText()
        ?: java.io.File(
            "../app-claw-main/app/src/main/java/com/example/clawcode/core/download/ModelDownloadManager.kt"
        ).readText()

    verificarDescargaBase(scope, esperado, hashCorrecto, fuenteDescargas)
    verificarTransferencias(scope, esperado, hashCorrecto)
    verificarIntegridad(scope, esperado, hashCorrecto, fuenteDescargas)
    verificarRelevoYReconciliacion(scope, esperado, fuenteDescargas)
    verificarAperturaYRangos(scope, esperado, fuenteDescargas)
    verificarRespuestasParciales(scope, esperado)

    scope.cancel()
    println()
    if (failures == 0) println("TODAS LAS PRUEBAS PASARON") else println("$failures PRUEBAS FALLARON")
    if (failures != 0) kotlin.system.exitProcess(1)
}

private suspend fun verificarDescargaBase(
    scope: CoroutineScope,
    esperado: ByteArray,
    hashCorrecto: String,
    fuenteDescargas: String
) {
    println("=== DL-1: una descarga real por HTTP instala exactamente los bytes servidos ===")
    val server = FakeModelServer()
    val storage = ModelStorage(Application())
    val manager = ModelDownloadManager(storage)
    val finished = AtomicBoolean(false)
    val model = descriptor(server.baseUrl)

    val job = scope.launch {
        manager.startOrResumeDownload(model, this) { ok -> finished.set(ok) }
    }
    val snapshot = awaitStatus(manager, model.id)
    job.join()

    check("la descarga terminó y informó éxito", finished.get() && snapshot.status == DownloadStatus.INSTALLED,
        "status=${snapshot.status} ok=${finished.get()}")
    check("el tamaño instalado es el que envió el servidor", snapshot.bytes == TOTAL_BYTES.toLong(),
        "bytes=${snapshot.bytes}")
    val installed = File(storage.getModelFolder(model.id), "model.gguf")
    check("el fichero instalado existe en el almacenamiento", installed.isFile, installed.path)
    check("la instalción no deja una segunda copia temporal del modelo",
        !storage.getDownloadChunkFile(model.id).exists(),
        "part=${storage.getDownloadChunkFile(model.id).length()} bytes")
    val onDisk = installed.readBytes()
    check("cada byte del fichero es el que llegó por la red (nada de relleno)",
        onDisk.size == TOTAL_BYTES && onDisk.indices.all { onDisk[it] == expectedByte(it) },
        "len=${onDisk.size} primeros=${onDisk.take(4).joinToString()}")
    check("la velocidad mostrada es medida, no el literal 18500 kbps",
        snapshot.speedKbps > 0 && snapshot.speedKbps != 18500L, "kbps=${snapshot.speedKbps}")
    server.stop()

    println()
    println("=== DL-2: un descriptor sin URL real ya no se 'descarga' a base de relleno ===")
    val storage2 = ModelStorage(Application())
    val manager2 = ModelDownloadManager(storage2)
    val ok2 = AtomicBoolean(true)
    val callback2 = AtomicBoolean(false)
    val noUrl = descriptor("huggingface://Qwen/Qwen3.5-3B-GGUF", id = "m-simulado")
    val job2 = scope.launch { manager2.startOrResumeDownload(noUrl, this) { ok -> ok2.set(ok); callback2.set(true) } }
    val snap2 = awaitStatus(manager2, noUrl.id)
    awaitFlag(callback2)
    job2.join()
    check("informa error en lugar de instalarse", snap2.status == DownloadStatus.ERROR && callback2.get() && !ok2.get(),
        "status=${snap2.status} callback=${callback2.get()} ok=${ok2.get()}")
    check("explica que no hay URL de descarga", snap2.error.contains("no trae URL"), snap2.error.take(180))
    check("no aparece ningún .gguf falso",
        !File(storage2.getModelFolder(noUrl.id), "model.gguf").exists(), "sin archivo instalado")

    println()
    println("=== DL-3: si el servidor no responde, no queda ningn modelo instalado ===")
    val storage3 = ModelStorage(Application())
    val manager3 = ModelDownloadManager(storage3)
    val ok3 = AtomicBoolean(true)
    val callback3 = AtomicBoolean(false)
    val dead = descriptor("http://127.0.0.1:11503/modelo.gguf", id = "m-muerto")
    val job3 = scope.launch { manager3.startOrResumeDownload(dead, this) { ok -> ok3.set(ok); callback3.set(true) } }
    val snap3 = awaitStatus(manager3, dead.id)
    awaitFlag(callback3)
    job3.join()
    check("la caída del servidor se reporta como error", snap3.status == DownloadStatus.ERROR && callback3.get() && !ok3.get(),
        "status=${snap3.status} callback=${callback3.get()} ok=${ok3.get()}")
    check("el mensaje dice que la descarga real falló", snap3.error.contains("descarga real falló"),
        snap3.error.take(180))
    check("no se instala ningún modelo",
        !File(storage3.getModelFolder(dead.id), "model.gguf").exists(), "sin archivo instalado")

    println()
    println("=== DL-4: con SHA-256 declarado, la integridad se comprueba de verdad ===")
    val srvOk = FakeModelServer()
    val storOk = ModelStorage(Application())
    val mgrOk = ModelDownloadManager(storOk)
    val modOk = descriptor(srvOk.baseUrl, id = "m-hash-bueno").copy(sha256 = hashCorrecto)
    val okVerdadero = AtomicBoolean(false)
    val callbackVerdadero = AtomicBoolean(false)
    scope.launch { mgrOk.startOrResumeDownload(modOk, this) { ok -> okVerdadero.set(ok); callbackVerdadero.set(true) } }
    val snapOk = awaitStatus(mgrOk, modOk.id)
    // El estado terminal se publica ANTES de que el manager invoque onComplete: sin esperar al
    // callback, la aserción del booleano lee un valor todavía sin escribir.
    awaitFlag(callbackVerdadero)
    check("con el hash correcto la instalación pasa", snapOk.status == DownloadStatus.INSTALLED && okVerdadero.get(),
        "status=${snapOk.status} ok=${okVerdadero.get()}")
    check("el fichero instalado sigue en su sitio", File(storOk.getModelFolder(modOk.id), "model.gguf").isFile,
        "presente")
    srvOk.stop()

    val srvMalo = FakeModelServer()
    val storMalo = ModelStorage(Application())
    val mgrMalo = ModelDownloadManager(storMalo)
    val modMalo = descriptor(srvMalo.baseUrl, id = "m-hash-malo")
        .copy(sha256 = "0".repeat(64))
    val okFalso = AtomicBoolean(true)
    val callbackFalso = AtomicBoolean(false)
    scope.launch { mgrMalo.startOrResumeDownload(modMalo, this) { ok -> okFalso.set(ok); callbackFalso.set(true) } }
    val snapMalo = awaitStatus(mgrMalo, modMalo.id)
    awaitFlag(callbackFalso)
    check("un hash que no corresponde impide dar el modelo por instalado",
        snapMalo.status == DownloadStatus.ERROR && !okFalso.get(),
        "status=${snapMalo.status} ok=${okFalso.get()}")
    check("el mensaje de integridad es cierto: el archivo se descarta",
        snapMalo.error.contains("integridad") &&
                !File(storMalo.getModelFolder(modMalo.id), "model.gguf").exists(),
        snapMalo.error.take(120))
    srvMalo.stop()

    println()
    println("=== DL-5: invariantes de la ruta de descarga y de la configuración de fábrica ===")
    check("la llamada HTTP se libera siempre y la respuesta se cierra con use",
        Regex("finally \\{[\\s\\S]*?activeDownloadCalls\\.remove\\(model\\.id\\)[\\s\\S]*?llamadaHttp\\?\\.cancel\\(\\)")
            .containsMatchIn(fuenteDescargas) &&
                fuenteDescargas.contains("llamada.execute().use { respuesta ->"),
        "cancel en finally y use de Response")
    val fixtureCancelBueno = """
        fun pauseDownload(modelId: String) {
            llamada?.cancel()
        }

        fun cancelAndDeleteDownload(modelId: String) {
            llamada?.cancel()
        }
    """.trimIndent().prependIndent("    ")
    val fixtureCancelAjeno = """
        fun pauseDownload(modelId: String) {
            pausedStateMap[modelId] = true
        }

        fun cancelAndDeleteDownload(modelId: String) {
            llamada?.cancel()
        }
    """.trimIndent().prependIndent("    ")
    check("el detector de cancelación no cruza a la función siguiente",
        cancelaLlamadaActiva(fixtureCancelBueno, "pauseDownload") &&
            !cancelaLlamadaActiva(fixtureCancelAjeno, "pauseDownload") &&
            cancelaLlamadaActiva(fixtureCancelAjeno, "cancelAndDeleteDownload"),
        "fixture buena aceptada y cancelación ajena rechazada")
    check("pausar y borrar cancelan la llamada activa",
        cancelaLlamadaActiva(fuenteDescargas, "pauseDownload") &&
            cancelaLlamadaActiva(fuenteDescargas, "cancelAndDeleteDownload"),
        "Call.cancel en ambos caminos")
    check("la conexión y la lectura tienen topes de espera",
        fuenteDescargas.contains(".connectTimeout(15, TimeUnit.SECONDS)") &&
            fuenteDescargas.contains(".readTimeout(30, TimeUnit.SECONDS)") &&
            fuenteDescargas.contains(".callTimeout(0, TimeUnit.MILLISECONDS)"),
        "connect=15s read=30s sin tope total")
    val indiceVerificacion = fuenteDescargas.indexOf("Sha256Verifier.verifySize(chunkFile")
    val indiceMovimiento = fuenteDescargas.indexOf("Os.rename(chunkFile.absolutePath, finalModelFile.absolutePath)")
    check("la integridad se verifica antes de mover el .part",
        indiceVerificacion >= 0 && indiceMovimiento > indiceVerificacion,
        "verificacion=$indiceVerificacion movimiento=$indiceMovimiento")
    check("la instalción no vuelve a copiar el modelo completo",
        !fuenteDescargas.contains("chunkFile.copyTo") && indiceMovimiento >= 0,
        "sin copyTo del .part")
    // Se comprueba el código, no los comentarios: una nota explica que existía runSimulation().
    val codigoDescargas = fuenteDescargas.lines().joinToString("\n") { it.substringBefore("//") }
    check("el descargador no vuelve a simular pesos", !codigoDescargas.contains("runSimulation"),
        "sin runSimulation en código")
    val configFabrica = com.example.clawcode.data.model.OllamaConfig()
    check("de fábrica la app no afirma ejecutar modelos en el dispositivo",
        !configFabrica.useOnDeviceLiteRTFallback, "useOnDeviceLiteRTFallback=${configFabrica.useOnDeviceLiteRTFallback}")

}

private suspend fun verificarTransferencias(
    scope: CoroutineScope,
    esperado: ByteArray,
    hashCorrecto: String
) {
    println()
    println("=== DL-6: transferencia cortada antes de la talla que anuncia el manifiesto ===")
    val mitad = TOTAL_BYTES / 2
    val srvCorto = TruncatedModelServer(mitad)
    val storCorto = ModelStorage(Application())
    val managerCorto = ModelDownloadManager(storCorto)
    val modCorto = descriptor(srvCorto.baseUrl, id = "m-cortado")
    val okCorto = AtomicBoolean(true)
    val terminoCorto = AtomicBoolean(false)
    val jobCorto = scope.launch {
        managerCorto.startOrResumeDownload(modCorto, this) { ok ->
            okCorto.set(ok); terminoCorto.set(true)
        }
    }
    val snapCorto = awaitStatus(managerCorto, modCorto.id, timeoutMs = 20_000)
    awaitFlag(terminoCorto, capMs = 5_000L)
    val llamo = terminoCorto.get()
    jobCorto.join()
    check("el progreso sale de DOWNLOADING y pasa a ERROR", snapCorto.status == DownloadStatus.ERROR,
        "status=${snapCorto.status}")
    check("onComplete corre y informa fracaso", llamo && !okCorto.get(),
        "llamo=$llamo ok=${okCorto.get()}")
    check("dice cuántos bytes llegaron de los que anunciaba el manifiesto",
        snapCorto.error.contains("$mitad bytes de $TOTAL_BYTES"), snapCorto.error.take(160))
    check("no se instala un fichero incompleto",
        !File(storCorto.getModelFolder(modCorto.id), "model.gguf").isFile,
        storCorto.getModelFolder(modCorto.id).absolutePath)
    check("el .part se conserva para poder reintentar",
        storCorto.getDownloadChunkFile(modCorto.id).length() == mitad.toLong(),
        "part=${storCorto.getDownloadChunkFile(modCorto.id).length()} bytes")
    srvCorto.stop()

    println()
    println("=== DL-7: un modelo existente se sustituye sin copiar el temporal ===")
    val srvReemplazo = FakeModelServer()
    val storReemplazo = ModelStorage(Application())
    val mgrReemplazo = ModelDownloadManager(storReemplazo)
    val modReemplazo = descriptor(srvReemplazo.baseUrl, id = "m-reemplazo").copy(sha256 = hashCorrecto)
    val destinoReemplazo = storReemplazo.getModelFile(modReemplazo.id, "model.gguf")
    destinoReemplazo.writeBytes(ByteArray(23) { 42 })
    val okReemplazo = AtomicBoolean(false)
    val callbackReemplazo = AtomicBoolean(false)
    val jobReemplazo = scope.launch {
        mgrReemplazo.startOrResumeDownload(modReemplazo, this) { ok ->
            okReemplazo.set(ok)
            callbackReemplazo.set(true)
        }
    }
    val snapReemplazo = awaitStatus(mgrReemplazo, modReemplazo.id)
    awaitFlag(callbackReemplazo)
    jobReemplazo.join()
    check("la sustitución termina instalada", snapReemplazo.status == DownloadStatus.INSTALLED && okReemplazo.get(),
        "status=${snapReemplazo.status} ok=${okReemplazo.get()}")
    check("el destino contiene los bytes nuevos, no el modelo anterior",
        destinoReemplazo.readBytes().contentEquals(esperado),
        "bytes=${destinoReemplazo.length()} anteriores=23")
    check("la sustitución no deja .part", !storReemplazo.getDownloadChunkFile(modReemplazo.id).exists(),
        "part=${storReemplazo.getDownloadChunkFile(modReemplazo.id).length()} bytes")
    srvReemplazo.stop()

    println()
    println("=== DL-8: un fallo de movimiento conserva el .part y Reintentar no usa la red ===")
    val storMovimiento = ModelStorage(Application())
    val mgrMovimiento = ModelDownloadManager(storMovimiento)
    val modMovimiento = descriptor("http://127.0.0.1:11503/modelo.gguf", id = "m-movimiento")
        .copy(sha256 = hashCorrecto)
    val parteCompleta = storMovimiento.getDownloadChunkFile(modMovimiento.id)
    parteCompleta.writeBytes(esperado)
    val destinoMovimiento = storMovimiento.getModelFile(modMovimiento.id, "model.gguf")
    val okMovimiento = AtomicBoolean(true)
    val callbackMovimiento = AtomicBoolean(false)
    Os.failNextRename = true
    try {
        val jobMovimiento = scope.launch {
            mgrMovimiento.startOrResumeDownload(modMovimiento, this) { ok ->
                okMovimiento.set(ok)
                callbackMovimiento.set(true)
            }
        }
        val snapMovimiento = awaitStatus(mgrMovimiento, modMovimiento.id)
        awaitFlag(callbackMovimiento)
        jobMovimiento.join()
        check("el fallo de rename se informa y no marca INSTALLED",
            snapMovimiento.status == DownloadStatus.ERROR && !okMovimiento.get() &&
                snapMovimiento.error.contains("no se pudo mover"),
            "status=${snapMovimiento.status} ok=${okMovimiento.get()} error=${snapMovimiento.error.take(120)}")
        check("el .part completo se conserva para reintentar",
            parteCompleta.readBytes().contentEquals(esperado),
            "part=${parteCompleta.length()} bytes")
        check("un fallo de movimiento no deja un destino nuevo",
            !destinoMovimiento.exists(), "destino=${destinoMovimiento.exists()}")

        val okReintento = AtomicBoolean(false)
        val callbackReintento = AtomicBoolean(false)
        val jobReintento = scope.launch {
            mgrMovimiento.startOrResumeDownload(modMovimiento, this) { ok ->
                okReintento.set(ok)
                callbackReintento.set(true)
            }
        }
        awaitFlag(callbackReintento)
        jobReintento.join()
        val estadoReintento = mgrMovimiento.downloadProgresses.value.getValue(modMovimiento.id)
        val snapReintento = ModelDownloadManagerProgressSnapshot(
            estadoReintento.bytesDownloaded,
            estadoReintento.totalBytes,
            estadoReintento.downloadSpeedKbps,
            estadoReintento.status,
            estadoReintento.errorMessage.orEmpty()
        )
        check("Reintentar verifica y mueve el .part completo sin pedir la URL caída",
            snapReintento.status == DownloadStatus.INSTALLED && okReintento.get(),
            "status=${snapReintento.status} ok=${okReintento.get()}")
        check("el reintento deja exactamente los bytes verificados",
            destinoMovimiento.isFile && destinoMovimiento.readBytes().contentEquals(esperado),
            "bytes=${destinoMovimiento.length()} existe=${destinoMovimiento.isFile}")
        check("el reintento consume el .part", !parteCompleta.exists(), "part=${parteCompleta.exists()}")
    } finally {
        Os.failNextRename = false
    }

}

private suspend fun verificarIntegridad(
    scope: CoroutineScope,
    esperado: ByteArray,
    hashCorrecto: String,
    fuenteDescargas: String
) {
    println()
    println("=== DL-9: un .part corrupto no borra el modelo válido que ya estaba instalado ===")
    val storIntegridad = ModelStorage(Application())
    val mgrIntegridad = ModelDownloadManager(storIntegridad)
    val modIntegridad = descriptor("http://127.0.0.1:11503/modelo.gguf", id = "m-integridad-previa")
        .copy(sha256 = "0".repeat(64))
    val modeloPrevio = ByteArray(23) { 42 }
    val destinoIntegridad = storIntegridad.getModelFile(modIntegridad.id, "model.gguf")
    destinoIntegridad.writeBytes(modeloPrevio)
    val parteIntegridad = storIntegridad.getDownloadChunkFile(modIntegridad.id)
    parteIntegridad.writeBytes(esperado)
    val okIntegridad = AtomicBoolean(true)
    val callbackIntegridad = AtomicBoolean(false)
    scope.launch {
        mgrIntegridad.startOrResumeDownload(modIntegridad, this) { ok ->
            okIntegridad.set(ok)
            callbackIntegridad.set(true)
        }
    }
    val snapIntegridad = awaitStatus(mgrIntegridad, modIntegridad.id)
    awaitFlag(callbackIntegridad)
    check("el hash rechazado termina en ERROR", snapIntegridad.status == DownloadStatus.ERROR && !okIntegridad.get(),
        "status=${snapIntegridad.status} ok=${okIntegridad.get()}")
    check("el modelo previo conserva exactamente sus bytes",
        destinoIntegridad.isFile && destinoIntegridad.readBytes().contentEquals(modeloPrevio),
        "destino=${destinoIntegridad.length()} bytes")
    check("sólo se descarta el .part rechazado", !parteIntegridad.exists(), "part=${parteIntegridad.exists()}")

    println()
    println("=== DL-10: borrar durante rename no permite reinstalar ni publicar INSTALLED ===")
    val storCancelacion = ModelStorage(Application())
    val mgrCancelacion = ModelDownloadManager(storCancelacion)
    val modCancelacion = descriptor("http://127.0.0.1:11503/modelo.gguf", id = "m-cancelacion-rename")
        .copy(sha256 = hashCorrecto)
    val parteCancelacion = storCancelacion.getDownloadChunkFile(modCancelacion.id)
    parteCancelacion.writeBytes(esperado)
    val destinoCancelacion = storCancelacion.getModelFile(modCancelacion.id, "model.gguf")
    val callbackCancelacion = AtomicBoolean(false)
    val renameEntrado = CountDownLatch(1)
    val liberarRename = CountDownLatch(1)
    Os.beforeRename = {
        renameEntrado.countDown()
        liberarRename.await(5, TimeUnit.SECONDS)
    }
    try {
        scope.launch {
            mgrCancelacion.startOrResumeDownload(modCancelacion, this) {
                callbackCancelacion.set(true)
            }
        }
        check("la prueba alcanza el rename bloqueado", renameEntrado.await(5, TimeUnit.SECONDS),
            "entrado=${renameEntrado.count == 0L}")
        val borradoTerminado = CountDownLatch(1)
        val hiloBorrado = thread(start = true) {
            mgrCancelacion.cancelAndDeleteDownload(modCancelacion.id)
            borradoTerminado.countDown()
        }
        val borroDuranteRename = borradoTerminado.await(2, TimeUnit.SECONDS)
        liberarRename.countDown()
        hiloBorrado.join(5_000)
        awaitFlag(callbackCancelacion)
        check("la eliminación espera a que termine el rename en curso", !borroDuranteRename,
            "borro_durante_rename=$borroDuranteRename")
        check("la eliminación concurrente termina", borradoTerminado.count == 0L,
            "terminado=${borradoTerminado.count == 0L}")
        check("el modelo no reaparece después de borrarlo", !destinoCancelacion.exists(),
            "destino=${destinoCancelacion.exists()}")
        check("el progreso INSTALLED no resucita tras la eliminación",
            mgrCancelacion.downloadProgresses.value[modCancelacion.id] == null,
            "progreso=${mgrCancelacion.downloadProgresses.value[modCancelacion.id]}")
    } finally {
        liberarRename.countDown()
        Os.beforeRename = null
    }

    println()
    println("=== DL-11: reanudar espera al intento cancelado antes de abrir o instalar ===")
    check("la fuente serializa la reanudación detrás del intento anterior",
        reanudacionEsperaIntentoPrevio(fuenteDescargas), "previousJob.join presente")
    val srvReanudacion = BlockingResumeServer()
    val storReanudacion = ModelStorage(Application())
    val mgrReanudacion = ModelDownloadManager(storReanudacion)
    val modReanudacion = descriptor(srvReanudacion.baseUrl, id = "m-reanudacion-serializada")
    val parteReanudacion = storReanudacion.getDownloadChunkFile(modReanudacion.id)
    try {
        scope.launch {
            mgrReanudacion.startOrResumeDownload(modReanudacion, this) { }
        }
        val primerChunk = srvReanudacion.firstChunkWritten.await(5, TimeUnit.SECONDS)
        val primerChunkEnDisco = awaitCondition(5_000) {
            parteReanudacion.length() >= FIRST_CHUNK_BYTES
        }
        precondicion("DL-11a el servidor entrega el primer intento", primerChunk,
            "firstChunkWritten=${primerChunk}")
        precondicion("DL-11b el primer intento escribe antes de bloquearse", primerChunkEnDisco,
            "disco=${parteReanudacion.length()}")

        mgrReanudacion.pauseDownload(modReanudacion.id)
        awaitCondition(2_000) {
            mgrReanudacion.downloadProgresses.value[modReanudacion.id]?.status == DownloadStatus.PAUSED
        }
        val metaPausada = awaitCondition(2_000) {
            offsetMeta(parteReanudacion) == FIRST_CHUNK_BYTES.toLong()
        }
        check("DL-11c la pausa conserva un sidecar con el offset realmente escrito",
            metaPausada && offsetMeta(parteReanudacion) == FIRST_CHUNK_BYTES.toLong(),
            "meta=$metaPausada offset=${offsetMeta(parteReanudacion)}")
        val okReanudacion = AtomicBoolean(false)
        val callbackReanudacion = AtomicBoolean(false)
        val jobReanudacion = scope.launch {
            mgrReanudacion.startOrResumeDownload(modReanudacion, this) { ok ->
                okReanudacion.set(ok)
                callbackReanudacion.set(true)
            }
        }
        val handlerSigueBloqueado = srvReanudacion.releaseFirst.count == 1L
        val segundaPeticion = srvReanudacion.secondRequestStarted.await(5, TimeUnit.SECONDS)
        val callback = awaitFlag(callbackReanudacion, capMs = 10_000L)
        val jobTerminado = kotlinx.coroutines.withTimeoutOrNull(2_000L) {
            jobReanudacion.join()
            true
        } == true
        check("pausar corta la lectura y permite reanudar sin liberar al handler bloqueado",
            handlerSigueBloqueado && segundaPeticion,
            "handler_bloqueado=$handlerSigueBloqueado segunda_peticion=$segundaPeticion")
        val estadoReanudacion = mgrReanudacion.downloadProgresses.value.getValue(modReanudacion.id)
        check("la reanudación termina instalada cuando el intento anterior finaliza",
            callback && okReanudacion.get() && jobTerminado &&
                estadoReanudacion.status == DownloadStatus.INSTALLED,
            "status=${estadoReanudacion.status} callback=$callback ok=${okReanudacion.get()} job_terminado=$jobTerminado")
        check("el segundo request continúa con Range e If-Range desde los bytes escritos",
            srvReanudacion.requests.toList() == listOf("sin Range", "bytes=$FIRST_CHUNK_BYTES-") &&
                srvReanudacion.ifRanges.toList() == listOf("sin If-Range", "\"v1\""),
            "ranges=${srvReanudacion.requests.toList()} if_ranges=${srvReanudacion.ifRanges.toList()}")
        val destinoReanudacion = storReanudacion.getModelFile(modReanudacion.id, "model.gguf")
        val bytesReanudados = destinoReanudacion.takeIf { it.isFile }?.readBytes()
        check("la instalación no mezcla ni duplica bytes de los dos intentos",
            bytesReanudados?.contentEquals(esperado) == true,
            "bytes=${destinoReanudacion.length()} contenido_exacto=${bytesReanudados?.contentEquals(esperado)}")
        check("DL-11d instalar elimina el sidecar de reanudación",
            !archivoMeta(parteReanudacion).exists(), "meta=${archivoMeta(parteReanudacion).exists()}")
    } finally {
        srvReanudacion.stop()
    }

}

private suspend fun verificarRelevoYReconciliacion(
    scope: CoroutineScope,
    esperado: ByteArray,
    fuenteDescargas: String
) {
    println()
    println("=== DL-23: reanudar inmediatamente no adelanta al intento anterior ===")
    val fixtureRelevoBuena = """
        val downloadJob = coroutineContext[Job]!!
        previousJob?.join()
        synchronized(lifecycleLock) {
            if (pendingDownloadJobs[model.id] !== downloadJob || !downloadJob.isActive) return@launch
            pendingDownloadJobs.remove(model.id)
            activeDownloadJobs[model.id] = downloadJob
            pausedStateMap[model.id] = false
        }
        val chunkFile = storage.getDownloadChunkFile(model.id)
        if (esperarPrevio) pendingDownloadJobs[model.id] = nuevoTrabajo
        else activeDownloadJobs[model.id] = nuevoTrabajo
        nuevoTrabajo.start()
    """.trimIndent()
    val fixtureRelevoMala = """
        val downloadJob = coroutineContext[Job]!!
        previousJob?.join()
        synchronized(lifecycleLock) {
            if (pendingDownloadJobs[model.id] !== downloadJob || !downloadJob.isActive) return@launch
            pendingDownloadJobs.remove(model.id)
            activeDownloadJobs[model.id] = downloadJob
            pausedStateMap[model.id] = false
        }
        val chunkFile = storage.getDownloadChunkFile(model.id)
        if (esperarPrevio) activeDownloadJobs[model.id] = nuevoTrabajo
        else activeDownloadJobs[model.id] = nuevoTrabajo
        nuevoTrabajo.start()
    """.trimIndent()
    check("DL-23a el detector acepta el relevo que promueve después de join",
        relevoPendienteSeguro(fixtureRelevoBuena), "fixture buena aceptada")
    check("DL-23b el detector rechaza la publicación temprana del sucesor",
        !relevoPendienteSeguro(fixtureRelevoMala), "fixture mala rechazada")
    check("DL-23c la fuente real mantiene pendiente el sucesor hasta promoverlo",
        relevoPendienteSeguro(fuenteDescargas), "join, identidad, retirada y promoción en orden")
    val fixturePendienteBueno = """
        fun pauseDownload(modelId: String) {
            pendingDownloadJobs.remove(modelId)?.cancel()
        }

        fun cancelAndDeleteDownload(modelId: String) {
            pendingDownloadJobs.remove(modelId)?.cancel()
        }
    """.trimIndent().prependIndent("    ")
    val fixturePendienteMalo = """
        fun pauseDownload(modelId: String) {
            pausedStateMap[modelId] = true
        }

        fun cancelAndDeleteDownload(modelId: String) {
            pendingDownloadJobs.remove(modelId)?.cancel()
        }
    """.trimIndent().prependIndent("    ")
    check("DL-23d pausar y borrar retiran también el sucesor pendiente",
        retiraTrabajoPendiente(fixturePendienteBueno, "pauseDownload") &&
            retiraTrabajoPendiente(fixturePendienteBueno, "cancelAndDeleteDownload") &&
            !retiraTrabajoPendiente(fixturePendienteMalo, "pauseDownload") &&
            retiraTrabajoPendiente(fixturePendienteMalo, "cancelAndDeleteDownload") &&
            retiraTrabajoPendiente(fuenteDescargas, "pauseDownload") &&
            retiraTrabajoPendiente(fuenteDescargas, "cancelAndDeleteDownload"),
        "fixtures conocidas y fuente real comprobadas")

    val srvRelevo = BlockingResumeServer()
    val storRelevo = ModelStorage(Application())
    val mgrRelevo = ModelDownloadManager(storRelevo)
    val modRelevo = descriptor(srvRelevo.baseUrl, id = "m-relevo-inmediato")
    val parteRelevo = storRelevo.getDownloadChunkFile(modRelevo.id)
    val offsetEnSegundaPeticion = java.util.concurrent.atomic.AtomicReference<Long?>(null)
    try {
        scope.launch {
            mgrRelevo.startOrResumeDownload(modRelevo, this) { }
        }
        precondicion("DL-23e el servidor entrega el primer intento",
            srvRelevo.firstChunkWritten.await(5, TimeUnit.SECONDS),
            "firstChunkWritten=${srvRelevo.firstChunkWritten.count == 0L}")
        precondicion("DL-23f el primer intento escribe antes de bloquearse",
            awaitCondition(5_000) { parteRelevo.length() >= FIRST_CHUNK_BYTES },
            "disco=${parteRelevo.length()}")

        mgrRelevo.pauseDownload(modRelevo.id)
        srvRelevo.onSecondRequest = { offsetEnSegundaPeticion.set(offsetMeta(parteRelevo)) }
        val okRelevo = AtomicBoolean(false)
        val callbackRelevo = AtomicBoolean(false)
        val jobRelevo = scope.launch {
            mgrRelevo.startOrResumeDownload(modRelevo, this) { ok ->
                okRelevo.set(ok)
                callbackRelevo.set(true)
            }
        }
        val segundaPeticion = srvRelevo.secondRequestStarted.await(5, TimeUnit.SECONDS)
        val callback = awaitFlag(callbackRelevo, capMs = 10_000L)
        val jobTerminado = kotlinx.coroutines.withTimeoutOrNull(2_000L) {
            jobRelevo.join()
            true
        } == true
        val estadoRelevo = mgrRelevo.downloadProgresses.value[modRelevo.id]
        check("DL-23g la reanudación inmediata termina instalada sin liberar al handler",
            segundaPeticion && callback && okRelevo.get() && jobTerminado &&
                estadoRelevo?.status == DownloadStatus.INSTALLED &&
                srvRelevo.releaseFirst.count == 1L,
            "segunda=$segundaPeticion callback=$callback ok=${okRelevo.get()} " +
                "status=${estadoRelevo?.status} handler_bloqueado=${srvRelevo.releaseFirst.count == 1L}")
        check("DL-23h el predecesor compromete su offset antes del segundo request",
            offsetEnSegundaPeticion.get() == FIRST_CHUNK_BYTES.toLong(),
            "offset_en_segunda=${offsetEnSegundaPeticion.get()} disco=${parteRelevo.length()}")
        check("DL-23i el segundo request continúa desde los bytes escritos con If-Range",
            srvRelevo.requests.toList() == listOf("sin Range", "bytes=$FIRST_CHUNK_BYTES-") &&
                srvRelevo.ifRanges.toList() == listOf("sin If-Range", "\"v1\""),
            "ranges=${srvRelevo.requests.toList()} if_ranges=${srvRelevo.ifRanges.toList()}")
        val destinoRelevo = storRelevo.getModelFile(modRelevo.id, "model.gguf")
        val bytesRelevo = destinoRelevo.takeIf { it.isFile }?.readBytes()
        check("DL-23j el relevo no mezcla ni duplica bytes",
            bytesRelevo?.contentEquals(esperado) == true,
            "bytes=${destinoRelevo.length()} exactos=${bytesRelevo?.contentEquals(esperado)}")
        check("DL-23k instalar consume temporal y sidecar",
            !parteRelevo.exists() && !archivoMeta(parteRelevo).exists(),
            "part=${parteRelevo.exists()} meta=${archivoMeta(parteRelevo).exists()}")
    } finally {
        srvRelevo.stop()
    }

    println()
    println("=== DL-24: un sidecar desactualizado se reconcilia con el largo real ===")
    val srvReconciliacion = ResumeScenarioServer(mode = "206", prepararParcial = false)
    val storReconciliacion = ModelStorage(Application())
    val mgrReconciliacion = ModelDownloadManager(storReconciliacion)
    val modReconciliacion = descriptor(srvReconciliacion.baseUrl, id = "m-meta-desactualizada")
    val parteReconciliacion = storReconciliacion.getDownloadChunkFile(modReconciliacion.id)
    try {
        parteReconciliacion.writeBytes(esperado.copyOf(FIRST_CHUNK_BYTES))
        escribirMeta(parteReconciliacion, modReconciliacion, offset = 0L)
        val resultado = ejecutarDescarga(mgrReconciliacion, modReconciliacion, scope)
        val destino = storReconciliacion.getModelFile(modReconciliacion.id, "model.gguf")
        val bytes = destino.takeIf { it.isFile }?.readBytes()
        check("DL-24a el parcial con sidecar detrás termina instalado con bytes exactos",
            resultado.snapshot.status == DownloadStatus.INSTALLED && resultado.callback && resultado.ok &&
                bytes?.contentEquals(esperado) == true,
            "status=${resultado.snapshot.status} bytes=${destino.length()} exactos=${bytes?.contentEquals(esperado)}")
        check("DL-24b reanuda desde el largo real sin reiniciar la descarga completa",
            srvReconciliacion.requests.toList() == listOf("bytes=$FIRST_CHUNK_BYTES-") &&
                srvReconciliacion.ifRanges.toList() == listOf("\"v1\""),
            "ranges=${srvReconciliacion.requests.toList()} if_ranges=${srvReconciliacion.ifRanges.toList()}")
        check("DL-24c la instalación consume el temporal y el sidecar reconciliado",
            !parteReconciliacion.exists() && !archivoMeta(parteReconciliacion).exists(),
            "part=${parteReconciliacion.exists()} meta=${archivoMeta(parteReconciliacion).exists()}")
    } finally {
        srvReconciliacion.stop()
    }
}

private suspend fun verificarAperturaYRangos(
    scope: CoroutineScope,
    esperado: ByteArray,
    fuenteDescargas: String
) {
    println()
    println("=== DL-12: fallar al abrir el .part publica ERROR y llama a onComplete ===")
    val storApertura = ModelStorage(Application())
    val mgrApertura = ModelDownloadManager(storApertura)
    val modApertura = descriptor("http://127.0.0.1:11503/modelo.gguf", id = "m-apertura-fallida")
    val parteApertura = storApertura.getDownloadChunkFile(modApertura.id)
    check("la prueba crea un directorio donde debe ir el archivo temporal", parteApertura.mkdirs(),
        "directorio=${parteApertura.isDirectory}")
    val okApertura = AtomicBoolean(true)
    val callbackApertura = AtomicBoolean(false)
    val jobApertura = scope.launch {
        mgrApertura.startOrResumeDownload(modApertura, this) { ok ->
            okApertura.set(ok)
            callbackApertura.set(true)
        }
    }
    val snapApertura = awaitStatus(mgrApertura, modApertura.id, timeoutMs = 3_000)
    val callbackAperturaLlego = awaitFlag(callbackApertura, capMs = 2_000L)
    val jobAperturaTerminado = kotlinx.coroutines.withTimeoutOrNull(2_000L) {
        jobApertura.join()
        true
    } == true
    check("el fallo de apertura no deja el progreso colgado en DOWNLOADING",
        !snapApertura.timedOut && snapApertura.status == DownloadStatus.ERROR && snapApertura.error.isNotBlank(),
        "status=${snapApertura.status} timeout=${snapApertura.timedOut} error=${snapApertura.error.take(160)}")
    check("el fallo de apertura notifica el fracaso al llamador",
        callbackAperturaLlego && jobAperturaTerminado && !okApertura.get(),
        "callback=$callbackAperturaLlego job_terminado=$jobAperturaTerminado ok=${okApertura.get()}")
    check("no se fabrica un modelo instalado cuando ni se abrió el temporal",
        !storApertura.getModelFile(modApertura.id, "model.gguf").exists(),
        "destino=${storApertura.getModelFile(modApertura.id, "model.gguf").exists()}")

    println()
    println("=== DL-13: el detector estructural rechaza fixtures sin lock o sin guardia ===")
    val fixtureBuena = """
        synchronized(lifecycleLock) {
            if (!isDescargaVigente(model.id, downloadJob)) return@launch
            FileOutputStream(chunkFile, true)
        }
    """.trimIndent()
    val fixtureSinLock = """
        if (!isDescargaVigente(model.id, downloadJob)) return@launch
        FileOutputStream(chunkFile, true)
    """.trimIndent()
    val fixtureSinGuardia = """
        synchronized(lifecycleLock) {
            FileOutputStream(chunkFile, true)
        }
    """.trimIndent()
    check("acepta la fixture conocida-buena", aperturaBajoLock(fixtureBuena), "lock + guardia")
    check("rechaza la fixture conocida-mala sin lock", !aperturaBajoLock(fixtureSinLock), "sin lock")
    check("rechaza la fixture conocida-mala sin guardia de identidad", !aperturaBajoLock(fixtureSinGuardia), "sin guardia")
    check("la fuente real abre el .part bajo lock y tras comprobar la identidad",
        aperturaBajoLock(fuenteDescargas), "apertura serializada")
    val fixtureReanudacionBuena = """
        val downloadJob = coroutineContext[Job]!!
        previousJob?.join()
    """.trimIndent()
    val fixtureReanudacionMala = """
        val downloadJob = coroutineContext[Job]!!
    """.trimIndent()
    check("acepta la fixture que espera al intento previo", reanudacionEsperaIntentoPrevio(fixtureReanudacionBuena),
        "join presente")
    check("rechaza la fixture que reanuda sin esperar", !reanudacionEsperaIntentoPrevio(fixtureReanudacionMala),
        "join ausente")
    check("la fuente real conserva la espera del intento previo",
        reanudacionEsperaIntentoPrevio(fuenteDescargas), "reanudación serializada")

    println()
    println("=== DL-14: un servidor que ignora Range obliga a reiniciar el temporal ===")
    val srvSinRange = RangeResponseServer(ignoreRange = true)
    val storSinRange = ModelStorage(Application())
    val mgrSinRange = ModelDownloadManager(storSinRange)
    val modSinRange = descriptor(srvSinRange.baseUrl, id = "m-range-ignorado")
    val parteSinRange = storSinRange.getDownloadChunkFile(modSinRange.id)
    parteSinRange.writeBytes(esperado.copyOf(FIRST_CHUNK_BYTES))
    escribirMeta(parteSinRange, modSinRange, FIRST_CHUNK_BYTES.toLong())
    val okSinRange = AtomicBoolean(false)
    val callbackSinRange = AtomicBoolean(false)
    val jobSinRange = scope.launch {
        mgrSinRange.startOrResumeDownload(modSinRange, this) { ok ->
            okSinRange.set(ok)
            callbackSinRange.set(true)
        }
    }
    val snapSinRange = awaitStatus(mgrSinRange, modSinRange.id)
    awaitFlag(callbackSinRange)
    jobSinRange.join()
    val destinoSinRange = storSinRange.getModelFile(modSinRange.id, "model.gguf")
    val bytesSinRange = destinoSinRange.takeIf { it.isFile }?.readBytes()
    check("DL-14a un 200 tras Range se instala desde cero, sin anexar al prefijo",
        snapSinRange.status == DownloadStatus.INSTALLED && callbackSinRange.get() && okSinRange.get() &&
            bytesSinRange?.contentEquals(esperado) == true,
        "status=${snapSinRange.status} bytes=${destinoSinRange.length()} exactos=${bytesSinRange?.contentEquals(esperado)}")
    check("DL-14b el servidor recibió Range e If-Range y luego el reinicio sin condiciones",
        srvSinRange.requests.toList() == listOf("bytes=$FIRST_CHUNK_BYTES-", "sin Range") &&
            srvSinRange.ifRanges.toList() == listOf("\"v1\"", "sin If-Range"),
        "ranges=${srvSinRange.requests.toList()} if_ranges=${srvSinRange.ifRanges.toList()}")
    check("DL-14c el reinicio no deja temporal ni sidecar",
        !parteSinRange.exists() && !archivoMeta(parteSinRange).exists(),
        "part=${parteSinRange.exists()} meta=${archivoMeta(parteSinRange).exists()}")
    srvSinRange.stop()

    println()
    println("=== DL-15: un 206 con Content-Range ajeno se rechaza antes de escribir ===")
    val srvRangoMalo = RangeResponseServer(invalidContentRange = true)
    val storRangoMalo = ModelStorage(Application())
    val mgrRangoMalo = ModelDownloadManager(storRangoMalo)
    val modRangoMalo = descriptor(srvRangoMalo.baseUrl, id = "m-content-range-malo")
    val parteRangoMalo = storRangoMalo.getDownloadChunkFile(modRangoMalo.id)
    val prefijoValido = esperado.copyOf(FIRST_CHUNK_BYTES)
    parteRangoMalo.writeBytes(prefijoValido)
    escribirMeta(parteRangoMalo, modRangoMalo, FIRST_CHUNK_BYTES.toLong())
    val okRangoMalo = AtomicBoolean(true)
    val callbackRangoMalo = AtomicBoolean(false)
    val jobRangoMalo = scope.launch {
        mgrRangoMalo.startOrResumeDownload(modRangoMalo, this) { ok ->
            okRangoMalo.set(ok)
            callbackRangoMalo.set(true)
        }
    }
    val snapRangoMalo = awaitStatus(mgrRangoMalo, modRangoMalo.id)
    awaitFlag(callbackRangoMalo)
    jobRangoMalo.join()
    check("DL-15a el rango parcial inválido publica ERROR y notifica fracaso",
        snapRangoMalo.status == DownloadStatus.ERROR && callbackRangoMalo.get() && !okRangoMalo.get() &&
            snapRangoMalo.error.contains("Content-Range"),
        "status=${snapRangoMalo.status} callback=${callbackRangoMalo.get()} error=${snapRangoMalo.error.take(180)}")
    check("DL-15b el prefijo válido no se mezcla con el cuerpo ajeno",
        parteRangoMalo.readBytes().contentEquals(prefijoValido),
        "part=${parteRangoMalo.length()} exacto=${parteRangoMalo.readBytes().contentEquals(prefijoValido)}")
    check("DL-15c no se instala un modelo con bytes de otro rango",
        !storRangoMalo.getModelFile(modRangoMalo.id, "model.gguf").exists(),
        "destino=${storRangoMalo.getModelFile(modRangoMalo.id, "model.gguf").exists()}")
    check("DL-15d el rechazo ocurrió tras enviar Range e If-Range",
        srvRangoMalo.requests.toList() == listOf("bytes=$FIRST_CHUNK_BYTES-") &&
            srvRangoMalo.ifRanges.toList() == listOf("\"v1\""),
        "ranges=${srvRangoMalo.requests.toList()} if_ranges=${srvRangoMalo.ifRanges.toList()}")
    srvRangoMalo.stop()

    verificarLimitesDeTalla(scope, esperado)

}

private suspend fun verificarRespuestasParciales(scope: CoroutineScope, esperado: ByteArray) {
    println()
    println("=== DL-19: todo 206 exige rango completo, total numérico y cuerpo exacto ===")
    verificarRechazo206(
        scope, "m-206-corto", "DL-19a 206 chunked corto",
        "cuerpo 206", TOTAL_BYTES - 17L, bodyDelta = -17
    )
    verificarRechazo206(
        scope, "m-206-largo", "DL-19b 206 chunked largo",
        "supera la talla", TOTAL_BYTES.toLong(), bodyDelta = 17
    )
    verificarRechazo206(
        scope, "m-206-total-asterisco", "DL-19c total '*'",
        "Content-Range", FIRST_CHUNK_BYTES.toLong(), rangeTotal = "*"
    )
    verificarRechazo206(
        scope, "m-206-fin-no-final", "DL-19d rango que no termina en sizeBytes-1",
        "Content-Range", FIRST_CHUNK_BYTES.toLong(), chunked = false,
        rangeEnd = TOTAL_BYTES - 2L
    )
    verificarRechazo206(
        scope, "m-206-total-ajeno", "DL-19e total numérico ajeno",
        "Content-Range", FIRST_CHUNK_BYTES.toLong(), rangeTotal = (TOTAL_BYTES + 1).toString()
    )
    verificarRechazo206(
        scope, "m-206-content-length", "DL-19f Content-Length ajeno al rango",
        "Content-Length", FIRST_CHUNK_BYTES.toLong(), chunked = false,
        contentLengthOverride = TOTAL_BYTES - FIRST_CHUNK_BYTES + 1L
    )

    println()
    println("=== DL-20: 412, 200 y un validador cambiado fuerzan descarga completa ===")
    verificarReinicioRepresentacion(scope, esperado, "m-412", "DL-20a 412", "412")
    verificarReinicioRepresentacion(scope, esperado, "m-200-tras-rango", "DL-20b 200", "200")
    verificarReinicioRepresentacion(
        scope, esperado, "m-etag-cambiado", "DL-20c ETag cambiado pese a If-Range",
        "206", responseETag = "\"v2\""
    )

    println()
    println("=== DL-21: sidecar incompatible, legacy y validación por fecha ===")
    val srvLegacy = FakeModelServer()
    val storLegacy = ModelStorage(Application())
    val mgrLegacy = ModelDownloadManager(storLegacy)
    val modLegacy = descriptor(srvLegacy.baseUrl, id = "m-legacy-sin-meta")
    val parteLegacy = storLegacy.getDownloadChunkFile(modLegacy.id)
    parteLegacy.writeBytes(ByteArray(FIRST_CHUNK_BYTES) { 9 })
    val resultadoLegacy = ejecutarDescarga(mgrLegacy, modLegacy, scope)
    val bytesLegacy = storLegacy.getModelFile(modLegacy.id, "model.gguf").takeIf { it.isFile }?.readBytes()
    check("DL-21a un parcial legacy sin meta se descarga completo sin Range",
        resultadoLegacy.snapshot.status == DownloadStatus.INSTALLED && resultadoLegacy.ok &&
            srvLegacy.requests == listOf("sin Range") && bytesLegacy?.contentEquals(esperado) == true,
        "status=${resultadoLegacy.snapshot.status} ranges=${srvLegacy.requests} exactos=${bytesLegacy?.contentEquals(esperado)}")
    check("DL-21b el legacy no conserva sidecar ajeno", !archivoMeta(parteLegacy).exists(),
        "meta=${archivoMeta(parteLegacy).exists()}")
    srvLegacy.stop()

    data class CasoMeta(
        val nombre: String,
        val url: String? = null,
        val talla: Long? = null,
        val sha256: String? = null,
        val offset: Long? = null
    )
    val casosMeta = listOf(
        CasoMeta("URL", url = "https://otra.invalid/modelo.gguf"),
        CasoMeta("talla", talla = TOTAL_BYTES + 1L),
        CasoMeta("SHA", sha256 = "0".repeat(64)),
        CasoMeta("offset", offset = FIRST_CHUNK_BYTES + 1L)
    )
    for ((indice, caso) in casosMeta.withIndex()) {
        val servidor = FakeModelServer()
        val storage = ModelStorage(Application())
        val manager = ModelDownloadManager(storage)
        val model = descriptor(servidor.baseUrl, id = "m-meta-incompatible-$indice")
        val parte = storage.getDownloadChunkFile(model.id)
        parte.writeBytes(esperado.copyOf(FIRST_CHUNK_BYTES))
        escribirMeta(
            parte, model, caso.offset ?: FIRST_CHUNK_BYTES.toLong(),
            url = caso.url ?: model.downloadUrl,
            talla = caso.talla ?: model.sizeBytes,
            sha256 = caso.sha256 ?: model.sha256
        )
        val resultado = ejecutarDescarga(manager, model, scope)
        val destino = storage.getModelFile(model.id, "model.gguf")
        val bytes = destino.takeIf { it.isFile }?.readBytes()
        check("DL-21c sidecar con ${caso.nombre} incompatible fuerza descarga completa",
            resultado.snapshot.status == DownloadStatus.INSTALLED && resultado.ok &&
                servidor.requests == listOf("sin Range") && bytes?.contentEquals(esperado) == true &&
                !archivoMeta(parte).exists(),
            "status=${resultado.snapshot.status} ranges=${servidor.requests} exactos=${bytes?.contentEquals(esperado)}")
        servidor.stop()
    }

    val srvSinValidador = FakeModelServer()
    val storSinValidador = ModelStorage(Application())
    val mgrSinValidador = ModelDownloadManager(storSinValidador)
    val modSinValidador = descriptor(srvSinValidador.baseUrl, id = "m-sin-validador")
    val parteSinValidador = storSinValidador.getDownloadChunkFile(modSinValidador.id)
    parteSinValidador.writeBytes(esperado.copyOf(FIRST_CHUNK_BYTES))
    escribirMeta(parteSinValidador, modSinValidador, FIRST_CHUNK_BYTES.toLong(), etag = "")
    val resultadoSinValidador = ejecutarDescarga(mgrSinValidador, modSinValidador, scope)
    val bytesSinValidador = storSinValidador.getModelFile(modSinValidador.id, "model.gguf")
        .takeIf { it.isFile }?.readBytes()
    check("DL-21d sin validador no se reanuda por offset: se descarga completo",
        resultadoSinValidador.snapshot.status == DownloadStatus.INSTALLED && resultadoSinValidador.ok &&
            srvSinValidador.requests == listOf("sin Range") && bytesSinValidador?.contentEquals(esperado) == true,
        "status=${resultadoSinValidador.snapshot.status} ranges=${srvSinValidador.requests}")
    srvSinValidador.stop()

    val fecha = "Wed, 21 Oct 2015 07:28:00 GMT"
    val srvFecha = ResumeScenarioServer(
        mode = "206", responseETag = fecha, validatorHeader = "Last-Modified", prepararParcial = false
    )
    val storFecha = ModelStorage(Application())
    val mgrFecha = ModelDownloadManager(storFecha)
    val modFecha = descriptor(srvFecha.baseUrl, id = "m-if-range-fecha")
    val parteFecha = storFecha.getDownloadChunkFile(modFecha.id)
    parteFecha.writeBytes(esperado.copyOf(FIRST_CHUNK_BYTES))
    escribirMeta(
        parteFecha, modFecha, FIRST_CHUNK_BYTES.toLong(), etag = "", ultimaModificacion = fecha
    )
    val resultadoFecha = ejecutarDescarga(mgrFecha, modFecha, scope)
    val bytesFecha = storFecha.getModelFile(modFecha.id, "model.gguf").takeIf { it.isFile }?.readBytes()
    check("DL-21e Last-Modified se envía como If-Range y valida el 206",
        resultadoFecha.snapshot.status == DownloadStatus.INSTALLED && resultadoFecha.ok &&
            srvFecha.requests.toList() == listOf("bytes=$FIRST_CHUNK_BYTES-") &&
            srvFecha.ifRanges.toList() == listOf(fecha) && bytesFecha?.contentEquals(esperado) == true,
        "status=${resultadoFecha.snapshot.status} if_ranges=${srvFecha.ifRanges.toList()} exactos=${bytesFecha?.contentEquals(esperado)}")
    check("DL-21f instalar con validador de fecha borra el sidecar",
        !archivoMeta(parteFecha).exists(), "meta=${archivoMeta(parteFecha).exists()}")
    srvFecha.stop()

    println()
    println("=== DL-22: talla inválida, política SHA honesta y borrado de sidecar ===")
    val srvTalla = FakeModelServer()
    val storTalla = ModelStorage(Application())
    val mgrTalla = ModelDownloadManager(storTalla)
    for ((indice, talla) in listOf(0L, -1L).withIndex()) {
        val model = descriptor(srvTalla.baseUrl, id = "m-talla-invalida-$indice").copy(sizeBytes = talla)
        val parte = storTalla.getDownloadChunkFile(model.id)
        parte.writeBytes(esperado)
        val resultado = ejecutarDescarga(mgrTalla, model, scope)
        val destino = storTalla.getModelFile(model.id, "model.gguf")
        check("DL-22a talla $talla falla antes de red e instalación",
            resultado.snapshot.status == DownloadStatus.ERROR && resultado.callback && !resultado.ok &&
                resultado.snapshot.error.contains("Talla inválida") && !destino.exists(),
            "status=${resultado.snapshot.status} error=${resultado.snapshot.error.take(160)} destino=${destino.exists()}")
    }
    check("DL-22b ninguna talla inválida abrió una petición", srvTalla.requests.isEmpty(),
        "peticiones=${srvTalla.requests}")
    srvTalla.stop()

    val srvSinSha = FakeModelServer()
    val storSinSha = ModelStorage(Application())
    val mgrSinSha = ModelDownloadManager(storSinSha)
    val modSinSha = descriptor(srvSinSha.baseUrl, id = "m-sin-sha").copy(sha256 = "")
    val resultadoSinSha = ejecutarDescarga(mgrSinSha, modSinSha, scope)
    val avisoSinSha = resultadoSinSha.snapshot.error
    check("DL-22c sin SHA sólo se permite con aviso explícito de talla y contenido no verificado",
        resultadoSinSha.snapshot.status == DownloadStatus.INSTALLED && resultadoSinSha.ok &&
            avisoSinSha.contains("sólo se verificó la talla") && avisoSinSha.contains("contenido no verificado"),
        "status=${resultadoSinSha.snapshot.status} aviso=$avisoSinSha")
    check("DL-22d el aviso sin SHA no inventa autenticación",
        !avisoSinSha.contains("SHA-256 verificado"), "aviso=$avisoSinSha")
    srvSinSha.stop()

    val srvShaInvalido = FakeModelServer()
    val storShaInvalido = ModelStorage(Application())
    val mgrShaInvalido = ModelDownloadManager(storShaInvalido)
    val modShaInvalido = descriptor(srvShaInvalido.baseUrl, id = "m-sha-invalido")
        .copy(sha256 = "z".repeat(64))
    val parteShaInvalido = storShaInvalido.getDownloadChunkFile(modShaInvalido.id)
    parteShaInvalido.writeBytes(esperado)
    escribirMeta(parteShaInvalido, modShaInvalido, TOTAL_BYTES.toLong())
    val resultadoShaInvalido = ejecutarDescarga(mgrShaInvalido, modShaInvalido, scope)
    check("DL-22e un SHA no vacío pero inválido bloquea incluso un .part completo",
        resultadoShaInvalido.snapshot.status == DownloadStatus.ERROR && !resultadoShaInvalido.ok &&
            resultadoShaInvalido.snapshot.error.contains("SHA-256 inválido") &&
            !storShaInvalido.getModelFile(modShaInvalido.id, "model.gguf").exists(),
        "status=${resultadoShaInvalido.snapshot.status} error=${resultadoShaInvalido.snapshot.error.take(180)}")
    check("DL-22f el rechazo por SHA inválido no abre red y borra sidecar",
        srvShaInvalido.requests.isEmpty() && !parteShaInvalido.exists() && !archivoMeta(parteShaInvalido).exists(),
        "peticiones=${srvShaInvalido.requests} part=${parteShaInvalido.exists()} meta=${archivoMeta(parteShaInvalido).exists()}")
    srvShaInvalido.stop()

    val srvCompleto = FakeModelServer()
    val storCompleto = ModelStorage(Application())
    val mgrCompleto = ModelDownloadManager(storCompleto)
    val modCompleto = descriptor(srvCompleto.baseUrl, id = "m-completo-con-hash")
    val parteCompleto = storCompleto.getDownloadChunkFile(modCompleto.id)
    parteCompleto.writeBytes(esperado)
    escribirMeta(parteCompleto, modCompleto, TOTAL_BYTES.toLong())
    val resultadoCompleto = ejecutarDescarga(mgrCompleto, modCompleto, scope)
    val destinoCompleto = storCompleto.getModelFile(modCompleto.id, "model.gguf")
    check("DL-22g un completo con SHA válido se verifica e instala sin red",
        resultadoCompleto.snapshot.status == DownloadStatus.INSTALLED && resultadoCompleto.ok &&
            srvCompleto.requests.isEmpty() &&
                destinoCompleto.takeIf { it.isFile }?.readBytes()?.contentEquals(esperado) == true,
        "status=${resultadoCompleto.snapshot.status} peticiones=${srvCompleto.requests} bytes=${destinoCompleto.length()}")
    check("DL-22h la instalación offline consume temporal y sidecar",
        !parteCompleto.exists() && !archivoMeta(parteCompleto).exists(),
        "part=${parteCompleto.exists()} meta=${archivoMeta(parteCompleto).exists()}")
    srvCompleto.stop()

    val storBorrado = ModelStorage(Application())
    val mgrBorrado = ModelDownloadManager(storBorrado)
    val modBorrado = descriptor("http://127.0.0.1:11503/modelo.gguf", id = "m-borrado-sidecar")
    val parteBorrado = storBorrado.getDownloadChunkFile(modBorrado.id)
    parteBorrado.writeBytes(esperado.copyOf(FIRST_CHUNK_BYTES))
    escribirMeta(parteBorrado, modBorrado, FIRST_CHUNK_BYTES.toLong())
    mgrBorrado.cancelAndDeleteDownload(modBorrado.id)
    check("DL-22i eliminar borra temporal, sidecar y progreso",
        !parteBorrado.exists() && !archivoMeta(parteBorrado).exists() &&
            mgrBorrado.downloadProgresses.value[modBorrado.id] == null,
        "part=${parteBorrado.exists()} meta=${archivoMeta(parteBorrado).exists()} progreso=${mgrBorrado.downloadProgresses.value[modBorrado.id]}")
}
