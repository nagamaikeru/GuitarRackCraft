// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.content.Context
import android.media.AudioDeviceInfo
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.*

internal data class Band(val kind: Int,val mask: Int,val hz: Double,val gain: Double,val q: Double) {
    fun response(f: Double,rate: Int): Double {
        val a=10.0.pow(gain/40); val w=2*PI*hz/rate
        val c=cos(w); val alpha=sin(w)/(2*q); val beta=2*sqrt(a)*alpha
        val coeff=when(kind) {
            0 -> doubleArrayOf(1+alpha*a,-2*c,1-alpha*a,1+alpha/a,-2*c,1-alpha/a)
            1 -> doubleArrayOf(a*((a+1)-(a-1)*c+beta),2*a*((a-1)-(a+1)*c),a*((a+1)-(a-1)*c-beta),
                (a+1)+(a-1)*c+beta,-2*((a-1)+(a+1)*c),(a+1)+(a-1)*c-beta)
            else -> doubleArrayOf(a*((a+1)+(a-1)*c+beta),-2*a*((a-1)+(a+1)*c),a*((a+1)+(a-1)*c-beta),
                (a+1)-(a-1)*c+beta,2*((a-1)-(a+1)*c),(a+1)-(a-1)*c-beta)
        }
        val t=2*PI*f/rate
        fun power(i: Int)=(coeff[i]+coeff[i+1]*cos(t)+coeff[i+2]*cos(2*t)).pow(2)+
                (coeff[i+1]*sin(t)+coeff[i+2]*sin(2*t)).pow(2)
        return 10*log10(power(0)/power(3))
    }
}

internal data class Apo(val pre: Double,val bands: List<Band>) {
    companion object {
        private const val NUM="[-+]?(?:[0-9]+(?:[.][0-9]*)?|[.][0-9]+)"
        private val filter=Regex("""Filter\s+\d+\s*:\s*(ON|OFF)\s+(PK|PEQ|LSC?|HSC?)\s+Fc\s+($NUM)\s+Hz\s+Gain\s+($NUM)\s+dB(?:\s+Q\s+($NUM))?""",RegexOption.IGNORE_CASE)
        private val preamp=Regex("""Preamp\s*:\s*($NUM)\s*dB""",RegexOption.IGNORE_CASE)
        fun parse(text: String): Apo {
            var gain=0.0; var mask=3
            val bands=mutableListOf<Band>()
            for((i,raw) in text.lineSequence().withIndex()) {
                val l=raw.substringBefore('#').trim().removePrefix("\uFEFF")
                if(l.isEmpty()) continue
                if(l.startsWith("Channel:",true)) {
                    mask=when(l.substringAfter(':').trim().uppercase(Locale.ROOT)) {
                        "L","LEFT" -> 1; "R","RIGHT" -> 2; "ALL","L R","R L" -> 3
                        else -> error("Unsupported channel at line ${i+1}")
                    }
                    continue
                }
                preamp.matchEntire(l)?.let {
                    require(mask==3) { "Per-channel preamp is unsupported" }; gain=it.groupValues[1].toDouble()
                } ?: run {
                    val m=filter.matchEntire(l)?.groupValues ?: error("Unsupported APO command at line ${i+1}")
                    if(m[1].equals("ON",true)) {
                        val kind=when(m[2].uppercase(Locale.ROOT).first()) { 'L'->1; 'H'->2; else->0 }
                        bands+=Band(kind,mask,m[3].toDouble(),m[4].toDouble(),m[5].ifEmpty { "0.70710678" }.toDouble())
                    }
                }
            }
            require(bands.size<=64 && abs(gain)<=60)
            return Apo(gain,bands)
        }
    }
}

internal data class CorrectionProfile(val target: String="None",val enabled: Boolean=false,
    val text: String="Preamp: 0 dB", val ir: String="",val gain: Double=0.0) {
    fun json()=JSONObject().put("target",target).put("enabled",enabled).put("apo",text)
        .put("ir",ir).put("gain",gain).toString()
    companion object {
        fun from(json: String?): CorrectionProfile {
            if(json==null) return CorrectionProfile()
            val o=JSONObject(json)
            return CorrectionProfile(o.getString("target"),o.getBoolean("enabled"),o.getString("apo"),
                o.optString("ir"),o.optDouble("gain",0.0))
        }
    }
}

internal object EqProfiles {
    val targets=listOf("None","Harman","Diffuse Field","Custom target","User filters")
    fun key(ctx: Context,d: AudioDeviceInfo?=MusicRoutes.find(ctx))="eq/"+(d?.let(MusicRoutes::key) ?: "default")
    fun load(ctx: Context,d: AudioDeviceInfo?=MusicRoutes.find(ctx))=
        CorrectionProfile.from(ctx.getSharedPreferences("music",0).getString(key(ctx,d),null))
    data class Impulse(val rate: Int,val left: FloatArray,val right: FloatArray)
    fun impulse(ctx: Context,path: String): Impulse {
        if(path.isEmpty()) return Impulse(0,FloatArray(0),FloatArray(0))
        return requireNotNull(ctx.contentResolver.openInputStream(Uri.parse(path))).buffered().use {
            val h=WaveHeader.read(it); require(h.frames in 1..65536) { "FIR must have 1–65536 taps" }
            val n=h.frames.toInt(); val raw=ByteArray(n*h.format.stride); it.readFully(raw)
            val both=ByteBuffer.allocate(n*8).order(ByteOrder.nativeOrder()); h.format.stereo(ByteBuffer.wrap(raw),both,n)
            Impulse(h.format.rate,FloatArray(n){ i->both.getFloat(i*8) },FloatArray(n){ i->both.getFloat(i*8+4) })
        }
    }
    fun apply(ctx: Context,profile: CorrectionProfile,rate: Int): Pair<Apo,Impulse> {
        val on=profile.enabled && profile.target!="None"
        val apo=if(on) Apo.parse(profile.text) else Apo(0.0,emptyList())
        val ir=impulse(ctx,if(on) profile.ir else "")
        require(ir.rate==0 || ir.rate==rate) { "FIR is ${ir.rate} Hz, source is $rate Hz" }
        val values=apo.bands.flatMap { listOf(it.kind.toDouble(),it.mask.toDouble(),it.hz,it.gain,it.q) }.toDoubleArray()
        check(NativeEngine.getInstance().nativeMusicEq(on,apo.pre,profile.gain,values,ir.rate,ir.left,ir.right,rate)) {
            "Invalid EQ band, gain or frequency for $rate Hz" }
        return apo to ir
    }
}

internal class AutoEqArchive(ctx: Context,uri: Uri): Closeable {
    private val fd: ParcelFileDescriptor=requireNotNull(ctx.contentResolver.openFileDescriptor(uri,"r"))
    private val zip=try { ZipFile("/proc/self/fd/${fd.fd}") } catch(e: Exception) { fd.close(); throw e }
    private val files=zip.entries().asSequence().map { it.name }.toList()
    private val profiles=files.filter { "/results/" in it && it.endsWith(" ParametricEQ.txt") }
    fun search(q: String)=profiles.asSequence().filter { it.substringAfter("/results/").contains(q.trim(),true) }.take(50).toList()
    fun targets(group: String)=files.filter { "/targets/" in it && it.endsWith(".csv") &&
        it.substringAfterLast('/').contains(if(group=="Harman") "Harman" else "Diffuse field",true) && !it.endsWith("All Harman Targets.csv") }
    fun read(name: String): String {
        val entry=requireNotNull(zip.getEntry(name))
        require(entry.size in 1..2_000_000) { "Unexpected database entry size" }
        return zip.getInputStream(entry).bufferedReader().use { it.readText() }
    }
    fun measurement(apo: String)=read(apo.removeSuffix(" ParametricEQ.txt")+".csv")
    override fun close() { try { zip.close() } finally { fd.close() } }
}

internal object TargetFit {
    private class Curve(val data: List<Pair<Double,Double>>) {
        fun at(f: Double): Double {
            val i=data.binarySearch { it.first.compareTo(f) }
            if(i>=0) return data[i].second
            val hi=-i-1
            if(hi==0) return data.first().second
            if(hi==data.size) return data.last().second
            val (x,a)=data[hi-1]; val (y,b)=data[hi]
            return a+(b-a)*ln(f/x)/ln(y/x)
        }
    }
    private fun curve(csv: String,measurement: Boolean): Curve {
        val lines=csv.trim().lineSequence().filter { it.isNotBlank() }.toList()
        val header=lines.first().trimStart('\uFEFF').lowercase().split(',').map { it.trim() }
        val col=if(measurement && "smoothed" in header) header.indexOf("smoothed") else if("raw" in header) header.indexOf("raw") else 1
        val points=lines.drop(1).map {
            val row=it.split(','); row[0].trim().toDouble() to row[col].trim().toDouble()
        }
        require(points.size>=2 && points.all { it.first>0 && it.first.isFinite() && it.second.isFinite() } &&
            points.zipWithNext().all { it.first.first<it.second.first }) { "Expected increasing frequency,dB CSV" }
        return Curve(points)
    }
    fun fit(measuredCsv: String,targetCsv: String,rate: Int): String {
        val raw=curve(measuredCsv,true); val target=curve(targetCsv,false)
        val anchor=target.at(1000.0)-raw.at(1000.0)
        val fs=DoubleArray(100){ 25*exp(it/99.0*ln(minOf(18000.0,rate*.44)/25)) }
        val goal=DoubleArray(fs.size){ (target.at(fs[it])-raw.at(fs[it])-anchor).coerceIn(-16.0,8.0) }
        val centers=listOf(32,63,125,250,500,1000,2000,4000,8000,16000).filter { it<rate*.47 }
        val g=DoubleArray(centers.size)
        val sum=DoubleArray(fs.size)
        // Coordinate descent on a ten-band, one-octave PEQ, evaluated at this source rate.
        for(step in listOf(3.0,1.0,0.25)) repeat(4) {
            for(j in g.indices) {
                val b=Band(0,3,centers[j].toDouble(),g[j],1.4)
                val without=DoubleArray(fs.size){ sum[it]-b.response(fs[it],rate) }
                var best=g[j]; var score=Double.POSITIVE_INFINITY
                for(candidate in listOf(g[j],g[j]-step,g[j]+step)) {
                    if(candidate !in -16.0..8.0) continue
                    val test=b.copy(gain=candidate)
                    val error=fs.indices.sumOf { (without[it]+test.response(fs[it],rate)-goal[it]).pow(2) }
                    if(error<score) { score=error; best=candidate }
                }
                g[j]=best
                val chosen=b.copy(gain=best)
                for(i in fs.indices) sum[i]=without[i]+chosen.response(fs[i],rate)
            }
        }
        return buildString {
            appendLine(String.format(Locale.ROOT,"Preamp: %.2f dB",-maxOf(0.0,sum.maxOrNull() ?: 0.0)-0.5))
            for(j in g.indices) appendLine(String.format(Locale.ROOT,"Filter %d: ON PK Fc %d Hz Gain %.2f dB Q 1.4",j+1,centers[j],g[j]))
        }
    }
}
