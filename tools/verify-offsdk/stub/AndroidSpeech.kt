package android.speech.tts

import android.content.Context
import java.util.Locale

class TextToSpeech(
    @Suppress("UNUSED_PARAMETER") context: Context,
    @Suppress("UNUSED_PARAMETER") listener: OnInitListener
) {
    interface OnInitListener {
        fun onInit(status: Int)
    }

    data class Voice(
        val name: String,
        val locale: Locale?,
        val quality: Int,
        val isNetworkConnectionRequired: Boolean
    )

    var voices: List<Voice> = emptyList()
    private var pitch: Float = 1f
    private var speechRate: Float = 1f

    fun setLanguage(locale: Locale): Int = SUCCESS
    fun setVoice(voice: Voice): Int = SUCCESS
    fun setPitch(value: Float): Int {
        pitch = value
        return SUCCESS
    }
    fun setSpeechRate(value: Float): Int {
        speechRate = value
        return SUCCESS
    }
    fun speak(text: String, queueMode: Int, params: Map<String, String>?, utteranceId: String): Int = ERROR

    companion object {
        const val SUCCESS = 0
        const val ERROR = -1
        const val LANG_MISSING_DATA = -1
        const val LANG_NOT_SUPPORTED = -2
        const val QUEUE_FLUSH = 0
    }
}
