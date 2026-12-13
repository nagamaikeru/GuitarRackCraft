// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.headtracking

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Original procedural low-poly head; no external assets or rendering engine.
 * Displays pre-invert and queued OSC angles, not a receiver acknowledgement.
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
    private var before = HeadAngles.ZERO
    private var output = HeadAngles.ZERO
    private var status = "Ready"
    private var testOnly = false
    private var hasPose = false
    private val transformed: FloatArray

    init {
        val skin = Color.rgb(171,199,211)
        val ear = Color.rgb(153,181,195)
        ellipsoid(0f,-0.72f,-0.12f,0.28f,0.43f,0.29f,10,6,ear)
        ellipsoid(0f,-0.17f,0.06f,0.57f,0.64f,0.53f,16,10,skin)
        ellipsoid(0f,0.18f,-0.08f,0.62f,0.76f,0.56f,16,10,skin)
        ellipsoid(-0.61f,-0.03f,-0.02f,0.13f,0.23f,0.16f,8,6,ear)
        ellipsoid(0.61f,-0.03f,-0.02f,0.13f,0.23f,0.16f,8,6,ear)
        // Nose and eye sockets point along +Z and make rotation obvious.
        ellipsoid(0f,-0.04f,0.55f,0.12f,0.18f,0.22f,8,6,skin)
        for (side in intArrayOf(-1,1)) {
            val x = side*0.24f
            ellipsoid(x,0.17f,0.455f,0.17f,0.082f,0.045f,10,6,Color.rgb(54,76,92))
            ellipsoid(x,0.17f,0.49f,0.112f,0.048f,0.025f,8,6,Color.rgb(235,242,246))
            ellipsoid(x,0.17f,0.513f,0.042f,0.043f,0.017f,8,6,Color.rgb(28,51,69))
        }
        ellipsoid(0f,-0.34f,0.565f,0.16f,0.037f,0.029f,10,6,Color.rgb(88,107,125))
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
        before = HeadAngles.ZERO; output = HeadAngles.ZERO
        status = "Acquiring face"; hasPose = false; testOnly = false
        refresh()
    }
    fun update(filtered: HeadAngles, queued: HeadAngles) {
        before = filtered; output = queued
        status = "Tracking"; hasPose = true; testOnly = false
        refresh()
    }
    fun showTest(queued: HeadAngles) {
        before = HeadAngles.ZERO; output = queued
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
        contentDescription = "Head pose. Filtered camera and queued OSC output. " + status
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w=width.toFloat(); val h=height.toFloat()
        if (w<=0f || h<=0f) return
        paint.style=Paint.Style.FILL
        paint.color=Color.rgb(20,29,40)
        canvas.drawRoundRect(0f,0f,w,h,10*density,10*density,paint)
        paint.color=Color.rgb(62,81,98)
        canvas.drawRect(w/2-0.5f,8*density,w/2+0.5f,h-8*density,paint)
        val scale=minOf(w*0.22f,h*0.30f)
        val cy=h*0.52f
        if (!testOnly) drawModel(canvas,w*0.25f,cy,scale,before)
        drawModel(canvas,w*0.75f,cy,scale,output)
        text(canvas,"Camera (filtered)",w*0.25f,17*density,12*density,Color.WHITE)
        text(canvas,"OSC output",w*0.75f,17*density,12*density,Color.WHITE)
        text(canvas,if(testOnly) "No camera pose" else angles(before),w*0.25f,h-8*density,10*density,Color.LTGRAY)
        text(canvas,angles(output),w*0.75f,h-8*density,10*density,Color.LTGRAY)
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
            r.transform(v.x,v.y,v.z,transformed,i*3)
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
