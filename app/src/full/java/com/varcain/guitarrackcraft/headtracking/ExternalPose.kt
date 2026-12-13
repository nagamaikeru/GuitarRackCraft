// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.headtracking

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** Wire formats documented by OpenTrack and nvsonic; no third-party implementation copied. */
internal object ExternalPose {
    enum class Format(val label:String,val port:Int) {
        OPENTRACK("OpenTrack UDP (CamHeadTracker / GimbalTrack)",4242),
        QUAT("OSC /bridge/quat (nvsonic WXYZ)",8888)
    }
    data class Quaternion(val w:Double,val x:Double,val y:Double,val z:Double) {
        fun inverse()=Quaternion(w,-x,-y,-z)
        operator fun times(b:Quaternion)=Quaternion(
            w*b.w-x*b.x-y*b.y-z*b.z,
            w*b.x+x*b.w+y*b.z-z*b.y,
            w*b.y-x*b.z+y*b.w+z*b.x,
            w*b.z+x*b.y-y*b.x+z*b.w)
        fun normalized():Quaternion? {
            if(!listOf(w,x,y,z).all { it.isFinite() }) return null
            val n=sqrt(w*w+x*x+y*y+z*z)
            if(!n.isFinite() || n<1e-12) return null
            return Quaternion(w/n,x/n,y/n,z/n)
        }
        // nvsonic swaps X/Y for its Euler basis. SPARTA AmbiBIN preset
        // then reverses pitch and the bridge's already reversed yaw.
        fun sparta():HeadAngles {
            val a=y; val b=x; val c=z
            val s=(2*(a*c+b*w)).coerceIn(-1.0,1.0)
            val pitch=asin(s)
            val yaw:Double
            val roll:Double
            if(abs(s)>0.999998) {
                yaw=-sign(s)*2*atan2(a,w)
                roll=0.0
            } else {
                yaw=atan2(2*(c*w-a*b),1-2*(c*c+b*b))
                roll=atan2(2*(a*w-c*b),1-2*(a*a+b*b))
            }
            fun deg(v:Double)=HeadOsc.difference(Math.toDegrees(v).toFloat(),0f)
            return HeadAngles(deg(yaw),deg(-pitch),deg(roll))
        }
    }
    data class Pose(val angles:HeadAngles,val quaternion:Quaternion?=null)
    fun decode(data:ByteArray,length:Int,format:Format):Pose? {
        if(length<0 || length>data.size) return null
        return when(format) {
            Format.OPENTRACK -> {
                if(length!=48) return null
                val b=ByteBuffer.wrap(data,0,length).order(ByteOrder.LITTLE_ENDIAN)
                val v=DoubleArray(6){b.double}
                if(v.any{!it.isFinite()} || v.drop(3).any{abs(it)>36000}) return null
                fun d(i:Int)=HeadOsc.difference(v[i].toFloat(),0f)
                Pose(HeadAngles(d(3),d(4),d(5)))
            }
            Format.QUAT -> readQuat(data,0,length,0)?.let{Pose(it.sparta(),it)}
        }
    }
    private val address="/bridge/quat".toByteArray(Charsets.US_ASCII)
    private val tags=",ffff".toByteArray(Charsets.US_ASCII)
    private val bundle="#bundle\u0000".toByteArray(Charsets.US_ASCII)
    private fun matches(b:ByteArray,o:Int,bytes:ByteArray)=bytes.indices.all { b[o+it]==bytes[it] }
    private fun readQuat(b:ByteArray,o:Int,n:Int,depth:Int):Quaternion? {
        if(depth>3 || n<8 || o<0 || n>b.size-o) return null
        if(matches(b,o,bundle)) {
            if(n<16) return null
            var i=o+16
            val end=o+n
            var last:Quaternion?=null
            while(i<end) {
                if(end-i<4) return null
                val len=ByteBuffer.wrap(b,i,4).order(ByteOrder.BIG_ENDIAN).int
                i+=4
                if(len<=0 || len%4!=0 || len>end-i) return null
                readQuat(b,i,len,depth+1)?.let{last=it}
                i+=len
            }
            return last
        }
        if(n!=40 || !matches(b,o,address) || !matches(b,o+16,tags)) return null
        if((o+12 until o+16).any{b[it]!=0.toByte()} || (o+21 until o+24).any{b[it]!=0.toByte()}) return null
        val buf=ByteBuffer.wrap(b,o+24,16).order(ByteOrder.BIG_ENDIAN)
        return Quaternion(buf.float.toDouble(),buf.float.toDouble(),buf.float.toDouble(),buf.float.toDouble()).normalized()
    }
    fun relative(p:Pose,center:Pose?):HeadAngles {
        if(center==null) return p.angles
        val a=p.quaternion; val b=center.quaternion
        if(a!=null && b!=null) return (b.inverse()*a).normalized()?.sparta() ?: HeadAngles.ZERO
        return HeadOsc.relative(p.angles,center.angles)
    }
}
