package com.example.clawcode.engine.file

import android.content.Context
import android.net.Uri
import java.io.BufferedReader
import java.io.InputStreamReader

class FileParserEngine(private val context: Context) {

    fun parseFileContent(uri: Uri, mimeType: String?): String {
        return try {
            when {
                mimeType?.contains("pdf") == true || uri.toString().endsWith(".pdf", ignoreCase = true) -> {
                    parsePdfContent(uri)
                }
                mimeType?.contains("word") == true || mimeType?.contains("officedocument") == true || uri.toString().endsWith(".docx", ignoreCase = true) -> {
                    parseDocxContent(uri)
                }
                mimeType?.contains("text") == true || mimeType?.contains("json") == true || mimeType?.contains("csv") == true -> {
                    readTextFile(uri)
                }
                mimeType?.contains("zip") == true -> {
                    // Antes devolvía "[ZIP Archive Inspected - Contains compressed assets]": no se
                    // abrió ni un byte del archivo, así que el "inspected" y el "contains" eran
                    // inventados. Sin descompresor de entradas en esta ruta, se declara el vacío.
                    "[ZIP SIN INSPECCIONAR] '$uri' no se ha leído: esta build no lista ni extrae " +
                        "entradas de un archivo ZIP, así que no se sabe qué contiene."
                }
                mimeType?.startsWith("image/") == true -> {
                    OcrProcessor(context).processImageUri(uri)
                }
                else -> {
                    readTextFile(uri) // Fallback to raw text
                }
            }
        } catch (e: Exception) {
            "Error parsing file: ${e.message}"
        }
    }

    private fun parsePdfContent(uri: Uri): String {
        val stringBuilder = StringBuilder()
        var bytesLeidos = 0
        context.contentResolver.openInputStream(uri)?.use { inputStream ->
            val bytes = inputStream.readBytes()
            bytesLeidos = bytes.size
            val rawString = String(bytes, Charsets.ISO_8859_1)
            // Extract text stream objects inside PDF (between BT and ET operators)
            val regex = Regex("""BT\s+(.*?)\s+ET""", RegexOption.DOT_MATCHES_ALL)
            val matches = regex.findAll(rawString)
            for (match in matches) {
                val block = match.groupValues[1]
                val textRegex = Regex("""\((.*?)\)\s*Tj""")
                textRegex.findAll(block).forEach {
                    stringBuilder.append(it.groupValues[1]).append(" ")
                }
            }
        }
        val result = stringBuilder.toString().trim()
        return if (result.isNotBlank()) {
            "[PDF DOCUMENT EXTRACTED]\n$result"
        } else {
            // Decir "Analyzed - PDF procesado estructuralmente" vendía un análisis que no ocurrió:
            // se barrieron los bytes y la regex no encontró texto literal. En un PDF moderno los
            // flujos van comprimidos (FlateDecode) y aquí no hay descompresor de objetos, así que
            // del archivo no se sacó nada y hay que decirlo.
            "[PDF SIN TEXTO EXTRAÍDO] Se leyeron $bytesLeidos bytes y la búsqueda de literales " +
                "(BT/ET con operador Tj) no encontró texto. Suele significar que el contenido va " +
                "comprimido o que es un documento escaneado: esta build no descomprime objetos PDF " +
                "ni hace OCR, así que del archivo no se extrajo nada."
        }
    }

    private fun parseDocxContent(uri: Uri): String {
        val stringBuilder = StringBuilder()
        var entradasZip = 0
        var encontroDocumentoXml = false
        context.contentResolver.openInputStream(uri)?.use { inputStream ->
            java.util.zip.ZipInputStream(inputStream).use { zipStream ->
                var entry = zipStream.nextEntry
                while (entry != null) {
                    entradasZip++
                    if (entry.name == "word/document.xml") {
                        encontroDocumentoXml = true
                        val reader = BufferedReader(InputStreamReader(zipStream, Charsets.UTF_8))
                        val xmlContent = reader.readText()
                        // Strip XML tags to get pure paragraph text
                        val cleanText = xmlContent.replace(Regex("<[^>]*>"), " ")
                            .replace(Regex("\\s+"), " ")
                            .trim()
                        stringBuilder.append(cleanText)
                        break
                    }
                    zipStream.closeEntry()
                    entry = zipStream.nextEntry
                }
            }
        }
        val result = stringBuilder.toString().trim()
        return if (result.isNotBlank()) {
            "[DOCX DOCUMENT EXTRACTED]\n$result"
        } else {
            // "Documento procesado correctamente" se devolvía también cuando el .docx no traía
            // word/document.xml o cuando ese documento venía vacío: un éxito afirmado sin texto.
            val motivo = if (entradasZip == 0) {
                "el archivo no contiene ninguna entrada ZIP legible"
            } else if (!encontroDocumentoXml) {
                "entre sus $entradasZip entradas ZIP no está word/document.xml"
            } else {
                "word/document.xml está entre sus $entradasZip entradas, pero no trae párrafos con texto"
            }
            "[DOCX SIN TEXTO EXTRAÍDO] Se recorrieron las entradas del paquete y $motivo. Del " +
                "documento no se leyó ningún contenido; no lo describas como procesado."
        }
    }

    private fun readTextFile(uri: Uri): String {
        val stringBuilder = StringBuilder()
        context.contentResolver.openInputStream(uri)?.use { inputStream ->
            BufferedReader(InputStreamReader(inputStream)).use { reader ->
                var line: String? = reader.readLine()
                while (line != null) {
                    stringBuilder.append(line).append("\n")
                    line = reader.readLine()
                }
            }
        }
        return stringBuilder.toString()
    }
}
