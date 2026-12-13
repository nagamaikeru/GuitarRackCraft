// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.headtracking

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.WindowManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Explicit foreground-only camera tracking. No pictures stored or uploaded. */
class HeadTrackingActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var poseView: HeadPoseView
    private lateinit var ip: EditText
    private lateinit var port: EditText
    private lateinit var state: TextView
    private lateinit var values: TextView
    private lateinit var smoothLabel: TextView
    private lateinit var smoothing: SeekBar
    private lateinit var invertYaw: CheckBox
    private lateinit var invertPitch: CheckBox
    private lateinit var invertRoll: CheckBox
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var recenter: Button
    private lateinit var test: Button
    private val main by lazy { ContextCompat.getMainExecutor(this) }
    private val prefs by lazy { getSharedPreferences("head_tracking", MODE_PRIVATE) }
    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var detector: com.google.mlkit.vision.face.FaceDetector? = null
    private var session: Sender? = null
    private var testSender: Sender? = null
    private var generation = 0L
    private var requested = false
    private var zero: HeadAngles? = null
    private var raw: HeadAngles? = null
    private var last: HeadAngles? = null
    private var lastFaceId: Int? = null
    private var lastSeen = 0L
    private var lastLog = 0L
    private var frames = 0
    private var startedAt = 0L
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && requested && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) begin()
        else { requested = false; controls(); state.text = if (granted) "Tap Start when ready." else "Camera permission denied." }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Head tracking / OSC"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (16 * resources.displayMetrics.density).toInt()
            setPadding(p,p,p,p)
        }
        fun label(s: String) = TextView(this).apply { text = s; root.addView(this) }
        fun field(s: String, number: Boolean) = EditText(this).apply {
            setSingleLine(true)
            inputType = if (number) android.text.InputType.TYPE_CLASS_NUMBER else
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(s)
            root.addView(this)
        }
        fun button(s: String, action: () -> Unit) = Button(this).apply {
            text = s; setOnClickListener { action() }; root.addView(this)
        }
        fun check(s: String, key: String) = CheckBox(this).apply {
            text = s; isChecked = prefs.getBoolean(key, false)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean(key, checked).apply() }
            root.addView(this)
        }
        label("Camera tracking (experimental). Start music first, then return here. Keep this screen visible. Camera frames are processed on the device. Tracking stops when you leave.")
        label("SPARTA: Enable Rotation ON, OSC port 9000. Localhost requires no Wi-Fi.")
        label("Destination IPv4")
        ip = field(prefs.getString("ip", "127.0.0.1") ?: "127.0.0.1", false)
        label("UDP port")
        port = field(prefs.getInt("port",9000).toString(), true)
        previewView = PreviewView(this).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
        root.addView(previewView, LinearLayout.LayoutParams(-1, (210 * resources.displayMetrics.density).toInt()))
        val showCamera = CheckBox(this).apply {
            text = "Show camera preview"
            isChecked = prefs.getBoolean("show_camera", true)
            previewView.visibility = if (isChecked) android.view.View.VISIBLE else android.view.View.GONE
            setOnCheckedChangeListener { _, checked ->
                previewView.visibility = if (checked) android.view.View.VISIBLE else android.view.View.GONE
                prefs.edit().putBoolean("show_camera", checked).apply()
            }
        }
        root.addView(showCamera)
        poseView = HeadPoseView(this)
        root.addView(poseView, LinearLayout.LayoutParams(-1, (180 * resources.displayMetrics.density).toInt()))
        label("Left: filtered camera angles before inversion. Right: OSC output after inversion. Front view: +yaw nose right, +pitch nose up, +roll counterclockwise.")
        state = label("Stopped")
        values = label("Yaw 0.0°   Pitch 0.0°   Roll 0.0°")
        start = button("Start camera tracking") {
            if (requested || session != null) return@button
            requested = true
            controls()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) begin()
            else permission.launch(Manifest.permission.CAMERA)
        }
        stop = button("Stop tracking") { end("Stopped") }
        recenter = button("Recenter / look straight") {
            zero = raw; last = null
            // Update the model only when a new pose is queued for OSC.
            state.text = if (raw == null) "Recenter on next valid face." else "Centered."
        }
        test = button("OSC test (Yaw +45°)") {
            try {
                val (address,p) = destination()
                testSender?.close()
                val sender = Sender(address,p) { message -> main.execute { if (!isDestroyed) state.text = message } }
                testSender = sender
                val angle = HeadAngles(45f,0f,0f)
                sender.send(angle)
                poseView.showTest(angle)
                values.text = "Test OSC: Yaw 45.0°   Pitch 0.0°   Roll 0.0°"
                state.text = "Test queued: +45° yaw. Check SPARTA."
            } catch(e: Exception) { state.text = "Invalid destination: ${e.message}" }
        }
        smoothLabel = label("Smoothing: 20%")
        smoothing = SeekBar(this).apply {
            max = 90; progress = prefs.getInt("smoothing",20).coerceIn(0,90)
            root.addView(this)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    smoothLabel.text = "Smoothing: $value%"
                    if (fromUser) prefs.edit().putInt("smoothing",value).apply()
                }
            })
        }
        smoothLabel.text = "Smoothing: ${smoothing.progress}%"
        invertYaw = check("Invert yaw", "yaw")
        invertPitch = check("Invert pitch", "pitch")
        invertRoll = check("Invert roll", "roll")
        button("Back to rack") { finish() }
        setContentView(ScrollView(this).apply { addView(root) })
        controls()
    }

    private fun controls() {
        val busy = requested || session != null
        start.isEnabled = !busy
        stop.isEnabled = busy
        recenter.isEnabled = session != null
        ip.isEnabled = !busy; port.isEnabled = !busy
        test.isEnabled = !busy
    }

    private fun destination(): Pair<InetAddress,Int> {
        val address = InetAddress.getByAddress(HeadOsc.ipv4(ip.text.toString()))
        val p = port.text.toString().toIntOrNull() ?: error("Invalid port")
        require(p in 1..65535) { "Port must be 1–65535" }
        prefs.edit().putString("ip",ip.text.toString().trim()).putInt("port",p).apply()
        return address to p
    }

    private fun begin() {
        if (!requested || session != null) return
        try {
            val (address,p) = destination()
            testSender?.close(); testSender = null
            val token = ++generation
            val sender = Sender(address,p) { message ->
                main.execute { if (generation == token && session != null) end(message) }
            }
            session = sender
            zero = null; raw = null; last = null; lastFaceId = null; lastSeen = 0L
            frames = 0; startedAt = SystemClock.elapsedRealtime(); lastLog = 0
            poseView.reset()
            values.text = "Yaw 0.0°   Pitch 0.0°   Roll 0.0°"
            state.text = "Opening front camera..."
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            controls()
            val future = ProcessCameraProvider.getInstance(this)
            future.addListener({
                if (generation != token || session !== sender || isFinishing) return@addListener
                try {
                    val cp = future.get()
                    provider = cp
                    val d = FaceDetection.getClient(FaceDetectorOptions.Builder()
                        .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                        .enableTracking().build())
                    detector = d
                    val pv = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                    val an = ImageAnalysis.Builder()
                        .setTargetResolution(Size(640,480))
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                    preview = pv; analysis = an
                    an.setAnalyzer(main) { image -> analyze(image,d,token,sender) }
                    cp.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA,pv,an)
                    state.text = "Look straight at the camera to center."
                    Log.i("GRC-HeadTracking","Started foreground camera; OSC target port=$p")
                } catch(e: Exception) { end("Camera start failed: ${e.message}") }
            },main)
        } catch(e: Exception) { end("Tracking start failed: ${e.message}") }
    }

    @androidx.camera.core.ExperimentalGetImage
    private fun analyze(image: ImageProxy, d: com.google.mlkit.vision.face.FaceDetector,
                        token: Long, sender: Sender) {
        if (generation != token || session !== sender) { image.close(); return }
        val media = image.image
        if (media == null) { image.close(); return }
        val captured = SystemClock.elapsedRealtime()
        try {
            val input = InputImage.fromMediaImage(media,image.imageInfo.rotationDegrees)
            d.process(input).addOnCompleteListener(main) { result ->
                try {
                    if (generation != token || session !== sender) return@addOnCompleteListener
                    if (!result.isSuccessful) { end("Face detector failed: ${result.exception?.message}"); return@addOnCompleteListener }
                    val faces = result.result.orEmpty()
                    val now = SystemClock.elapsedRealtime()
                    // Do not silently switch to a different person's head.
                    val face = if (lastFaceId != null) faces.firstOrNull { it.trackingId == lastFaceId }
                               else faces.singleOrNull()
                    if (face == null) {
                        raw = null; last = null
                        if (now-lastSeen > 1000) lastFaceId = null
                        poseView.hold("Face lost - holding")
                        state.text = "Face lost or multiple faces. Holding last angle; no OSC sent."
                        return@addOnCompleteListener
                    }
                    val a = HeadAngles(face.headEulerAngleY, face.headEulerAngleX, face.headEulerAngleZ)
                    if (!a.finite()) return@addOnCompleteListener
                    lastFaceId = face.trackingId
                    lastSeen = now; raw = a
                    if (zero == null) zero = a
                    val rel = HeadOsc.relative(a,zero!!)
                    val filtered = last?.let { HeadOsc.smooth(it,rel,1f-smoothing.progress/100f) } ?: rel
                    last = filtered
                    val out = HeadOsc.invert(filtered,invertYaw.isChecked,invertPitch.isChecked,invertRoll.isChecked)
                    sender.send(out)
                    poseView.update(filtered, out)
                    frames++
                    val fps = frames * 1000.0 / (now-startedAt).coerceAtLeast(1)
                    val ms = now-captured
                    values.text = String.format(Locale.US,"Yaw %.1f°   Pitch %.1f°   Roll %.1f°",out.yaw,out.pitch,out.roll)
                    state.text = String.format(Locale.US,"Tracking %.1f fps | analysis %d ms | OSC sent %d",fps,ms,sender.sent.get())
                    if (now-lastLog >= 5000) {
                        lastLog = now
                        Log.i("GRC-HeadTracking","frames=$frames sent=${sender.sent.get()} analysisMs=$ms fps=$fps")
                    }
                } finally { image.close() }
            }
        } catch(e: Exception) {
            image.close()
            if (generation == token) end("Camera analysis failed: ${e.message}")
        }
    }

    private fun end(message: String) {
        ++generation
        requested = false
        session?.close(); session = null
        testSender?.close(); testSender = null
        analysis?.clearAnalyzer()
        val useCases = listOfNotNull(preview,analysis)
        if (useCases.isNotEmpty()) runCatching { provider?.unbind(*useCases.toTypedArray()) }
        preview = null; analysis = null; provider = null
        detector?.close(); detector = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        raw = null; zero = null; last = null; lastFaceId = null
        poseView.hold("Stopped - last pose")
        state.text = message
        Log.i("GRC-HeadTracking",message)
        controls()
    }

    override fun onStop() {
        super.onStop()
        end("Stopped (screen not visible).")
    }

    /** Bounded latest-only UDP queue. Never uses the audio thread. */
    private class Sender(private val address: InetAddress,private val port: Int,
                         private val error: (String) -> Unit) {
        private val executor = ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,ArrayBlockingQueue<Runnable>(1),
            ThreadPoolExecutor.DiscardOldestPolicy())
        private var socket: DatagramSocket? = null
        private var closed = false
        val sent = AtomicLong()
        fun send(a: HeadAngles) {
            val bytes = HeadOsc.packet(a)
            executor.execute {
                try {
                    synchronized(this) {
                        if (closed) return@execute
                        val s = socket ?: DatagramSocket().also { socket = it }
                        s.send(DatagramPacket(bytes,bytes.size,address,port))
                        sent.incrementAndGet()
                    }
                } catch(e: Exception) { error("OSC send failed: ${e.message}") }
            }
        }
        @Synchronized fun close() {
            closed = true
            executor.shutdownNow()
            socket?.close(); socket = null
        }
    }
}
