package com.salmix.sensorbridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity(), SensorEventListener, LocationListener {

    private val UDP_PORT = 5005
    private val REQ_PERMS = 101

    private lateinit var sensorManager: SensorManager
    private lateinit var locationManager: LocationManager
    private lateinit var micModule: MicModule
    private lateinit var speakerModule: SpeakerModule
    private lateinit var cameraStreamer: CameraStreamer

    private lateinit var ipInput: EditText
    private lateinit var statusTv: TextView
    private lateinit var telemetryTv: TextView

    private lateinit var swGps: Switch
    private lateinit var swSensors: Switch
    private lateinit var swMic: Switch
    private lateinit var swCamera: Switch
    private lateinit var swSpeaker: Switch

    @Volatile
    private var targetIp = ""
    private var udpSock: DatagramSocket? = null
    private var mcastLock: WifiManager.MulticastLock? = null
    @Volatile
    private var running = true

    // Live sensor values
    private var gpsOk = false
    private var lat = 0.0
    private var lon = 0.0
    private var speedKmh = 0f
    private var altM = 0f
    private var headingDeg = 0f
    private var luxVal = 0f
    private var hpaVal = 0f
    private var stepCount = 0

    private val mainHandler = Handler(Looper.getMainLooper())
    private val txRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            sendTelemetry()
            updateTelemetryUi()
            mainHandler.postDelayed(this, 60L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        micModule = MicModule(this)
        speakerModule = SpeakerModule(this)
        cameraStreamer = CameraStreamer(this, this)

        val prefs = getSharedPreferences("sensor_bridge", Context.MODE_PRIVATE)
        targetIp = prefs.getString("coderun_ip", "") ?: ""

        buildUi()
        startUdpLoop()
        requestAllPermissions()
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#020617"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 28, 28, 28)
        }

        val title = TextView(this).apply {
            text = "SENSOR BRIDGE PRO — کیت ماژول‌های مجازی"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#06B6D4"))
            gravity = Gravity.CENTER
        }
        root.addView(title, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        statusTv = TextView(this).apply {
            text = "در انتظار کشف برد CodeRun روی شبکه..."
            textSize = 13f
            setTextColor(Color.parseColor("#F59E0B"))
            gravity = Gravity.CENTER
            setPadding(0, 10, 0, 14)
        }
        root.addView(statusTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val ipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ipInput = EditText(this).apply {
            hint = "IP برد CodeRun (مثلا 192.168.43.15)"
            setText(targetIp)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(20, 18, 20, 18)
            textSize = 14f
        }
        val btnSetIp = Button(this).apply {
            text = "تایید IP"
            setBackgroundColor(Color.parseColor("#06B6D4"))
            setTextColor(Color.parseColor("#020617"))
            setOnClickListener {
                targetIp = ipInput.text.toString().trim()
                cameraStreamer.targetIp = targetIp
                getSharedPreferences("sensor_bridge", Context.MODE_PRIVATE)
                    .edit().putString("coderun_ip", targetIp).apply()
                if (targetIp.isNotEmpty()) {
                    statusTv.text = "در حال ارسال به $targetIp"
                    statusTv.setTextColor(Color.parseColor("#38BDF8"))
                }
            }
        }
        ipRow.addView(ipInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.5f).apply { marginEnd = 8 })
        ipRow.addView(btnSetIp, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.7f))
        root.addView(ipRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = 16 })

        swGps = addModuleSwitch(root, "ماژول GPS (مکان، سرعت، ارتفاع)", true) { on ->
            if (on) startGps() else locationManager.removeUpdates(this)
        }
        swSensors = addModuleSwitch(root, "قطب‌نما + نورسنج + فشارسنج + گام‌شمار", true) { on ->
            if (on) registerSensors() else sensorManager.unregisterListener(this)
        }
        swMic = addModuleSwitch(root, "ماژول میکروفون (سنسور شدت صدا dB)", false) { on ->
            if (on) {
                if (hasPerm(Manifest.permission.RECORD_AUDIO)) micModule.start()
                else {
                    swMic.isChecked = false
                    requestAllPermissions()
                }
            } else {
                micModule.stop()
            }
        }
        swCamera = addModuleSwitch(root, "ماژول دوربین زنده (120x90 + حرکت + رنگ)", false) { on ->
            if (on) {
                if (hasPerm(Manifest.permission.CAMERA)) {
                    cameraStreamer.targetIp = targetIp
                    cameraStreamer.start()
                } else {
                    swCamera.isChecked = false
                    requestAllPermissions()
                }
            } else {
                cameraStreamer.stop()
            }
        }
        swSpeaker = addModuleSwitch(root, "ماژول بلندگو (پخش سخنگو و آژیر از CodeRun)", true) { on ->
            speakerModule.enabled = on
            if (!on) speakerModule.setSiren(false)
        }

        val btnPerm = Button(this).apply {
            text = "تایید مجوزهای دوربین / میکروفون / GPS"
            setBackgroundColor(Color.parseColor("#1E293B"))
            setTextColor(Color.parseColor("#38BDF8"))
            setOnClickListener { requestAllPermissions() }
        }
        root.addView(btnPerm, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = 8
            bottomMargin = 14
        })

        telemetryTv = TextView(this).apply {
            text = "داده سنسورها..."
            textSize = 13f
            setTextColor(Color.parseColor("#E2E8F0"))
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(24, 20, 24, 20)
        }
        root.addView(telemetryTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun addModuleSwitch(parent: LinearLayout, label: String, def: Boolean, onChanged: (Boolean) -> Unit): Switch {
        return Switch(this).apply {
            text = label
            isChecked = def
            textSize = 14f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(22, 22, 22, 22)
            setOnCheckedChangeListener { _, isChecked -> onChanged(isChecked) }
            parent.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = 10 })
        }
    }

    private fun hasPerm(p: String) = ActivityCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun requestAllPermissions() {
        val needed = listOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION
        ).filter { !hasPerm(it) }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_PERMS)
        } else {
            if (swGps.isChecked) startGps()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (swGps.isChecked && hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) startGps()
    }

    private fun startGps() {
        if (!hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) return
        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 400L, 0.5f, this)
            locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1500L, 2f, this)
        } catch (_: Exception) {
        }
    }

    private fun registerSensors() {
        listOf(
            Sensor.TYPE_ROTATION_VECTOR,
            Sensor.TYPE_LIGHT,
            Sensor.TYPE_PRESSURE,
            Sensor.TYPE_STEP_COUNTER
        ).forEach { type ->
            sensorManager.getDefaultSensor(type)?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
            }
        }
    }

    private fun startUdpLoop() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            mcastLock = wm.createMulticastLock("sensorbridge").apply {
                setReferenceCounted(true)
                acquire()
            }
        } catch (_: Exception) {
        }
        thread(start = true) {
            try {
                val sock = DatagramSocket(UDP_PORT).apply {
                    broadcast = true
                    soTimeout = 1000
                }
                udpSock = sock
                val buf = ByteArray(512)
                while (running) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                        val sender = pkt.address.hostAddress ?: ""
                        if (msg == "SB_HELLO") {
                            if (sender.isNotBlank() && sender != targetIp) {
                                targetIp = sender
                                cameraStreamer.targetIp = sender
                                runOnUiThread {
                                    ipInput.setText(sender)
                                    statusTv.text = "متصل به CodeRun ($sender)"
                                    statusTv.setTextColor(Color.parseColor("#10B981"))
                                }
                            }
                            val ack = "SB_PHONE".toByteArray(Charsets.UTF_8)
                            sock.send(DatagramPacket(ack, ack.size, pkt.address, UDP_PORT))
                        } else if (msg.startsWith("TTS:")) {
                            val txt = msg.substring(4)
                            runOnUiThread { speakerModule.speak(txt) }
                        } else if (msg.startsWith("SIREN:")) {
                            val on = msg.substring(6).trim() == "1"
                            speakerModule.setSiren(on)
                        } else if (msg.startsWith("TONE:")) {
                            val parts = msg.substring(5).split(",")
                            val ms = parts.getOrNull(1)?.toIntOrNull() ?: 220
                            speakerModule.beep(ms)
                        }
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun sendTelemetry() {
        val ip = targetIp.trim()
        val sock = udpSock ?: return
        if (ip.isEmpty()) return

        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val batt = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)

        val line = String.format(
            Locale.US,
            "SB_DATA:%d,%.5f,%.5f,%.1f,%.1f,%.0f,%.0f,%.1f,%.1f,%d,%d,%d,%d,%d,%d",
            if (gpsOk) 1 else 0,
            lat, lon, speedKmh, altM,
            headingDeg, luxVal, hpaVal,
            micModule.currentDb, stepCount,
            cameraStreamer.motionPct,
            cameraStreamer.centerR, cameraStreamer.centerG, cameraStreamer.centerB,
            batt
        )
        thread(start = true) {
            try {
                val bytes = line.toByteArray(Charsets.UTF_8)
                sock.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(ip), UDP_PORT))
            } catch (_: Exception) {
            }
        }
    }

    private fun updateTelemetryUi() {
        telemetryTv.text = String.format(
            Locale.US,
            "GPS: %.1f km/h | Lat: %.4f, Lon: %.4f\nقطب‌نما: %.0f° | نور: %.0f Lux | فشار: %.0f hPa\nمیکروفون: %.0f dB | گام: %d\nدوربین: حرکت %d%% | رنگ (%d,%d,%d)",
            speedKmh, lat, lon, headingDeg, luxVal, hpaVal,
            micModule.currentDb, stepCount,
            cameraStreamer.motionPct,
            cameraStreamer.centerR, cameraStreamer.centerG, cameraStreamer.centerB
        )
    }

    override fun onResume() {
        super.onResume()
        if (swSensors.isChecked) registerSensors()
        if (swGps.isChecked) startGps()
        mainHandler.post(txRunnable)
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
        mainHandler.removeCallbacks(txRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        running = false
        micModule.stop()
        cameraStreamer.stop()
        speakerModule.release()
        try {
            udpSock?.close()
        } catch (_: Exception) {
        }
        try {
            if (mcastLock?.isHeld == true) mcastLock?.release()
        } catch (_: Exception) {
        }
    }

    override fun onLocationChanged(loc: Location) {
        gpsOk = true
        lat = loc.latitude
        lon = loc.longitude
        speedKmh = loc.speed * 3.6f
        altM = loc.altitude.toFloat()
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                val r = FloatArray(9)
                val o = FloatArray(3)
                SensorManager.getRotationMatrixFromVector(r, event.values)
                SensorManager.getOrientation(r, o)
                var deg = Math.toDegrees(o[0].toDouble()).toFloat()
                if (deg < 0f) deg += 360f
                headingDeg = deg
            }
            Sensor.TYPE_LIGHT -> luxVal = event.values[0]
            Sensor.TYPE_PRESSURE -> hpaVal = event.values[0]
            Sensor.TYPE_STEP_COUNTER -> stepCount = event.values[0].toInt()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
}
