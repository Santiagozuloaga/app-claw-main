package verify

import com.example.clawcode.engine.OllamaClient
import com.example.clawcode.engine.OllamaModelInfo
import java.net.ConnectException

suspend fun primerModeloLocalInfo(hostUrl: String = "http://127.0.0.1:11434"): OllamaModelInfo? {
    val result = OllamaClient(connectTimeoutSeconds = 2, readTimeoutSeconds = 5)
        .listCompletionModels(hostUrl)
    val error = result.exceptionOrNull()
    if (error != null) {
        if (esRuntimeAusente(error)) return null
        throw IllegalStateException(
            "La sonda live falló por una razón distinta de runtime ausente: ${error.message}",
            error
        )
    }
    return result.getOrThrow()
        .firstOrNull { !it.isCloudStub && it.name.isNotBlank() }
        ?: throw IllegalStateException(
            "El runtime respondió en $hostUrl, pero no expone ningún modelo local utilizable."
        )
}

private fun esRuntimeAusente(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.any { it is ConnectException }

suspend fun primerModeloLocal(hostUrl: String = "http://127.0.0.1:11434"): String? =
    primerModeloLocalInfo(hostUrl)?.name

fun omitirLive(id: String, motivo: String) {
    println("  SKIP  $id -> $motivo")
}
