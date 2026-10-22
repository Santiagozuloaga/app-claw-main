package com.example.clawcode.core.model

data class ModelDescriptor(
    val id: String,
    val name: String,
    val version: String,
    val type: String = "gguf",
    val sizeBytes: Long,
    val sha256: String,
    val downloadUrl: String,
    val contextLength: Int = 8192,
    val recommendedRamMb: Int = 3072,
    // Sin valores de fabrica para lo que nadie midio: `quantType` se colaba en la pantalla como
    // reserva del puente cuando el runtime no reportaba cuantizacion, y `description` prometia
    // "inferencia GGUF On-Device en Android", que esta build no hace.
    val quantType: String = "",
    val authorHuggingFace: String = "",
    val description: String = ""
)

enum class DownloadStatus {
    NOT_DOWNLOADED,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    INSTALLED,
    ACTIVE,
    ERROR
}

data class ModelDownloadProgress(
    val modelId: String,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val progressPercent: Float = 0f,
    val downloadSpeedKbps: Long = 0L,
    val status: DownloadStatus = DownloadStatus.NOT_DOWNLOADED,
    val errorMessage: String? = null
)
