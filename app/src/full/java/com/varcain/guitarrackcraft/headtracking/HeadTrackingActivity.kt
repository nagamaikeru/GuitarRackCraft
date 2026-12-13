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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import com.varcain.guitarrackcraft.engine.MusicDiagnostics
import android.hardware.camera2.CameraCharacteristics
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop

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
    @Volatile private var generation = 0L
    private var requested = false
    private data class Config(val smoothing: Int=20,val yaw:Boolean=false,val pitch:Boolean=false,val roll:Boolean=false)
    private val config=AtomicReference(Config())
    private val centerRequest=AtomicLong()
    private class TrackingState(val token:Long,val startedAt:Long=SystemClock.elapsedRealtime()) {
        var zero:HeadAngles?=null
        var last:HeadAngles?=null
        var lastFaceId:Int?=null
        var lastSeen=0L
        var centerVersion=-1L
        var frames=0
        var lastLog=0L
        @Volatile var sensorRealtime=false
    }
    private data class UiPose(val token:Long,val raw:HeadAngles?,val out:HeadAngles?,
        val text:String,val time:Long)
    private val pendingUi=AtomicReference<UiPose?>(null)
    private val uiPosted=AtomicBoolean(false)
    private var lastUiText=0L
    private companion object {
        // Process-lifetime single worker also receives completion callbacks after a camera is closed,
        // so every in-flight ImageProxy can still be released. No camera kept alive on stop.
        val cameraWorker=Executors.newSingleThreadExecutor { r -> Thread(r,"GRC head analysis") }
    }
    private fun refreshConfig() {
        if (::invertYaw.isInitialized && ::invertPitch.isInitialized && ::invertRoll.isInitialized && ::smoothing.isInitialized)
            config.set(Config(smoothing.progress,invertYaw.isChecked,invertPitch.isChecked,invertRoll.isChecked))
    }
    private fun publishUi(p:UiPose) {
        pendingUi.set(p)
        if(uiPosted.compareAndSet(false,true)) main.execute { drainUi() }
    }
    private fun drainUi() {
        val p=pendingUi.getAndSet(null)
        if(p!=null && p.token==generation && !isDestroyed) {
            if(p.out!=null && p.raw!=null) poseView.update(p.raw,p.out) else poseView.hold("Face lost - holding")
            if(p.time-lastUiText>=100 || p.out==null) {
                lastUiText=p.time
                if(p.out!=null) values.text=String.format(Locale.US,"Yaw %.1f°   Pitch %.1f°   Roll %.1f°",p.out.yaw,p.out.pitch,p.out.roll)
                state.text=p.text
            }
        }
        uiPosted.set(false)
        if(pendingUi.get()!=null && uiPosted.compareAndSet(false,true)) main.execute { drainUi() }
    }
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
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean(key, checked).apply(); refreshConfig() }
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
        label("Rear view: queued OSC angles after inversion. Display interpolation is separate from OSC. For lower audio delay select Head Tracking in Music input & headphone EQ > Stability, then reopen playback.")
        state = label("Stopped")
        values = label("Yaw 0.0°   Pitch 0.0°   Roll 0.0°")
        start = button("Start camera tracking") {
            if (requested || session != null) return@button
            if (HeadBridgeService.running()) { state.text="Stop the external bridge first."; return@button }
            requested = true
            controls()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) begin()
            else permission.launch(Manifest.permission.CAMERA)
        }
        stop = button("Stop tracking") { end("Stopped") }
        recenter = button("Recenter / look straight") {
            centerRequest.incrementAndGet()
            state.text = "Recenter on next valid face."
        }
        test = button("OSC test (Yaw +45°)") {
            if (HeadBridgeService.running()) { state.text="Stop the external bridge first."; return@button }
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
                    refreshConfig()
                }
            })
        }
        smoothLabel.text = "Smoothing: ${smoothing.progress}%"
        invertYaw = check("Invert yaw", "yaw")
        invertPitch = check("Invert pitch", "pitch")
        invertRoll = check("Invert roll", "roll")
        refreshConfig()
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

    @androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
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
            val tracking=TrackingState(token)
            lastUiText=0
            MusicDiagnostics.event("head_tracking_state","started")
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
                    an.setAnalyzer(cameraWorker) { image -> analyze(image,d,tracking,sender) }
                    val camera=cp.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA,pv,an)
                    tracking.sensorRealtime=runCatching { Camera2CameraInfo.from(camera.cameraInfo)
                        .getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                        CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME }.getOrDefault(false)
                    state.text = "Look straight at the camera to center."
                    Log.i("GRC-HeadTracking","Started foreground camera; OSC target port=$p")
                } catch(e: Exception) { end("Camera start failed: ${e.message}") }
            },main)
        } catch(e: Exception) { end("Tracking start failed: ${e.message}") }
    }

    @androidx.camera.core.ExperimentalGetImage
    private fun analyze(image: ImageProxy, d: com.google.mlkit.vision.face.FaceDetector,
                        t: TrackingState, sender: Sender) {
        if (generation != t.token) { image.close(); return }
        val media = image.image
        if (media == null) { image.close(); return }
        val arrival=SystemClock.elapsedRealtimeNanos()
        val sensor=if(t.sensorRealtime && image.imageInfo.timestamp in 1..arrival) image.imageInfo.timestamp else -1L
        fun fail(message:String) { main.execute { if(generation==t.token) end(message) } }
        try {
            val input=InputImage.fromMediaImage(media,image.imageInfo.rotationDegrees)
            d.process(input).addOnCompleteListener(cameraWorker) { result ->
                try {
                    if(generation!=t.token) return@addOnCompleteListener
                    if(!result.isSuccessful) { fail("Face detector failed"); return@addOnCompleteListener }
                    val faces=result.result.orEmpty()
                    val nowNs=SystemClock.elapsedRealtimeNanos()
                    val now=nowNs/1000000
                    val face=if(t.lastFaceId!=null) faces.firstOrNull { it.trackingId==t.lastFaceId } else faces.singleOrNull()
                    if(face==null) {
                        t.last=null
                        if(now-t.lastSeen>1000) t.lastFaceId=null
                        publishUi(UiPose(t.token,null,null,"Face lost or multiple faces. Holding last angle.",now))
                        return@addOnCompleteListener
                    }
                    val a=HeadAngles(face.headEulerAngleY,face.headEulerAngleX,face.headEulerAngleZ)
                    if(!a.finite()) return@addOnCompleteListener
                    t.lastFaceId=face.trackingId; t.lastSeen=now
                    val center=centerRequest.get()
                    if(t.zero==null || center!=t.centerVersion) { t.zero=a; t.last=null; t.centerVersion=center }
                    val cfg=config.get()
                    val rel=HeadOsc.relative(a,t.zero!!)
                    val filtered=t.last?.let { HeadOsc.smooth(it,rel,1f-cfg.smoothing/100f) } ?: rel
                    t.last=filtered
                    val out=HeadOsc.invert(filtered,cfg.yaw,cfg.pitch,cfg.roll)
                    if(generation!=t.token) return@addOnCompleteListener
                    // Queue OSC before touching UI. Sender independently measures actual UDP send.
                    sender.send(out,sensor,arrival,nowNs)
                    t.frames++
                    val fps=t.frames*1000.0/(now-t.startedAt).coerceAtLeast(1)
                    val ms=(nowNs-arrival)/1000000
                    val send=sender.lastTiming.get()
                    val cameraMs=if(sensor>0) (arrival-sensor)/1000000 else -1
                    val timing="fps=%.1f cameraToAnalysisMs=%d analysisMs=%d lastOscWaitMs=%d lastSensorToOscMs=%d lastArrivalToOscMs=%d sent=%d".format(Locale.US,
                        fps,cameraMs,ms,send.queueMs,send.sensorMs,send.arrivalMs,sender.sent.get())
                    publishUi(UiPose(t.token,filtered,out,
                        String.format(Locale.US,"Tracking %.1f fps | analysis %d ms | camera→OSC %s | sent %d",fps,ms,
                        if(send.sensorMs>=0) "${send.sensorMs} ms" else "unavailable",sender.sent.get()),now))
                    if(now-t.lastLog>=1000) {
                        t.lastLog=now
                        MusicDiagnostics.event("head_tracking_timing",timing)
                        Log.i("GRC-HeadTracking",timing)
                    }
                } finally { image.close() }
            }
        } catch(e:Exception) {
            image.close()
            if(generation==t.token) fail("Camera analysis failed")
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
        pendingUi.set(null)
        MusicDiagnostics.event("head_tracking_state","stopped")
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
        data class Timing(val queueMs:Long=-1,val sensorMs:Long=-1,val arrivalMs:Long=-1)
        val lastTiming=AtomicReference(Timing())
        fun send(a: HeadAngles, sensor:Long=-1, arrival:Long=-1, ready:Long=SystemClock.elapsedRealtimeNanos()) {
            val bytes = HeadOsc.packet(a)
            executor.execute {
                try {
                    synchronized(this) {
                        if (closed) return@execute
                        val s = socket ?: DatagramSocket().also { socket = it }
                        s.send(DatagramPacket(bytes,bytes.size,address,port))
                        val done=SystemClock.elapsedRealtimeNanos()
                        lastTiming.set(Timing((done-ready)/1000000,if(sensor>0) (done-sensor)/1000000 else -1,
                            if(arrival>0) (done-arrival)/1000000 else -1))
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
