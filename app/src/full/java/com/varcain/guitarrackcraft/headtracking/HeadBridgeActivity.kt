// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.headtracking

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import java.util.Locale

/** UI is optional: only the service owns network I/O. */
class HeadBridgeActivity:ComponentActivity() {
    private val main=Handler(Looper.getMainLooper())
    private val prefs by lazy {getSharedPreferences("external_head_bridge",MODE_PRIVATE)}
    private lateinit var format:Spinner
    private lateinit var input:EditText
    private lateinit var output:EditText
    private lateinit var yaw:CheckBox
    private lateinit var pitch:CheckBox
    private lateinit var roll:CheckBox
    private lateinit var state:TextView
    private lateinit var rates:TextView
    private lateinit var start:Button
    private lateinit var stop:Button
    private lateinit var center:Button
    private lateinit var pose:HeadPoseView
    private var lastSent=-1L
    private var lastText=""
    private var previousFormat=0
    private var initializing=true
    private val tick=object:Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this,100)
        }
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        title="External head tracking / OSC bridge"
        val root=LinearLayout(this).apply{
            orientation=LinearLayout.VERTICAL
            val p=(16*resources.displayMetrics.density).toInt()
            setPadding(p,p,p,p)
        }
        fun label(s:String)=TextView(this).apply{text=s;root.addView(this)}
        fun field(v:Int)=EditText(this).apply{
            inputType=InputType.TYPE_CLASS_NUMBER;setSingleLine(true);setText(v.toString());root.addView(this)
        }
        fun check(s:String,k:String)=CheckBox(this).apply{
            text=s;isChecked=prefs.getBoolean(k,false);root.addView(this)
        }
        fun button(s:String,action:()->Unit)=Button(this).apply{
            text=s;setOnClickListener{action()};root.addView(this)
        }
        label("External tracker → local UDP → SPARTA /ypr. Start music and enable SPARTA rotation first. Start bridge here, then switch to your tracker app. Bridge keeps running without this screen. No camera is used by the bridge.")
        label("Input protocol")
        val formats=ExternalPose.Format.entries
        previousFormat=prefs.getInt("format",0).coerceIn(0,formats.lastIndex)
        format=Spinner(this).apply{
            adapter=ArrayAdapter(this@HeadBridgeActivity,android.R.layout.simple_spinner_dropdown_item,formats.map{it.label})
            setSelection(previousFormat);root.addView(this)
        }
        label("Tracker destination IP: 127.0.0.1")
        label("Input UDP port")
        input=field(prefs.getInt("input",formats[previousFormat].port))
        label("SPARTA output: 127.0.0.1 /ypr (degrees)")
        label("SPARTA OSC port")
        output=field(prefs.getInt("output",9000))
        format.onItemSelectedListener=object:AdapterView.OnItemSelectedListener{
            override fun onNothingSelected(parent:AdapterView<*>?) {}
            override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long) {
                if(!initializing && position!=previousFormat) input.setText(formats[position].port.toString())
                previousFormat=position;initializing=false
            }
        }
        label("Additional axis inversion (if needed). No added smoothing.")
        yaw=check("Invert yaw","yaw");pitch=check("Invert pitch","pitch");roll=check("Invert roll","roll")
        state=label("Stopped")
        rates=label("")
        start=button("Start bridge"){
            try {
                val a=input.text.toString().toInt()
                val b=output.text.toString().toInt()
                require(a in 1024..65535 && b in 1024..65535 && a!=b){"Use different ports between 1024 and 65535"}
                val index=format.selectedItemPosition
                val s=HeadBridgeService.Settings(formats[index],a,b,yaw.isChecked,pitch.isChecked,roll.isChecked)
                prefs.edit().putInt("format",index).putInt("input",a).putInt("output",b)
                    .putBoolean("yaw",s.yaw).putBoolean("pitch",s.pitch).putBoolean("roll",s.roll).apply()
                HeadBridgeService.start(this,s)
                state.text="Starting bridge..."
                start.isEnabled=false
                lastSent=-1;pose.reset()
            } catch(e:Exception){Toast.makeText(this,e.message?:"Invalid settings",Toast.LENGTH_LONG).show()}
        }
        stop=button("Stop bridge"){HeadBridgeService.stop(this)}
        center=button("Recenter on next packet"){HeadBridgeService.recenter()}
        pose=HeadPoseView(this)
        root.addView(pose,LinearLayout.LayoutParams(-1,(180*resources.displayMetrics.density).toInt()))
        label("Rear view shows locally sent OSC angles, not acknowledgement from SPARTA. Conversion timing does not include tracker/camera/audio latency.")
        button("Back to rack"){finish()}
        setContentView(ScrollView(this).apply{addView(root)})
    }
    private fun refresh() {
        val s=HeadBridgeService.status
        val busy=HeadBridgeService.running()
        start.isEnabled=!busy;stop.isEnabled=busy;center.isEnabled=busy
        listOf<View>(format,input,output,yaw,pitch,roll).forEach{it.isEnabled=!busy}
        val age=if(s.lastMs>0) SystemClock.elapsedRealtime()-s.lastMs else -1
        val text=if(s.running && age>500) "No new packets - holding" else s.text
        state.text=text
        rates.text=String.format(Locale.US,"%.1f Hz | RX %d | TX %d | Invalid %d\nBridge %d µs | Last packet %d ms",
            s.hz,s.received,s.sent,s.invalid,s.convertUs,age)
        val a=s.angles
        if(s.sent!=lastSent && a!=null) {pose.update(a,a);lastSent=s.sent}
        if(text!=lastText && (!s.running || age>500)) pose.hold(text)
        lastText=text
    }
    override fun onStart(){super.onStart();main.post(tick)}
    override fun onStop(){main.removeCallbacks(tick);super.onStop()}
}
