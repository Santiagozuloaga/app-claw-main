package android.widget

import android.content.Context

class Toast private constructor(val text: String) {
    fun show() {
        mensajes += text
    }

    companion object {
        const val LENGTH_SHORT = 0
        val mensajes = mutableListOf<String>()

        fun makeText(context: Context, text: String, duration: Int): Toast = Toast(text)
    }
}
