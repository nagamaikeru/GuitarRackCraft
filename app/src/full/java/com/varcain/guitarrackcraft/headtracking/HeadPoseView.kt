// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.headtracking

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Original procedural low-poly head; no external assets or rendering engine.
 * Displays queued OSC angles from behind, not a receiver acknowledgement.
 */
internal class HeadPoseView(context: Context) : View(context) {
    private data class V(val x: Float,val y: Float,val z: Float)
    private data class Face(val a: Int,val b: Int,val c: Int,val d: Int,val color: Int,
                            var depth: Float = 0f,var light: Float = 1f)
    private val vertices = ArrayList<V>()
    private val faces = ArrayList<Face>()
    private val visible = ArrayList<Face>()
    private val depthOrder = Comparator<Face> { a,b -> a.depth.compareTo(b.depth) }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val density = resources.displayMetrics.density
    private var displayed = HeadAngles.ZERO
    private var lastDrawNs = 0L
    private var output = HeadAngles.ZERO
    private var status = "Ready"
    private var testOnly = false
    private var hasPose = false
    private val transformed: FloatArray

    init {
        val skin = Color.rgb(171,199,211)
        val ear = Color.rgb(153,181,195)
        // 240 quads total vs the former two dense heads; rear silhouette,
        // ears and nape are intentionally asymmetric in depth.
        ellipsoid(0f,-0.72f,-0.12f,0.27f,0.42f,0.28f,8,4,ear)
        ellipsoid(0f,0.07f,-0.04f,0.59f,0.85f,0.65f,16,8,skin)
        ellipsoid(-0.60f,-0.04f,0.04f,0.12f,0.22f,0.15f,8,4,ear)
        ellipsoid(0.60f,-0.04f,0.04f,0.12f,0.22f,0.15f,8,4,ear)
        // Small nose becomes visible only at large turns.
        ellipsoid(0f,-0.05f,0.55f,0.11f,0.17f,0.19f,8,4,skin)
        transformed = FloatArray(vertices.size*3)
        contentDescription = "Head pose visualization. Ready."
    }

    private fun ellipsoid(cx:Float,cy:Float,cz:Float,rx:Float,ry:Float,rz:Float,
                          sides:Int,rings:Int,color:Int) {
        val start = vertices.size
        for (j in 0..rings) {
            val lat = -Math.PI/2 + Math.PI*j/rings
            for (i in 0 until sides) {
                val lon = 2*Math.PI*i/sides
                vertices.add(V(cx+rx*(cos(lat)*sin(lon)).toFloat(),
                    cy+ry*sin(lat).toFloat(),cz+rz*(cos(lat)*cos(lon)).toFloat()))
            }
        }
        for (j in 0 until rings) for (i in 0 until sides) {
            val next=(i+1)%sides
            faces.add(Face(start+j*sides+i,start+j*sides+next,
                start+(j+1)*sides+next,start+(j+1)*sides+i,color))
        }
    }

    fun reset() {
        displayed = HeadAngles.ZERO; output = HeadAngles.ZERO; lastDrawNs = 0L
        status = "Acquiring face"; hasPose = false; testOnly = false
        refresh()
    }
    fun update(filtered: HeadAngles, queued: HeadAngles) {
        output = queued
        status = "Tracking"; hasPose = true; testOnly = false
        refresh()
    }
    fun showTest(queued: HeadAngles) {
        displayed = queued; output = queued; lastDrawNs = 0L
        status = "OSC test"; hasPose = true; testOnly = true
        refresh()
    }
    fun hold(message: String) {
        status = if (hasPose) message else "No pose"
        refresh()
    }
    private fun refresh() {
        // Avoid per-frame accessibility announcements; the numeric TextView
        // next to this panel exposes the current OSC angles.
        // Only redraw; do not emit per-frame accessibility text changes.
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w=width.toFloat(); val h=height.toFloat()
        if (w<=0f || h<=0f) return
        paint.style=Paint.Style.FILL
        paint.color=Color.rgb(20,29,40)
        canvas.drawRoundRect(0f,0f,w,h,10*density,10*density,paint)
        // Short display-only exponential interpolation at display vsync.
        // OSC is already sent and never waits for the model.
        val now=SystemClock.elapsedRealtimeNanos()
        val dt=if(lastDrawNs==0L) 16.7 else ((now-lastDrawNs)/1e6).coerceIn(0.0,50.0)
        lastDrawNs=now
        val alpha=(1.0-exp(-dt/9.0)).toFloat()
        displayed=HeadOsc.smooth(displayed,output,alpha)
        val remaining=maxOf(abs(HeadOsc.difference(output.yaw,displayed.yaw)),
            abs(HeadOsc.difference(output.pitch,displayed.pitch)),abs(HeadOsc.difference(output.roll,displayed.roll)))
        if(remaining<0.15f) displayed=output else postInvalidateOnAnimation()
        drawModel(canvas,w*0.5f,h*0.53f,minOf(w*0.34f,h*0.35f),displayed)
        text(canvas,"OSC output · rear view",w*0.5f,17*density,12*density,Color.WHITE)
        text(canvas,angles(output),w*0.5f,h-8*density,11*density,Color.LTGRAY)
        val statusColor=if(status=="Tracking") Color.rgb(112,225,184) else Color.rgb(240,194,119)
        text(canvas,status,w/2,32*density,10*density,statusColor)
    }

    private fun angles(a:HeadAngles):String =
        "Y ${a.yaw.toInt()}°  P ${a.pitch.toInt()}°  R ${a.roll.toInt()}°"

    private fun text(c:Canvas,s:String,x:Float,y:Float,size:Float,color:Int) {
        paint.style=Paint.Style.FILL
        paint.color=color; paint.textSize=size; paint.textAlign=Paint.Align.CENTER
        c.drawText(s,x,y,paint)
    }

    private fun drawModel(canvas:Canvas,cx:Float,cy:Float,scale:Float,a:HeadAngles) {
        val r=HeadPoseRotation(a)
        for(i in vertices.indices) {
            val v=vertices[i]
            // Rear observer: rotate the whole world 180 degrees about Y.
            r.transform(v.x,v.y,v.z,transformed,i*3)
            transformed[i*3] = -transformed[i*3]
            transformed[i*3+2] = -transformed[i*3+2]
        }
        visible.clear()
        for(f in faces) {
            val i=f.a*3; val j=f.b*3; val k=f.c*3; val l=f.d*3
            val ux=transformed[j]-transformed[i]
            val uy=transformed[j+1]-transformed[i+1]
            val uz=transformed[j+2]-transformed[i+2]
            // Use the diagonal so the pole triangles remain non-degenerate.
            val vx=transformed[l]-transformed[j]
            val vy=transformed[l+1]-transformed[j+1]
            val vz=transformed[l+2]-transformed[j+2]
            val nx=uy*vz-uz*vy; val ny=uz*vx-ux*vz; val nz=ux*vy-uy*vx
            if(nz<=0.000001f) continue
            val len=sqrt(nx*nx+ny*ny+nz*nz)
            f.light=(0.65f+0.35f*((-0.30f*nx+0.40f*ny+0.86f*nz)/len).coerceIn(0f,1f))
            f.depth=(transformed[i+2]+transformed[j+2]+transformed[k+2]+transformed[l+2])*0.25f
            visible.add(f)
        }
        visible.sortWith(depthOrder)
        for(f in visible) {
            path.reset()
            val i=f.a*3; val j=f.b*3; val k=f.c*3; val l=f.d*3
            path.moveTo(cx+scale*transformed[i],cy-scale*transformed[i+1])
            path.lineTo(cx+scale*transformed[j],cy-scale*transformed[j+1])
            path.lineTo(cx+scale*transformed[k],cy-scale*transformed[k+1])
            path.lineTo(cx+scale*transformed[l],cy-scale*transformed[l+1])
            path.close()
            paint.style=Paint.Style.FILL_AND_STROKE
            paint.strokeWidth=0.6f
            paint.color=Color.rgb((Color.red(f.color)*f.light).toInt(),
                (Color.green(f.color)*f.light).toInt(),(Color.blue(f.color)*f.light).toInt())
            canvas.drawPath(path,paint)
        }
        paint.style=Paint.Style.FILL
    }
}
