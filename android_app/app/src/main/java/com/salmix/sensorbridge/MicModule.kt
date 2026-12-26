package com.salmix.sensorbridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.app.ActivityCompat
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.sqrt

class MicModule(private val context: Context) {
    @Volatile
    var enabled: Boolean = false
        private set

    @Volatile
    var currentDb: Float = 0f
        private set

    private var running = false
    private var recorder: AudioRecord? = null

    fun start() {
        if (running) return
        if (ActivityCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(1024)

        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return
        }

        recorder = rec
        running = true
        enabled = true
        rec.startRecording()

        thread(start = true) {
            val buf = ShortArray(512)
            while (running) {
                val read = rec.read(buf, 0, buf.size)
                if (read > 0) {
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = buf[i].toDouble()
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / read)
                    val db = if (rms > 1.0) (20.0 * log10(rms)).toFloat() else 0f
                    currentDb = (currentDb * 0.6f + db.coerceIn(0f, 100f) * 0.4f)
                }
            }
        }
    }

    fun stop() {
        running = false
        enabled = false
        currentDb = 0f
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
    }
}
