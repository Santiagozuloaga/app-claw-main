package com.example.clawcode.engine

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private val SAGE_JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

/** Error del runtime SAGE. Se propaga a la consola con la causa real. */
class SageInferenceException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Adaptador de SAGE (`src/sage_runtime/web/server.py:577` del zip consolidado V2). Contrato real:
 * - `/api/chat` sólo acepta `{provider, message}`, sin historial ni stream: se aplana el turno.
 * - Los errores llegan con HTTP 200 y clave `error`.
 * - Un `provider` desconocido cae en silencio al de por defecto: se lee quién respondió de verdad.
 * - `tokens_used` no separa entrada y salida, así que los contadores quedan en 0 (sin medir).
 */
class SageClient(
    private val connectTimeoutSeconds: Long = 10,
    private val readTimeoutSeconds: Long = 240
) : ProveedorInferencia {

    override val nombre: String = "sage"

    private val json = Json { ignoreUnknownKeys = true }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    override suspend fun chat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): Result<OllamaChatReply> = withContext(Dispatchers.IO) {
        try {
            Result.success(executeChat(request, onToken))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: SageInferenceException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(
                SageInferenceException(
                    "No se pudo alcanzar SAGE en ${request.hostUrl.trimEnd('/')}: " +
                        "${e.javaClass.simpleName}: ${e.message}",
                    e
                )
            )
        }
    }

    private fun executeChat(
        request: OllamaChatRequest,
        onToken: ((String) -> Unit)?
    ): OllamaChatReply {
        val pedido = request.model.ifBlank { PROVEEDOR_AUTOMATICO }
        val payload = buildJsonObject {
            put("provider", pedido)
            put("message", aplanarTurnoParaSage(request))
        }

        val url = request.hostUrl.trim().trimEnd('/') + "/api/chat"
        val httpRequest = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(SAGE_JSON_MEDIA))
            .build()

        val startedAt = System.currentTimeMillis()
        val cuerpo = httpClient.newCall(httpRequest).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw SageInferenceException("SAGE devolvió HTTP ${response.code} en $url: ${raw.take(300)}")
            }
            raw
        }
        val latencyMs = System.currentTimeMillis() - startedAt

        val objeto = runCatching { json.parseToJsonElement(cuerpo).jsonObject }.getOrNull()
            ?: throw SageInferenceException("SAGE respondió en $url algo que no es un objeto JSON: ${cuerpo.take(200)}")
        objeto.texto("error")?.let { throw SageInferenceException("SAGE respondió con error en $url: $it") }
        if ((objeto["success"] as? JsonPrimitive)?.booleanOrNull != true) {
            throw SageInferenceException("SAGE no confirmó el turno (success distinto de true) en $url: ${cuerpo.take(200)}")
        }
        val contenido = objeto.texto("content").orEmpty()
        if (contenido.isBlank()) {
            throw SageInferenceException("SAGE respondió sin contenido en $url.")
        }

        val proveedorReal = objeto.texto("provider").orEmpty()
        val modeloReal = objeto.texto("model").orEmpty()
        onToken?.invoke(contenido)

        val desvio = pedido != PROVEEDOR_AUTOMATICO && proveedorReal.isNotBlank() && proveedorReal != pedido
        return OllamaChatReply(
            text = contenido,
            model = listOf(proveedorReal, modeloReal).filter { it.isNotBlank() }.joinToString("/").ifBlank { pedido },
            thinking = "",
            promptTokens = 0,
            completionTokens = 0,
            tokensPerSecond = 0f,
            latencyMs = latencyMs,
            stopReason = if (desvio) {
                "SAGE no tiene el proveedor '$pedido' y respondió con '$proveedorReal'"
            } else {
                "sin informar el proveedor"
            },
            modelSelector = proveedorReal.ifBlank { pedido }
        )
    }

    override suspend fun listCompletionModels(hostUrl: String): Result<List<OllamaModelInfo>> =
        withContext(Dispatchers.IO) {
            try {
                val url = hostUrl.trim().trimEnd('/') + "/api/providers"
                val httpRequest = Request.Builder().url(url).header("Accept", "application/json").build()
                httpClient.newCall(httpRequest).execute().use { response ->
                    val raw = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        throw SageInferenceException("HTTP ${response.code} al listar proveedores en $url")
                    }
                    val raiz = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                        ?: throw SageInferenceException("La respuesta de $url no es un objeto JSON.")
                    raiz.texto("error")?.let { throw SageInferenceException("SAGE: $it") }
                    // -1 = desconocido: SAGE no dice cuánto pesa el modelo que hay detrás de cada proveedor.
                    Result.success(raiz.keys.map { OllamaModelInfo(name = it, sizeBytes = -1L, isCloudStub = false) })
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Result.failure(
                    SageInferenceException(
                        "No se pudo listar los proveedores de SAGE en ${hostUrl.trimEnd('/')}: ${e.message}", e
                    )
                )
            }
        }

    override suspend fun loadedModelFootprint(
        hostUrl: String,
        model: String
    ): Result<OllamaModelFootprint> = Result.failure(
        SageInferenceException(
            "SAGE no expone la huella de memoria del modelo cargado: no hay dato que mostrar para '$model'."
        )
    )

    private fun JsonObject.texto(clave: String): String? =
        (this[clave] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    companion object {
        /** Valor que `provider_router.chat` entiende como "elige tú". */
        const val PROVEEDOR_AUTOMATICO = "auto"
    }
}

/** `/api/chat` de SAGE sólo acepta un mensaje: sistema e historial van escritos dentro. */
internal fun aplanarTurnoParaSage(request: OllamaChatRequest): String {
    if (request.systemPrompt.isBlank() && request.history.isEmpty()) return request.userText
    return buildString {
        if (request.systemPrompt.isNotBlank()) {
            append("[Instrucciones]\n").append(request.systemPrompt.trim()).append("\n\n")
        }
        if (request.history.isNotEmpty()) {
            append("[Conversación previa]\n")
            request.history.forEach { turno ->
                append(if (turno.role.equals("user", ignoreCase = true)) "Usuario: " else "Asistente: ")
                append(turno.content.trim()).append('\n')
            }
            append('\n')
        }
        append("[Mensaje actual]\n").append(request.userText)
    }
}
