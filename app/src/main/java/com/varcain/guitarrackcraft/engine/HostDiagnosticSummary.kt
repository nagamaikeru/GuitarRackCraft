// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import java.io.File
import java.io.RandomAccessFile
import org.json.JSONArray
import org.json.JSONObject

/** Bounded, allowlisted Wine host diagnostics. Never export raw host log text. */
internal object HostDiagnosticSummary {
    private const val HEAD=32768
    private const val TAIL=262144
    private const val MAX_FILES=12
    private const val MAX_EVENTS=96
    private const val INSTALLER_HEAD=262144
    private const val INSTALLER_TAIL=1835008
    private val filename=Regex("""vst_host(?:_v[A-Za-z0-9-]+|_installer)?\.log""")
    internal fun logKind(name: String): String? = when {
        name=="vst_host_installer.log" -> "installer"
        name=="wineboot.log" -> "wineboot"
        name=="rpcss.log" -> "rpcss"
        name=="msi_install.log" -> "msi"
        name=="turnip.log" -> "renderer"
        filename.matches(name) -> "plugin_host"
        else -> null
    }
    private val code=Regex("""\bcode=(?:0x)?([0-9a-fA-F]{1,8})\b""")
    private val tid=Regex("""\btid (?:0x)?([0-9a-fA-F]{1,8})\b""")
    private val fault=Regex("""\bfault=0x([0-9a-fA-F]{1,16})\b""")
    private val pc=Regex("""\b(?:pc|rip)=(?:0x)?([0-9a-fA-F]{1,16})\b""")
    private val result=Regex("""returned 0x([0-9a-fA-F]{1,8})\b""")
    data class Entry(val kind: String,val exceptionCode: String?=null,val thread: String?=null,
                     val faultClass: String?=null,val guestPc: String?=null,val resultCode: String?=null)
    private fun hex(r: Regex,s: String)=r.find(s)?.groupValues?.get(1)?.lowercase()
    fun parse(line: String): Entry? {
        // Restrict to records actually emitted by the Windows host. No arbitrary
        // C++ exception object strings, register dumps, paths, or memory contents.
        val s=line.substringAfter("[vst3_host] ","").take(512)
        if(s.isEmpty()) return null
        return when {
            s.startsWith("UnhandledFilter: code=") -> Entry(
                if(s.contains("-> ExitThread")) "unhandled_worker_exception" else "unhandled_exception",
                hex(code,s),hex(tid,s))
            s.startsWith("VEH: STACK OVERFLOW") -> Entry("stack_overflow","c00000fd",guestPc=hex(pc,s))
            s.startsWith("VEH: ") && s.contains(" AV pc=") && s.contains("(terminating thread)") ->
                Entry("access_violation_worker_terminated","c0000005",
                    faultClass=if(hex(fault,s)?.toULongOrNull(16)?.let { it<4096uL }==true) "near_null" else "other",
                    guestPc=hex(pc,s))
            s.startsWith("VEH: hi-AV ") -> Entry("access_violation_observed","c0000005",guestPc=hex(pc,s))
            s.startsWith("VEH: C++ throw #") -> Entry("cpp_exception_observed","e06d7363",guestPc=hex(pc,s))
            s.startsWith("VEH: CPipeException unhandled") -> Entry("unhandled_worker_exception","e06d7363")
            s.startsWith("module load failed:") -> Entry("module_load_failed")
            s.startsWith("component initialize failed") -> Entry("component_initialize_failed")
            s.startsWith("edit controller initialize failed") -> Entry("controller_initialize_failed")
            s.startsWith("setupProcessing failed") -> Entry("setup_processing_failed")
            s.startsWith("setProcessing(true) returned ") -> Entry("set_processing_result",resultCode=hex(result,s))
            s.startsWith("component initialized") -> Entry("component_initialized")
            s.startsWith("ready — audio on dedicated thread") -> Entry("host_ready")
            s.startsWith("FATAL: CreateThread(audio_thread_proc)") -> Entry("audio_thread_create_failed")
            s.startsWith("audio thread: stop_flag set") -> Entry("audio_thread_stopped")
            else -> null
        }
    }
    fun pluginLabel(line: String): String? {
        val s=line.substringAfter("[vst3_host] ","")
        if(!s.startsWith("loading: ") && !s.startsWith("module loaded: ")) return null
        val lower=s.lowercase()
        return when {
            "sparta_binauraliser" in lower -> "SPARTA Binauraliser"
            "sparta" in lower -> "SPARTA"
            "hpl" in lower -> "HPL"
            "virtuoso" in lower -> "Virtuoso"
            else -> "other"
        }
    }
    private fun readPart(f: RandomAccessFile,start: Long,count: Int,skipPartial: Boolean): List<String> {
        if(count<=0) return emptyList()
        f.seek(start)
        val bytes=ByteArray(count)
        var n=0
        while(n<count) {
            val k=f.read(bytes,n,count-n)
            if(k<=0) break
            n+=k
        }
        val lines=String(bytes,0,n,Charsets.UTF_8).lineSequence().toList()
        return if(skipPartial) lines.drop(1) else lines
    }
    fun collect(cache: File,startedUnixMs: Long): JSONObject {
        val files=cache.listFiles { f -> f.isFile && logKind(f.name)!=null }
            ?.sortedWith(compareBy<File> { if(logKind(it.name)=="plugin_host") 1 else 0 }
                .thenByDescending { it.lastModified() }).orEmpty()
        val summaries=JSONArray()
        for(file in files.take(MAX_FILES)) {
            val item=JSONObject().put("logKind",logKind(file.name))
                .put("modifiedUnixMs",file.lastModified())
                .put("modifiedDuringRecording",startedUnixMs>0 && file.lastModified()>=startedUnixMs)
            try {
                RandomAccessFile(file,"r").use { f ->
                    val size=f.length()
                    val installer=logKind(file.name)!="plugin_host"
                    val headLimit=if(installer) INSTALLER_HEAD else HEAD
                    val tailLimit=if(installer) INSTALLER_TAIL else TAIL
                    val headSize=minOf(size,headLimit.toLong()).toInt()
                    val tailStart=maxOf(headSize.toLong(),size-tailLimit)
                    val head=readPart(f,0,headSize,false)
                    val tail=readPart(f,tailStart,(size-tailStart).toInt(),tailStart>0)
                    val lines=if(tailStart==headSize.toLong() && tailStart>0 && size>headSize) {
                        // Contiguous sample: read once so the head/tail boundary cannot lose a record.
                        readPart(f,0,size.toInt(),false)
                    } else head+tail
                    val parsed=lines.mapNotNull(::parse)
                    if(installer) {
                        val errors=lines.mapNotNull { InstallerLogSummary.parse(it,logKind(file.name).orEmpty()) }
                        // Group repeated Wine errors, keeping the last distinct records.
                        // No untrusted text (paths, arguments, arbitrary strings) is exported.
                        val groups=errors.groupingBy { it }.eachCount()
                        val details=JSONArray()
                        for(e in errors.asReversed().distinct().take(MAX_EVENTS).asReversed()) {
                            val row=JSONObject().put("severity",e.severity).put("channel",e.channel)
                                .put("category",e.category).put("count",groups[e] ?: 0)
                            e.function?.let { row.put("function",it) }
                            e.systemModule?.let { row.put("systemModule",it) }
                            e.code?.let { row.put("code",it) }
                            details.put(row)
                        }
                        item.put("installerDiagnostics",JSONObject().put("matchedLines",errors.size)
                            .put("errorLines",errors.count { it.severity=="err" })
                            .put("warningLines",errors.count { it.severity=="warn" })
                            .put("distinctEvents",groups.size)
                            .put("omittedDistinctEvents",maxOf(0,groups.size-MAX_EVENTS))
                            .put("categoryCounts",JSONObject(errors.groupingBy { it.category }.eachCount()))
                            .put("events",details))
                    }
                    val events=JSONArray()
                    for(e in parsed.takeLast(MAX_EVENTS)) {
                        val row=JSONObject().put("kind",e.kind)
                        e.exceptionCode?.let { row.put("exceptionCodeHex",it) }
                        e.thread?.let { row.put("threadIdHex",it) }
                        e.faultClass?.let { row.put("faultClass",it) }
                        e.guestPc?.let { row.put("guestPcHex",it) }
                        e.resultCode?.let { row.put("resultCodeHex",it) }
                        events.put(row)
                    }
                    item.put("plugin",lines.mapNotNull(::pluginLabel).lastOrNull() ?: "unknown")
                        .put("logBytes",size).put("sampledBytes",minOf(size,headLimit.toLong()+tailLimit))
                        .put("middleOmitted",tailStart>headSize)
                        .put("matchedEvents",parsed.size).put("omittedEvents",maxOf(0,parsed.size-MAX_EVENTS))
                        .put("counts",JSONObject(parsed.groupingBy { it.kind }.eachCount()))
                        .put("events",events)
                }
            } catch(e: Exception) { item.put("readError",e.javaClass.simpleName) }
            summaries.put(item)
        }
        return JSONObject().put("schema",1).put("filesFound",files.size)
            .put("omittedFiles",maxOf(0,files.size-MAX_FILES)).put("logs",summaries)
            .put("scope","latest host log head and tail at export; may include earlier runs; no raw text")
    }
}
