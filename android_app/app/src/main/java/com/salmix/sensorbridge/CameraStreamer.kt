package com.salmix.sensorbridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import kotlin.math.abs

class CameraStreamer(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner
) {
    companion object {
        const val CAM_W = 120
        const val CAM_H = 90
        const val TCP_PORT = 5010
    }

    @Volatile
    var enabled: Boolean = false
        private set

    @Volatile
    var targetIp: String = ""

    @Volatile
    var motionPct: Int = 0
        private set

    @Volatile
    var centerR: Int = 0
        private set

    @Volatile
    var centerG: Int = 0
        private set

    @Volatile
    var centerB: Int = 0
        private set

    private val executor = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var prevLuma: IntArray? = null
    private var lastFrameMs = 0L

    private var tcpSocket: Socket? = null
    private var tcpOut: OutputStream? = null
    private var lastConnectTryMs = 0L

    fun start() {
        if (enabled) return
        if (ActivityCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        enabled = true
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!enabled) return@addListener
            try {
                val prov = future.get()
                provider = prov
                val analysis = ImageAnalysis.Builder()
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                analysis.setAnalyzer(executor) { image ->
                    processFrame(image)
                }

                prov.unbindAll()
                prov.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
            } catch (_: Exception) {
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun stop() {
        enabled = false
        motionPct = 0
        try {
            provider?.unbindAll()
        } catch (_: Exception) {
        }
        closeTcp()
    }

    private fun closeTcp() {
        try {
            tcpSocket?.close()
        } catch (_: Exception) {
        }
        tcpSocket = null
        tcpOut = null
    }

    private fun ensureTcp(): OutputStream? {
        val ip = targetIp.trim()
        if (ip.isEmpty()) return null
        if (tcpSocket?.isConnected == true && tcpSocket?.isClosed == false && tcpOut != null) {
            return tcpOut
        }
        val now = System.currentTimeMillis()
        if (now - lastConnectTryMs < 1500) return null
        lastConnectTryMs = now
        closeTcp()
        return try {
            val s = Socket()
            s.connect(InetSocketAddress(ip, TCP_PORT), 600)
            s.tcpNoDelay = true
            tcpSocket = s
            tcpOut = s.getOutputStream()
            tcpOut
        } catch (_: Exception) {
            closeTcp()
            null
        }
    }

    private fun processFrame(image: ImageProxy) {
        try {
            if (!enabled) return
            val now = System.currentTimeMillis()
            if (now - lastFrameMs < 90) return // ~11 fps cap
            lastFrameMs = now

            val plane = image.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val srcW = image.width
            val srcH = image.height
            val rot = image.imageInfo.rotationDegrees

            val frameOut = ByteArray(4 + CAM_W * CAM_H * 2)
            frameOut[0] = 'S'.code.toByte()
            frameOut[1] = 'B'.code.toByte()
            frameOut[2] = CAM_W.toByte()
            frameOut[3] = CAM_H.toByte()

            val curLuma = IntArray(CAM_W * CAM_H)
            var sumR = 0
            var sumG = 0
            var sumB = 0
            var centerCount = 0
            var diffSum = 0L

            val prev = prevLuma
            var outIdx = 4
            for (y in 0 until CAM_H) {
                for (x in 0 until CAM_W) {
                    val sx: Int
                    val sy: Int
                    when (rot) {
                        90 -> {
                            sx = (y * srcW) / CAM_H
                            sy = ((CAM_W - 1 - x) * srcH) / CAM_W
                        }
                        180 -> {
                            sx = ((CAM_W - 1 - x) * srcW) / CAM_W
                            sy = ((CAM_H - 1 - y) * srcH) / CAM_H
                        }
                        270 -> {
                            sx = ((CAM_H - 1 - y) * srcW) / CAM_H
                            sy = (x * srcH) / CAM_W
                        }
                        else -> {
                            sx = (x * srcW) / CAM_W
                            sy = (y * srcH) / CAM_H
                        }
                    }
                    val p = sy * rowStride + sx * pixelStride
                    val r = buf.get(p).toInt() and 0xFF
                    val g = buf.get(p + 1).toInt() and 0xFF
                    val b = buf.get(p + 2).toInt() and 0xFF

                    val luma = (r * 30 + g * 59 + b * 11) / 100
                    val idx = y * CAM_W + x
                    curLuma[idx] = luma
                    if (prev != null && abs(luma - prev[idx]) > 20) {
                        diffSum++
                    }

                    if (x in 52..67 && y in 37..52) {
                        sumR += r
                        sumG += g
                        sumB += b
                        centerCount++
                    }

                    val rgb565 = ((r and 0xF8) shl 8) or ((g and 0xFC) shl 3) or (b ushr 3)
                    // Little-endian uint16_t for ESP32 camBuf + tft.setSwapBytes(true)
                    frameOut[outIdx++] = (rgb565 and 0xFF).toByte()
                    frameOut[outIdx++] = ((rgb565 ushr 8) and 0xFF).toByte()
                }
            }
            prevLuma = curLuma

            if (centerCount > 0) {
                centerR = sumR / centerCount
                centerG = sumG / centerCount
                centerB = sumB / centerCount
            }
            motionPct = ((diffSum * 100) / (CAM_W * CAM_H)).toInt().coerceIn(0, 100)

            val out = ensureTcp()
            if (out != null) {
                try {
                    out.write(frameOut)
                    out.flush()
                } catch (_: Exception) {
                    closeTcp()
                }
            }
        } finally {
            image.close()
        }
    }
}
