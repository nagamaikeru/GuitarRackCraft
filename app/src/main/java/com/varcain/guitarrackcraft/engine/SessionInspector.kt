// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.os.Binder
import android.os.Process
import kotlin.system.exitProcess

/** A Shizuku UserService with a single read-only operation. No shell command is supplied by the client. */
class SessionInspector : IMusicSessions.Stub() {
    override fun destroy() { exitProcess(0) }
    override fun startedSessions(uid: Int): IntArray = inspect(uid).filter { it>0 }.toIntArray()
    override fun sessionSnapshot(uid: Int): IntArray = inspect(uid)
    private fun inspect(uid: Int): IntArray {
        val caller=Binder.getCallingUid()
        require(Process.myUid()==2000 && uid!=caller && uid/100000==caller/100000 && uid%100000>=10000)
        val child=ProcessBuilder("/system/bin/dumpsys","-t","2","audio").redirectErrorStream(true).start()
        try {
            val lines=child.inputStream.bufferedReader().use { it.readLines() }
            check(child.waitFor()==0 && lines.none { it.contains("DUMP TIMEOUT",ignoreCase=true) }) { "Audio session inspection timed out" }
            return parseSnapshot(lines.asSequence(),uid)
        } finally { child.destroy() }
    }
    companion object {
        private val owner=Regex("""\bu/pid:\s*(\d+)/\d+""")
        private val session=Regex("""\bsessionId:\s*(\d+)""")
        private val state=Regex("""\bstate:\s*(started|paused|stopped|idle)\b""",RegexOption.IGNORE_CASE)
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
