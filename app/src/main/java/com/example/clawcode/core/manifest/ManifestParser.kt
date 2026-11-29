package com.example.clawcode.core.manifest

import com.example.clawcode.core.model.ModelDescriptor
import org.json.JSONArray
import org.json.JSONObject

data class ModelManifestFile(
    val name: String,
    val size: Long,
    val sha256: String
)

data class ModelManifest(
    val id: String,
    val name: String,
    val version: String,
    val modelType: String,
    val defaultContext: Int,
    val recommendedRamMb: Int,
    val authorHuggingFace: String,
    val files: List<ModelManifestFile>
)

object ManifestParser {

    fun parseManifest(jsonString: String): ModelManifest {
        val json = JSONObject(jsonString)
        val filesList = mutableListOf<ModelManifestFile>()
        val filesArray: JSONArray = if (json.has("files")) {
            json.getJSONArray("files")
        } else {
            throw IllegalArgumentException("El manifiesto no declara ningún fichero.")
        }
        if (filesArray.length() == 0) {
            throw IllegalArgumentException("El manifiesto no declara ningún fichero.")
        }
        for (i in 0 until filesArray.length()) {
            val fObj = filesArray.getJSONObject(i)
            filesList.add(
                validarArchivo(
                    ModelManifestFile(
                        name = fObj.optString("name", "").trim(),
                        size = fObj.optLong("size", 0L),
                        sha256 = fObj.optString("sha256", "").trim()
                    )
                )
            )
        }

        return ModelManifest(
            id = json.optString("id", json.optString("name", "claw-qwen")),
            name = json.optString("name", "Qwen 3.5 GGUF"),
            version = json.optString("version", "1.0.0"),
            modelType = json.optString("model_type", "gguf"),
            defaultContext = json.optInt("default_context", 8192),
            recommendedRamMb = json.optInt("recommended_ram_mb", 3072),
            authorHuggingFace = json.optString("author", "Qwen/Qwen3.5-GGUF"),
            files = filesList
        )
    }

    fun toDescriptor(manifest: ModelManifest): ModelDescriptor {
        val mainFile = validarArchivo(
            manifest.files.firstOrNull { it.name.endsWith(".gguf") }
                ?: manifest.files.firstOrNull()
                ?: throw IllegalArgumentException("El manifiesto no declara ningún fichero.")
        )

        return ModelDescriptor(
            id = manifest.id,
            name = manifest.name,
            version = manifest.version,
            type = manifest.modelType,
            sizeBytes = mainFile.size,
            sha256 = mainFile.sha256,
            downloadUrl = "https://huggingface.co/${manifest.authorHuggingFace}/resolve/main/${mainFile.name}",
            contextLength = manifest.defaultContext,
            recommendedRamMb = manifest.recommendedRamMb,
            authorHuggingFace = manifest.authorHuggingFace
        )
    }

    private fun validarArchivo(file: ModelManifestFile): ModelManifestFile {
        require(file.name.isNotBlank()) { "El nombre del fichero del manifiesto está vacío." }
        require(file.size > 0L) { "La talla del fichero '${file.name}' debe ser mayor que cero." }
        return file
    }
}
