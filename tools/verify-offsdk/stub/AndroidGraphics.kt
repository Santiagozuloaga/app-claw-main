package android.graphics

import java.io.OutputStream

/**
 * STUB SOLO PARA VERIFICACIÓN DE COMPILACIÓN FUERA DE ANDROID. NO forma parte de la app.
 *
 * Es FUNCIONAL, no vacío: `compress()` escribe bytes reales en el OutputStream y lanza si el bitmap
 * ya se recicló, igual que el de Android. Así el arnés puede medir de verdad la ruta de la cámara —
 * los bytes que aparecen en el chat son los que hay en el fichero — y forzar el camino de fallo
 * reciclando el bitmap antes de guardar.
 *
 * `crearPrueba` no existe en Android: es el punto de inyección del arnés para entregar una imagen
 * con dimensiones conocidas.
 */
class Bitmap(
    val width: Int,
    val height: Int,
    private val pixeles: ByteArray
) {

    enum class CompressFormat { PNG, JPEG, WEBP }

    private var reciclada = false

    fun recycle() {
        reciclada = true
    }

    fun compress(format: CompressFormat, quality: Int, out: OutputStream): Boolean {
        check(!reciclada) { "Cannot compress a recycled bitmap" }
        val cabecera = if (format == CompressFormat.PNG)
            byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
        else
            byteArrayOf('J'.code.toByte(), 'F'.code.toByte())
        out.write(cabecera)
        out.write(pixeles)
        out.flush()
        return true
    }

    companion object {
        fun crearPrueba(anchoPx: Int, altoPx: Int, bytesPorPixel: Int = 3): Bitmap =
            Bitmap(anchoPx, altoPx, ByteArray(anchoPx * altoPx * bytesPorPixel) { (it % 251).toByte() })
    }
}
