// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.os.Binder
import android.os.Process
import kotlin.system.exitProcess

/** A Shizuku UserService with a single read-only operation. No shell command is supplied by the client. */
class SessionInspector : IMusicSessions.Stub() {
    override fun destroy() { exitProcess(0) }
    override fun startedSessions(uid: Int): IntArray {
        val caller=Binder.getCallingUid()
        require(Process.myUid()==2000 && uid!=caller && uid/100000==caller/100000 && uid%100000>=10000)
        val child=ProcessBuilder("/system/bin/dumpsys","-t","2","audio").redirectErrorStream(true).start()
        try {
            return child.inputStream.bufferedReader().useLines { lines -> parse(lines,uid) }
        } finally { child.destroy() }
    }
    companion object {
        private val owner=Regex("""\bu/pid:\s*(\d+)/\d+""")
        private val session=Regex("""\bsessionId:\s*(\d+)""")
        private val started=Regex("""\bstate:\s*started\b""",RegexOption.IGNORE_CASE)
        internal fun parse(lines: Sequence<String>,uid: Int): IntArray {
            // Only current player configurations carry all four fields. Event log lines are not configurations.
            return lines.filter { it.trimStart().startsWith("AudioPlaybackConfiguration") &&
                started.containsMatchIn(it) && owner.find(it)?.groupValues?.get(1)?.toIntOrNull()==uid }
                .mapNotNull { session.find(it)?.groupValues?.get(1)?.toIntOrNull() }
                .filter { it>0 }.distinct().take(64).toList().toIntArray()
        }
    }
}
