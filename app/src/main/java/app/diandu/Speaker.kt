package app.diandu

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/**
 * Mandarin Text-to-Speech helper using the device's system TTS engine.
 * Initializes lazily on first speak() so startup stays instant.
 */
class Speaker(private val context: Context) : TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var ready = false
    private var initializing = false
    private var pendingText: String? = null
    private var pendingTrad: Boolean = false
    private var pendingOnError: ((String) -> Unit)? = null

    fun speak(text: String, traditional: Boolean = false, onError: ((String) -> Unit)? = null) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (ready && tts != null) {
            speakNow(clean, traditional, onError)
            return
        }
        pendingText = clean
        pendingTrad = traditional
        pendingOnError = onError
        if (!initializing) {
            initializing = true
            tts = TextToSpeech(context.applicationContext, this)
        }
    }

    override fun onInit(status: Int) {
        initializing = false
        if (status != TextToSpeech.SUCCESS) {
            Log.w(ReaderService.TAG, "TTS init failed: $status")
            ready = false
            pendingOnError?.invoke("TTS unavailable")
            clearPending()
            return
        }
        ready = true
        val text = pendingText
        val trad = pendingTrad
        val err = pendingOnError
        clearPending()
        if (text != null) speakNow(text, trad, err)
    }

    private fun speakNow(text: String, traditional: Boolean, onError: ((String) -> Unit)?) {
        val engine = tts ?: return
        val locales = if (traditional) {
            listOf(Locale.TAIWAN, Locale.SIMPLIFIED_CHINESE, Locale.CHINESE)
        } else {
            listOf(Locale.SIMPLIFIED_CHINESE, Locale.CHINA, Locale.CHINESE, Locale.TAIWAN)
        }
        var ok = false
        for (loc in locales) {
            val res = engine.setLanguage(loc)
            if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
                ok = true
                break
            }
        }
        if (!ok) {
            onError?.invoke("Chinese TTS voice not installed")
            return
        }
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "diandu-${System.nanoTime()}")
    }

    private fun clearPending() {
        pendingText = null
        pendingOnError = null
    }

    fun stop() {
        clearPending()
        runCatching { tts?.stop() }
    }

    fun shutdown() {
        clearPending()
        ready = false
        initializing = false
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
    }
}
