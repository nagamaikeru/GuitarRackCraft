// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import org.junit.Assert.*
import org.junit.Test

class HostDiagnosticSummaryTest {
    @Test fun installerLogIsAllowlistedWithoutBroadeningOtherNames() {
        assertEquals("installer",HostDiagnosticSummary.logKind("vst_host_installer.log"))
        assertEquals("plugin_host",HostDiagnosticSummary.logKind("vst_host_v123-abc.log"))
        assertEquals("plugin_host",HostDiagnosticSummary.logKind("vst_host.log"))
        assertNull(HostDiagnosticSummary.logKind("vst_host_private.log"))
        assertNull(HostDiagnosticSummary.logKind("../vst_host_installer.log"))
    }
    @Test fun workerFaultsAreStructured() {
        val a=HostDiagnosticSummary.parse("[vst3_host] UnhandledFilter: code=c000001d on tid 4a -> ExitThread (keep process+editor alive)")!!
        assertEquals("unhandled_worker_exception",a.kind)
        assertEquals("c000001d",a.exceptionCode)
        assertEquals("4a",a.thread)
        val b=HostDiagnosticSummary.parse("[vst3_host] VEH: READ-from-NULL AV pc=0000000012345678 fault=0x10 (terminating thread)")!!
        assertEquals("access_violation_worker_terminated",b.kind)
        assertEquals("near_null",b.faultClass)
        assertEquals("0000000012345678",b.guestPc)
    }
    @Test fun observedCppThrowIsNotFatalByItself() {
        assertEquals("cpp_exception_observed",HostDiagnosticSummary.parse("[vst3_host] VEH: C++ throw #1 type='private' pc=1234")!!.kind)
        assertNull(HostDiagnosticSummary.parse("[vst3_host] VEH: C++ obj inline: secret"))
        assertNull(HostDiagnosticSummary.parse("[vst3_host] loading: C:\\private\\sparta_binauraliser.vst3"))
        assertEquals("SPARTA Binauraliser",HostDiagnosticSummary.pluginLabel("[vst3_host] loading: C:\\private\\sparta_binauraliser.vst3"))
        assertNull(HostDiagnosticSummary.parse("UnhandledFilter: code=c0000005 on tid 2"))
        assertEquals("0",HostDiagnosticSummary.parse("[vst3_host] setProcessing(true) returned 0x0 (kResultOk=0)")!!.resultCode)
    }
}
