// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.view.View
import android.widget.*
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import kotlin.math.*

class MusicSettingsActivity : Activity() {
    private val io=Executors.newSingleThreadExecutor()
    private val main=Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("music",0) }
    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    private lateinit var state: TextView
    private lateinit var apps: Spinner
    private var packages=listOf<String>()
    private var mode=0
    private var requestedPackage=""
    private var requestedShizuku=false
    private lateinit var enabled: CheckBox
    private lateinit var target: Spinner
    private lateinit var text: EditText
    private lateinit var output: EditText
    private lateinit var query: EditText
    private lateinit var graph: ResponseView
    private var ir=""
    private var archive: AutoEqArchive?=null
    private var measurement=""
    private var targetCsv=""
    private var pickKind=""
    private var tab=0
    private val resultListener=Shizuku.OnRequestPermissionResultListener { _,_-> updateState() }
    private val timer=object: Runnable {
        override fun run() { updateState(); main.postDelayed(this,1250) }
    }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved); title="Music Stereo"
        val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        val tabs=LinearLayout(this)
        listOf("Audio input","Headphone EQ","Stability").forEachIndexed { i,label ->
            tabs.addView(Button(this).apply { setText(label); setOnClickListener { show(i) } },
                LinearLayout.LayoutParams(0,-2,1f))
        }
        root.addView(tabs)
        val scroll=ScrollView(this); content=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL; val p=(16*resources.displayMetrics.density).toInt(); setPadding(p,0,p,p)
        }
        scroll.addView(content); root.addView(scroll); setContentView(root)
        requestedPackage=saved?.getString("requestedPackage").orEmpty()
        requestedShizuku=saved?.getBoolean("requestedShizuku") ?: false
        pickKind=saved?.getString("pickKind").orEmpty()
        show(saved?.getInt("tab") ?: 0)
        runCatching { Shizuku.addRequestPermissionResultListener(resultListener) }
        io.execute {
            val savedZip=prefs.getString("autoeq",null)
            if(savedZip!=null) runCatching { archive=AutoEqArchive(this,Uri.parse(savedZip)) }
        }
    }
    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putInt("tab",tab); out.putString("requestedPackage",requestedPackage)
        out.putBoolean("requestedShizuku",requestedShizuku); out.putString("pickKind",pickKind)
    }
    override fun onStart() { super.onStart(); main.post(timer) }
    override fun onStop() { main.removeCallbacks(timer); super.onStop() }
    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(resultListener) }
        io.execute { archive?.close() }; io.shutdown(); super.onDestroy()
    }
    private fun label(s: String)=TextView(this).also { it.text=s; content.addView(it) }
    private fun button(s: String,click: ()->Unit)=Button(this).also { it.text=s; content.addView(it); it.setOnClickListener { click() } }
    private fun edit(s: String,hint: String,lines: Int=1)=EditText(this).also {
        it.setText(s); it.hint=hint; it.minLines=lines; if(lines==1) it.isSingleLine=true
        content.addView(it)
    }
    private fun spinner(items: List<String>)=Spinner(this).also {
        it.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,items); content.addView(it)
    }
    private fun report(msg: String) { if(!isDestroyed) status.text=msg }
    private fun background(block: ()->Unit) { io.execute { try { block() } catch(e: Exception) { runOnUiThread { report(e.message ?: "Operation failed") } } } }
    private fun show(next: Int) {
        tab=next; content.removeAllViews()
        status=label(""); state=label("")
        when(tab) {
            0 -> inputPage()
            1 -> eqPage()
            else -> stabilityPage()
        }
        updateState()
    }

    private fun inputPage() {
        mode=prefs.getInt("inputMode",0)
        val types=listOf("Audio File","System Audio","System Audio (Shizuku · exclusive beta)","System Audio (Shizuku · legacy screen sharing)")
        val group=RadioGroup(this)
        types.forEachIndexed { i,name -> group.addView(RadioButton(this).apply { id=i+100; text=name }) }
        group.check(mode+100); content.addView(group)
        group.setOnCheckedChangeListener { _,id ->
            if(mode!=id-100) {
                MusicService.stop(this); WavPlayer.pauseNative()
                mode=id-100; prefs.edit().putInt("inputMode",mode).apply(); show(0)
            }
        }
        val speaker=CheckBox(this).apply {
            text="Allow built-in speaker when explicitly starting playback"
            isChecked=prefs.getBoolean("speaker",false)
            setOnCheckedChangeListener { _,v ->
                prefs.edit().putBoolean("speaker",v).apply()
                if(!v && MusicRoutes.find(this@MusicSettingsActivity,true)?.type==android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                    NativeEngine.getInstance().nativeMusicRoute(-1); MusicService.stop(this@MusicSettingsActivity)
                }
            }
        }
        content.addView(speaker)
        if(mode==0) { button("Open audio file") { pick("audio","audio/*") }; return }
        if(mode==2) label("Experimental exclusive routing, Android 12+. Select one app and start its permitted media playback. No screen sharing or mute confirmation. If the device cannot safely open the route, capture stops. Stop restores normal audio.")
        else label("Android captures permitted media from the selected app. Start source playback after starting capture. When prompted, check whether original audio becomes silent before confirming. Processed audio stays paused until confirmation.")
        // Favorites are UI-only: never change the selected package by row number after sorting.
        packages=emptyList()
        label("Source app · favorites (★) appear first")
        apps=spinner(emptyList())
        val appPicker=apps
        var availableApps=emptyList<SourceAppChoice>()
        var favorites=prefs.getStringSet("sourceAppFavorites",emptySet()).orEmpty().toSet()
        val favoriteButton=button("Add selected app to favorites") {}
        favoriteButton.isEnabled=false
        fun selectedPackage()=packages.getOrNull(appPicker.selectedItemPosition).orEmpty()
        fun refreshFavoriteButton() {
            val selected=selectedPackage()
            favoriteButton.isEnabled=selected.isNotBlank()
            favoriteButton.text=if(selected in favorites) "★ Remove selected app from favorites"
                else "☆ Add selected app to favorites"
        }
        fun refreshApps(preferred: String) {
            val ordered=orderSourceApps(availableApps,favorites)
            packages=ordered.map { it.packageName }
            appPicker.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,
                ordered.map { (if(it.packageName in favorites) "★ " else "")+it.label+" · "+it.packageName })
            val index=sourceAppSelectionIndex(ordered,preferred)
            if(index>=0) appPicker.setSelection(index)
            refreshFavoriteButton()
        }
        appPicker.onItemSelectedListener=object: AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?,view: View?,position: Int,id: Long) {
                refreshFavoriteButton()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) { refreshFavoriteButton() }
        }
        favoriteButton.setOnClickListener {
            val selected=selectedPackage()
            if(selected.isNotBlank()) {
                favorites=if(selected in favorites) favorites-selected else favorites+selected
                prefs.edit().putStringSet("sourceAppFavorites",favorites.toSet()).apply()
                refreshApps(selected)
            }
        }
        background {
            val list=packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),0)
                .filter { it.activityInfo.applicationInfo.uid!=android.os.Process.myUid() }
                .distinctBy { it.activityInfo.packageName }
                .map { SourceAppChoice(it.activityInfo.packageName,it.loadLabel(packageManager).toString()) }
            runOnUiThread {
                if(tab==0 && mode!=0 && !isDestroyed && apps===appPicker) {
                    availableApps=list
                    refreshApps(prefs.getString("package","").orEmpty())
                }
            }
        }
        label(if(mode==2) "Exclusive capture format (experimental high-resolution)" else "Preferred capture format")
        val choices=if(mode==2) CaptureFormats.exclusiveCandidates else CaptureFormats.candidates
        val formats=spinner(choices.mapIndexed { index,f ->
            if(mode!=2) f.label else if(index==CaptureFormats.exclusiveCompatibilityIndex)
                "${f.label} (verified compatibility)" else "${f.label} (experimental)"
        })
        formats.setSelection(if(mode==2) CaptureFormats.exclusiveIndex(
            prefs.getInt("exclusivePreferredFormat",CaptureFormats.exclusiveCompatibilityIndex)) else
            prefs.getInt("capturePreferredFormat",0).coerceIn(0,CaptureFormats.candidates.lastIndex))
        if(mode==2) label("Requested format is not proof of lossless capture. Android may resample or convert. If an experimental format fails, stop and select 48000 Hz PCM16 (verified compatibility). VST uses Float32.")
        if(mode>=2) button("Grant Shizuku access") {
            runCatching {
                check(Shizuku.pingBinder()) { "Start Shizuku with wireless debugging" }
                if(!LiveInput.shizukuReady()) Shizuku.requestPermission(71)
            }.onFailure { report(it.message ?: "Shizuku unavailable") }
        }
        button("Start internal audio") {
            if(Build.VERSION.SDK_INT<29) { report("Requires Android 10 or later"); return@button }
            requestedPackage=packages.getOrNull(apps.selectedItemPosition).orEmpty()
            if(requestedPackage.isBlank()) { report("Select an app"); return@button }
            requestedShizuku=mode>=2
            MusicDiagnostics.target(requestedPackage,requestedShizuku,mode==2)
            if(requestedShizuku && !LiveInput.shizukuReady()) { report("Shizuku ADB access is required for this mode"); return@button }
            val format=formats.selectedItemPosition.coerceAtLeast(0)
            val edit=prefs.edit().putString("package",requestedPackage)
            if(mode==2) edit.putInt("exclusivePreferredFormat",CaptureFormats.exclusiveIndex(format))
            else {
                edit.putInt("capturePreferredFormat",format)
                if(format!=prefs.getInt("capturePreferredFormat",0)) edit.remove("captureRetryFormat")
            }
            edit.apply()
            if(mode==2) {
                if(Build.VERSION.SDK_INT<31) { report("Exclusive loopback requires Android 12 or later"); return@button }
                val selected=requestedPackage
                AlertDialog.Builder(this).setTitle("Route selected app audio")
                    .setMessage("Process permitted media from this selected app through the rack. No screen sharing. Normal audio returns when stopped. This beta does not override a source app's capture restrictions.")
                    .setNegativeButton("Cancel",null)
                    .setPositiveButton("Start") { _,_-> MusicService.loopback(this,selected,CaptureFormats.exclusiveIndex(format)) }.show()
            } else if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO),31)
            else consent()
        }
        if(mode!=2) button("Confirm original is silent") {
            report(if(MusicService.confirmOriginalSilent()) "Confirmation received. Checking capture and session again." else "Start capture and wait for the original audio check first.")
        }
        button("Original still audible") {
            val reported=MusicService.reportOriginalAudible()
            report(if(!reported) "No active original audio check." else if(mode==2) "Exclusive route failed; restoring original audio." else "Checking suppression again. If original audio remains audible, tap again to stop capture and restore it.")
        }
        button("Stop capture and restore original audio") { MusicService.stop(this) }
    }

    private fun stabilityPage() {
        label("Changes apply the next time a file or capture session opens.")
        label("Head Tracking (experimental): reduce already-rendered audio, request low-latency AAudio. Try wired/USB headphones first. If sound cuts out, return to Balanced and reopen playback. No sample-rate conversion or VST block change.")
        for(live in listOf(false,true)) {
            label(if(live) "System Audio · live" else "Audio File")
            val modes=MusicControls.Mode.entries
            val active=MusicControls.buffer(this,live)
            val custom=MusicControls.custom(this,live)
            val choice=spinner(modes.map { it.label })
            choice.setSelection(active.mode.ordinal)
            label("Custom prefetch")
            val times=MusicControls.prefetchOptions(live)
            val prefetch=spinner(times.map { "$it ms" })
            prefetch.setSelection(times.indexOf(custom.millis).coerceAtLeast(0))
            label("Custom Android output buffer")
            val frames=spinner(MusicControls.sizeOptions.map { "$it frames" })
            frames.setSelection(MusicControls.sizeOptions.indexOf(custom.frames).coerceAtLeast(0))
            button(if(live) "Save live stability" else "Save file stability") {
                MusicControls.save(this,live,modes[choice.selectedItemPosition],
                    times[prefetch.selectedItemPosition],MusicControls.sizeOptions[frames.selectedItemPosition])
                val saved=MusicControls.buffer(this,live)
                report(if(saved.mode==MusicControls.Mode.HEAD_TRACKING) "${saved.mode.label} · hardware burst buffer · reopen playback" else "${saved.mode.label} · ${saved.millis} ms prefetch · ${saved.frames} output frames requested")
            }
        }
    }

    private fun eqPage() {
        val p=EqProfiles.load(this)
        label("Profile · "+(MusicRoutes.find(this)?.productName ?: "Default"))
        enabled=CheckBox(this).apply { text="Enable headphone correction"; isChecked=p.enabled }; content.addView(enabled)
        label("If Virtuoso or another VST already corrects this headphone, disable this EQ. A binaural HRTF diffuse-field equalization setting is separate.")
        label("Correction target"); target=spinner(EqProfiles.targets); target.setSelection(EqProfiles.targets.indexOf(p.target).coerceAtLeast(0))
        label("PEQ · Equalizer APO syntax (Channel: L, R or ALL)")
        text=edit(p.text,"Filter 1: ON PK Fc 1000 Hz Gain 0 dB Q 1.0",5)
        text.typeface=Typeface.MONOSPACE; text.textSize=13f; ir=p.ir
        button("Add PEQ band") {
            val count=text.text.lineSequence().count { it.trimStart().startsWith("Filter",true) }
            if(count<64) text.append("\nFilter ${count+1}: ON PK Fc 1000 Hz Gain 0 dB Q 1.0")
        }
        output=edit(p.gain.toString(),"Headphone EQ trim (dB)"); label("Headphone EQ trim in dB")
        button("Import Equalizer APO / AutoEq TXT") { pick("apo","*/*") }
        button("Select FIR WAV") { pick("fir","audio/*") }
        button("Remove FIR") { ir=""; report("FIR cleared") }
        label("AutoEq database")
        button("Open AutoEq repository ZIP") { pick("db","*/*") }
        query=edit("","Manufacturer or headphone model")
        button("Search headphones") {
            val q=query.text.toString()
            background {
                val db=requireNotNull(archive) { "Open the AutoEq ZIP first" }
                val entries=db.search(q); require(entries.isNotEmpty()) { "No matching models" }
                runOnUiThread {
                    if(isDestroyed || tab!=1) return@runOnUiThread
                    choose("Measurement and preset",entries.map { it.substringAfter("/results/").substringBeforeLast('/') }) { i->
                        val group=target.selectedItem.toString()
                        background {
                            measurement=db.measurement(entries[i]); val apo=db.read(entries[i])
                            if(group=="Harman" || group=="Diffuse Field") {
                                val curves=db.targets(group)
                                runOnUiThread { choose("Target for this measurement rig",curves.map { it.substringAfterLast('/') }) { j->
                                    background { targetCsv=db.read(curves[j]); fit() }
                                } }
                            } else if(group=="Custom target") runOnUiThread { pick("target","*/*") }
                            else runOnUiThread { text.setText(apo); target.setSelection(4); ir=""; report("Imported AutoEq PEQ") }
                        }
                    }
                }
            }
        }
        button("Fit a custom target CSV") {
            if(measurement.isEmpty()) report("Choose a measured headphone from the AutoEq database")
            else pick("target","*/*")
        }
        graph=ResponseView(this); content.addView(graph,LinearLayout.LayoutParams(-1,(190*resources.displayMetrics.density).toInt()))
        fun current()=CorrectionProfile(target.selectedItem.toString(),enabled.isChecked,text.text.toString(),ir,output.text.toString().toDouble())
        button("Apply and save for this headphone") {
            runCatching { current() }.onFailure { report("Enter a numeric output gain") }.onSuccess { cfg ->
                val device=MusicRoutes.find(this); val rate=AudioEngine.getSampleRate().toInt().coerceAtLeast(8000)
                background {
                    val (apo,impulse)=EqProfiles.apply(this,cfg,rate)
                    prefs.edit().putString(EqProfiles.key(this,device),cfg.json()).apply()
                    val points=response(apo,impulse,cfg.gain,rate)
                    runOnUiThread { graph.series=points; graph.invalidate(); report("Saved · $rate Hz") }
                }
            }
        }
        button("Save named preset") {
            val n=EditText(this)
            AlertDialog.Builder(this).setTitle("Preset name").setView(n).setPositiveButton("Save") { _,_->
                runCatching { val name=n.text.toString().trim(); require(name.isNotEmpty()); val cfg=current(); Apo.parse(cfg.text)
                    prefs.edit().putString("preset/"+name,cfg.json()).apply(); report("Saved $name") }.onFailure { report(it.message ?: "Invalid preset") }
            }.setNegativeButton("Cancel",null).show()
        }
        button("Load named preset") {
            val names=prefs.all.keys.filter { it.startsWith("preset/") }.sorted()
            choose("Preset",names.map { it.removePrefix("preset/") }) { i->
                val cfg=CorrectionProfile.from(prefs.getString(names[i],null))
                text.setText(cfg.text); enabled.isChecked=cfg.enabled; ir=cfg.ir; output.setText(cfg.gain.toString())
                target.setSelection(EqProfiles.targets.indexOf(cfg.target).coerceAtLeast(0)); report("Press Apply to use this preset")
            }
        }
        val rate=AudioEngine.getSampleRate().toInt().coerceAtLeast(8000)
        background {
            val on=p.enabled && p.target!="None"
            val points=response(if(on) Apo.parse(p.text) else Apo(0.0,emptyList()), EqProfiles.impulse(this,if(on)p.ir else ""),p.gain,rate)
            runOnUiThread { if(tab==1) { graph.series=points; graph.invalidate() } }
        }
    }
    private fun fit() {
        val result=TargetFit.fit(measurement,targetCsv,AudioEngine.getSampleRate().toInt().coerceAtLeast(8000))
        runOnUiThread { text.setText(result); ir=""; report("Fitted to the selected curve · 1 kHz reference, maximum target boost 8 dB") }
    }
    private fun choose(title: String,items: List<String>,select: (Int)->Unit) {
        if(isDestroyed || isFinishing) return
        if(items.isEmpty()) { report("No entries"); return }
        AlertDialog.Builder(this).setTitle(title).setItems(items.toTypedArray()) { _,i->select(i) }.show()
    }
    private fun pick(kind: String,mime: String) {
        pickKind=kind
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime),41)
    }
    private fun consent() { startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(),42) }
    override fun onRequestPermissionsResult(code: Int,perms: Array<out String>,results: IntArray) {
        super.onRequestPermissionsResult(code,perms,results)
        if(code==31 && results.firstOrNull()==PackageManager.PERMISSION_GRANTED) consent()
        else report("Audio capture permission required")
    }
    override fun onActivityResult(code: Int,result: Int,data: Intent?) {
        super.onActivityResult(code,result,data)
        if(result!=RESULT_OK || data==null) {
            if(code==42) MusicDiagnostics.projection("consent cancelled")
            return
        }
        if(code==42) { MusicService.capture(this,requestedPackage,requestedShizuku,data); return }
        val uri=data.data ?: return
        runCatching { contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        when(pickKind) {
            "audio" -> { WavPlayer.load(this,uri.toString(),uri.lastPathSegment?.substringAfterLast('/') ?: "Audio file"); finish() }
            "fir" -> { ir=uri.toString(); report("FIR selected · apply to validate rate") }
            "db" -> background {
                val next=AutoEqArchive(this,uri); archive?.close(); archive=next
                prefs.edit().putString("autoeq",uri.toString()).apply(); runOnUiThread { report("AutoEq database ready") }
            }
            "apo","target" -> {
                val kind=pickKind
                if(kind=="target") target.setSelection(3)
                background {
                    val str=requireNotNull(contentResolver.openInputStream(uri)).bufferedReader().use { reader ->
                        val buf=CharArray(8192); val s=StringBuilder()
                        while(true) { val n=reader.read(buf); if(n<0) break; require(s.length+n<2_000_000); s.append(buf,0,n) }; s.toString() }
                    if(kind=="apo") { Apo.parse(str); runOnUiThread { text.setText(str); target.setSelection(4); ir="" } }
                    else { targetCsv=str; fit() }
                }
            }
        }
    }
    private fun updateState() {
        if(!::state.isInitialized) return
        state.text=if(tab==0 && mode>=2) {
            val auth=if(LiveInput.shizukuReady()) "Shizuku · ADB authorized" else "Shizuku · unavailable or permission required"
            listOf(auth,MusicService.status).filter { it.isNotBlank() }.joinToString("\n")
        } else MusicService.status
    }
    private fun response(apo: Apo,ir: EqProfiles.Impulse,gain: Double,rate: Int): Array<FloatArray> {
        return Array(2){ ch -> FloatArray(112) { i->
            val f=20*exp(i/111.0*ln(minOf(20000.0,rate*.49)/20))
            var db=gain+apo.pre+apo.bands.filter { it.mask and (1 shl ch)!=0 }.sumOf { it.response(f,rate) }
            val taps=if(ch==0)ir.left else ir.right
            if(taps.isNotEmpty()) {
                val w=2*PI*f/ir.rate; var re=0.0; var im=0.0
                taps.forEachIndexed { j,v->re+=v*cos(w*j); im-=v*sin(w*j) }
                db+=10*log10(maxOf(1e-12,re*re+im*im))
            }
            db.toFloat()
        } }
    }
    private class ResponseView(c: Context): View(c) {
        var series=arrayOf<FloatArray>()
        val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            val left=62f; val right=width-12f; val top=20f; val bottom=height-32f
            fun y(db: Float)=top+(24-db.coerceIn(-24f,24f))/48*(bottom-top)
            paint.textSize=22f; paint.strokeWidth=1f
            for(db in listOf(-24,0,24)) {
                paint.color=Color.GRAY; canvas.drawLine(left,y(db.toFloat()),right,y(db.toFloat()),paint)
                canvas.drawText("$db",5f,y(db.toFloat())+5,paint)
            }
            canvas.drawText("20 Hz",left,height-4f,paint); canvas.drawText("L / R  ·  dB",right-138f,height-4f,paint)
            series.forEachIndexed { ch,points ->
                paint.color=if(ch==0) Color.rgb(42,157,164) else Color.rgb(231,140,46); paint.strokeWidth=3f
                for(i in 1 until points.size) canvas.drawLine(left+(right-left)*(i-1)/(points.size-1),y(points[i-1]),
                    left+(right-left)*i/(points.size-1),y(points[i]),paint)
            }
        }
    }
}
