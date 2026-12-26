package com.salmix.sensorbridge

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.speech.tts.TextToSpeech
import java.util.Locale
import kotlin.concurrent.thread

class SpeakerModule(context: Context) : TextToSpeech.OnInitListener {
    @Volatile
    var enabled: Boolean = true

    private var tts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    private var ttsReady = false
    private val toneGen = ToneGenerator(AudioManager.STREAM_ALARM, 95)

    @Volatile
    private var sirenActive = false

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val fa = Locale("fa", "IR")
            val res = tts?.setLanguage(fa) ?: TextToSpeech.LANG_NOT_SUPPORTED
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale.US)
            }
            ttsReady = true
        }
    }

    fun speak(text: String) {
        if (!enabled || !ttsReady || text.isBlank()) return
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "sb_${System.currentTimeMillis()}")
    }

    fun beep(durationMs: Int = 220) {
        if (!enabled) return
        try {
            toneGen.startTone(ToneGenerator.TONE_PROP_BEEP2, durationMs.coerceIn(50, 1500))
        } catch (_: Exception) {
        }
    }

    fun setSiren(on: Boolean) {
        if (!enabled) {
            sirenActive = false
            return
        }
        if (on == sirenActive) return
        sirenActive = on
        if (on) {
            thread(start = true) {
                while (sirenActive && enabled) {
                    try {
                        toneGen.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 320)
                        Thread.sleep(380)
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        }
    }

    fun release() {
        sirenActive = false
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        try {
            toneGen.release()
        } catch (_: Exception) {
        }
    }
}
