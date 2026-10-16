package com.example.clawcode.engine

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.example.clawcode.engine.file.FileParserEngine

class CameraModule(private val context: Context) {

    fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun createCaptureIntent(): Intent {
        return Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Nadie llama a este método en esta build: `MobileActionEngine` sólo usa `createCaptureIntent()`
     * y `hasCameraPermission()`, y el resultado de la captura no se devuelve a la app. Se conserva
     * porque es el punto de entrada previsto cuando se cablee el ActivityResult, no porque esté
     * funcionando: hoy ninguna foto se lee ni se convierte a texto por esta ruta.
     */
    fun processCapturedImageStream(uri: Uri): String {
        val parser = FileParserEngine(context)
        return parser.parseFileContent(uri, "image/jpeg")
    }
}
