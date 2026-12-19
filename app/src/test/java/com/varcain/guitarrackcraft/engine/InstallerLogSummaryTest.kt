// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import org.junit.Assert.*
import org.junit.Test

class InstallerLogSummaryTest {
    @Test fun missingDependencyIsStructuredAndPrivatePathIsNotReturned() {
        val e=InstallerLogSummary.parse("0048:err:module:import_dll Library VCRUNTIME140.dll (which is needed by L\"C:\\Users\\PrivateName\\HPL.exe\") not found","installer")!!
        assertEquals("err",e.severity)
        assertEquals("module",e.channel)
        assertEquals("missing_module",e.category)
        assertEquals("import_dll",e.function)
        assertEquals("vcruntime140.dll",e.systemModule)
        assertFalse(e.toString().contains("PrivateName"))
        assertFalse(e.toString().contains("HPL.exe"))
    }
    @Test fun timestampsAndUnknownTokensAreSafe() {
        val e=InstallerLogSummary.parse("12.345:002c:0048:err:PRIVATE_SECRET:private_token failed with 0xc0000135","installer")!!
        assertEquals("other",e.channel)
        assertNull(e.function)
        assertEquals("0xc0000135",e.code)
        assertFalse(e.toString().contains("private_token"))
        assertFalse(e.toString().contains("PRIVATE_SECRET"))
    }
    @Test fun noiseAndRawMessagesAreExcluded() {
        assertNull(InstallerLogSummary.parse("0048:trace:loaddll:load_native_dll Loaded L\"C:\\private\\secret.dll\"","installer"))
        assertNull(InstallerLogSummary.parse("0048:fixme:win:foo stub","installer"))
        assertNull(InstallerLogSummary.parse("arbitrary secret log line","installer"))
    }
    @Test fun msiAndLauncherErrorsAreRecognized() {
        assertEquals("action_failed",InstallerLogSummary.parse("Action ended 12:00:00: InstallFinalize. Return value 3.","msi")!!.category)
        assertEquals("1603",InstallerLogSummary.parse("MSI: Error 1603: Fatal error during installation.","msi")!!.code)
        assertEquals("access_denied",InstallerLogSummary.parse("[launcher] chdir(/private/path) failed: Permission denied","installer")!!.category)
    }
    @Test fun auxiliaryLogsAreAllowlisted() {
        assertEquals("wineboot",HostDiagnosticSummary.logKind("wineboot.log"))
        assertEquals("rpcss",HostDiagnosticSummary.logKind("rpcss.log"))
        assertEquals("msi",HostDiagnosticSummary.logKind("msi_install.log"))
        assertNull(HostDiagnosticSummary.logKind("unknown.log"))
    }
}
