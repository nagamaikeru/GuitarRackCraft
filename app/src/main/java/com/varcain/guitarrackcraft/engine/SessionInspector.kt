// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.os.Binder
import android.os.Process
import kotlin.system.exitProcess

/** A Shizuku UserService with a single read-only operation. No shell command is supplied by the client. */
class SessionInspector : IMusicSessions.Stub() {
    override fun destroy() { exitProcess(0) }
    override fun startedSessions(uid: Int): IntArray = parse(inspect(uid).asSequence(),uid)
    override fun sessionSnapshot(uid: Int): IntArray = parseSnapshot(inspect(uid).asSequence(),uid)
    override fun playerSnapshot(uid: Int): Array<String> = parsePlayers(inspect(uid).asSequence(),uid).toTypedArray()
    private fun inspect(uid: Int): List<String> {
        val caller=Binder.getCallingUid()
        require(Process.myUid()==2000 && uid!=caller && uid/100000==caller/100000 && uid%100000>=10000)
        val child=ProcessBuilder("/system/bin/dumpsys","-t","2","audio").redirectErrorStream(true).start()
        try {
            val lines=child.inputStream.bufferedReader().use { it.readLines() }
            check(child.waitFor()==0 && lines.none { it.contains("DUMP TIMEOUT",ignoreCase=true) }) { "Audio session inspection timed out" }
            return lines
        } finally { child.destroy() }
    }
    companion object {
        private val owner=Regex("""\bu/pid:\s*(\d+)/\d+""")
        private val session=Regex("""\bsessionId:\s*(\d+)""")
        private val state=Regex("""\bstate:\s*(started|paused|stopped|idle)\b""",RegexOption.IGNORE_CASE)
        private val piid=Regex("""\bpiid:\s*(\d+)""")
        private val devices=Regex("""\bdeviceIds:\s*\[([0-9,\s]*)\]|\bdeviceId:\s*(\d+)""")
        private val rate=Regex("""\bsampleRate=(\d+)""")
        private val mask=Regex("""\bchannelMask=0x([0-9a-fA-F]+)""")
        // The signed session ID distinguishes active from inactive; all other
        // fields describe identity, not playback state. Never return raw dumps.
        internal fun parsePlayers(lines: Sequence<String>,uid: Int): List<String> {
            val found=linkedSetOf<String>()
            for(line in lines) {
                if(!line.trimStart().startsWith("AudioPlaybackConfiguration") ||
                    owner.find(line)?.groupValues?.get(1)?.toIntOrNull()!=uid) continue
                val sid=session.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val player=piid.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                if(sid<=0 || player<=0) continue
                val status=state.find(line)?.groupValues?.get(1) ?: continue
                val d=devices.find(line)?.groupValues
                val ids=(d?.get(1).orEmpty()+d?.get(2).orEmpty()).split(",")
                    .mapNotNull { it.trim().toIntOrNull() }.filter { it>0 }.distinct().sorted().joinToString(",")
                val hz=rate.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val cm=mask.find(line)?.groupValues?.get(1)?.lowercase().orEmpty()
                val signed=if(status.equals("started",ignoreCase=true)) sid else -sid
                found.add("$signed|$player|$ids|$hz|$cm")
            }
            return found.sorted()
        }
        internal fun parse(lines: Sequence<String>,uid: Int): IntArray =
            parseSnapshot(lines,uid).filter { it>0 }.toIntArray()

        // Positive = currently started; negative = still-known inactive session.
        // Active wins if several players belonging to the same UID share a session.
        internal fun parseSnapshot(lines: Sequence<String>,uid: Int): IntArray {
            val found=linkedMapOf<Int,Boolean>()
            for(line in lines) {
                if(!line.trimStart().startsWith("AudioPlaybackConfiguration") ||
                    owner.find(line)?.groupValues?.get(1)?.toIntOrNull()!=uid) continue
                val id=session.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                if(id<=0) continue
                val status=state.find(line)?.groupValues?.get(1) ?: continue
                found[id]=(found[id]==true || status.equals("started",ignoreCase=true))
            }
            return found.entries.map { if(it.value) it.key else -it.key }.toIntArray()
        }
    }
}
