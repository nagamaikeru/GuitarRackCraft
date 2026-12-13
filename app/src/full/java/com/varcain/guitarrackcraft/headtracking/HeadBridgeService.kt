// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.headtracking

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import com.varcain.guitarrackcraft.engine.MusicDiagnostics
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong

/** Explicitly started, non-exported foreground bridge. No camera, audio focus,
 * network discovery, persistent packet queue, or remote network access. */
class HeadBridgeService: Service() {
    internal data class Settings(val format:ExternalPose.Format,val input:Int,val output:Int,
        val yaw:Boolean,val pitch:Boolean,val roll:Boolean)
    internal data class Status(val running:Boolean=false,val text:String="Stopped",
        val received:Long=0,val sent:Long=0,val invalid:Long=0,val hz:Double=0.0,
        val lastMs:Long=0,val convertUs:Long=-1,val angles:HeadAngles?=null)
    private var worker:Thread?=null
    @Volatile private var socket:DatagramSocket?=null
    @Volatile private var outputSocket:DatagramSocket?=null
    @Volatile private var active=false
    private val recenter=AtomicLong()
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onCreate() {
        super.onCreate()
        instance=this
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("head_bridge","Head tracking bridge",NotificationManager.IMPORTANCE_LOW))
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(intent?.action=="stop") { stopSelf(); return START_NOT_STICKY }
        if(active) return START_NOT_STICKY
        try {
            startForeground(709,notification())
            val fmt=ExternalPose.Format.entries.getOrElse(intent?.getIntExtra("format",0)?:0){ExternalPose.Format.OPENTRACK}
            val cfg=Settings(fmt,intent?.getIntExtra("input",fmt.port)?:fmt.port,
                intent?.getIntExtra("output",9000)?:9000,intent?.getBooleanExtra("yaw",false)?:false,
                intent?.getBooleanExtra("pitch",false)?:false,intent?.getBooleanExtra("roll",false)?:false)
            require(cfg.input in 1024..65535 && cfg.output in 1024..65535 && cfg.input!=cfg.output)
            active=true
            status=Status(true,"Opening loopback receiver")
            worker=Thread({relay(cfg)},"GRC external head bridge").also{it.start()}
        } catch(e:Exception) {
            status=Status(text="Cannot start bridge: "+e.javaClass.simpleName)
            stopSelf()
        }
        return START_NOT_STICKY
    }
    private fun notification():Notification {
        val flags=PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open=PendingIntent.getActivity(this,709,Intent(this,HeadBridgeActivity::class.java),flags)
        val stop=PendingIntent.getService(this,710,Intent(this,HeadBridgeService::class.java).setAction("stop"),flags)
        return Notification.Builder(this,"head_bridge").setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("GuitarRackCraft head tracking bridge")
            .setContentText("Listening for local tracker • OSC /ypr").setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel,"Stop bridge",stop).build()
    }
    private fun relay(c:Settings) {
        var current=Status(true,"Waiting for tracker")
        try {
            val loop=InetAddress.getByAddress(byteArrayOf(127,0,0,1))
            val input=DatagramSocket(null)
            socket=input
            if(!active) return
            input.receiveBufferSize=4096
            input.soTimeout=250
            input.bind(InetSocketAddress(loop,c.input))
            val out=DatagramSocket()
            outputSocket=out
            if(!active) return
            val bytes=ByteArray(2049)
            val packet=DatagramPacket(bytes,bytes.size)
            var center:ExternalPose.Pose?=null
            var centerVersion=recenter.get()
            var lastReport=SystemClock.elapsedRealtime()
            var lastCount=0L
            status=current
            MusicDiagnostics.event("external_head_bridge","started format="+c.format.name)
            while(active) {
                try {
                    packet.length=bytes.size
                    input.receive(packet)
                    val t=SystemClock.elapsedRealtimeNanos()
                    val pose=if(packet.length<=2048) ExternalPose.decode(bytes,packet.length,c.format) else null
                    if(pose==null) current=current.copy(invalid=current.invalid+1)
                    else {
                        val version=recenter.get()
                        if(version!=centerVersion){center=pose;centerVersion=version}
                        val angles=HeadOsc.invert(ExternalPose.relative(pose,center),c.yaw,c.pitch,c.roll)
                        val msg=HeadOsc.packet(angles)
                        if(!active) break
                        out.send(DatagramPacket(msg,msg.size,loop,c.output))
                        current=current.copy(received=current.received+1,sent=current.sent+1,
                            lastMs=SystemClock.elapsedRealtime(),convertUs=(SystemClock.elapsedRealtimeNanos()-t)/1000,
                            angles=angles,text="Forwarding")
                    }
                } catch(e:SocketTimeoutException) {
                    // Hold last orientation. Do not keep transmitting a stale pose.
                    current=current.copy(text=if(current.sent==0L) "Waiting for tracker" else "No new packets - holding")
                }
                val now=SystemClock.elapsedRealtime()
                if(now-lastReport>=1000) {
                    current=current.copy(hz=(current.received-lastCount)*1000.0/(now-lastReport))
                    lastReport=now; lastCount=current.received
                    MusicDiagnostics.event("external_head_bridge_timing",
                        "hz=${current.hz} sent=${current.sent} invalid=${current.invalid} convertUs=${current.convertUs}")
                }
                status=current
            }
        } catch(e:Exception) {
            if(active) status=current.copy(running=false,text="Bridge error: "+e.javaClass.simpleName+
                " (check input port)")
        } finally {
            socket?.close(); outputSocket?.close()
            if(active) { active=false; stopSelf() }
        }
    }
    override fun onDestroy() {
        active=false
        socket?.close(); outputSocket?.close()
        if(status.running) status=status.copy(running=false,text="Stopped")
        instance=null
        MusicDiagnostics.event("external_head_bridge","stopped")
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    companion object {
        @Volatile internal var status=Status()
            private set
        @Volatile private var instance:HeadBridgeService?=null
        internal fun running()=instance!=null
        internal fun start(c:Context,s:Settings) {
            c.startForegroundService(Intent(c,HeadBridgeService::class.java)
                .putExtra("format",s.format.ordinal).putExtra("input",s.input).putExtra("output",s.output)
                .putExtra("yaw",s.yaw).putExtra("pitch",s.pitch).putExtra("roll",s.roll))
        }
        internal fun stop(c:Context){c.stopService(Intent(c,HeadBridgeService::class.java))}
        internal fun recenter(){instance?.recenter?.incrementAndGet()}
    }
}
