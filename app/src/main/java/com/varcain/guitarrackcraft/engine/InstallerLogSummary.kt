// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

/** Analyze Wine/installer logs without exporting arbitrary log text or paths. */
internal object InstallerLogSummary {
    data class Event(val severity: String, val channel: String, val category: String,
                     val function: String?=null, val systemModule: String?=null,
                     val code: String?=null)
    private val header=Regex("""^(?:\d+(?:\.\d+)?:)?(?:[0-9a-fA-F]{4,8}:){0,2}(err|warn|fixme|trace):([A-Za-z0-9_]+):([A-Za-z0-9_]+)(?:\s|$)""")
    private val channels=setOf("module","loaddll","seh","ntdll","wow","wow64","wow64cpu","kernelbase",
        "kernel32","msi","mscoree","service","services","rpc","ole","combase","oleaut32","win","winex11",
        "x11drv","winediag","process","thread","file","reg","ver","virtual","heap","sync","actctx",
        "bcrypt","crypt","crypt32","wintrust","wininet","winhttp","winsock","urlmon","setupapi","shell",
        "shell32","sxs","gdi","d3d","d3d11","dxgi","vulkan","winevulkan","hid","plugplay","wgl","imm",
        "uxtheme","font","dwrite","msvcrt","ucrtbase","console","system","server","nls","explorer",
        "advapi","advapi32","security","ntoskrnl","comdlg32","event","wgl","xrandr","xrender")
    private val functions=setOf("import_dll","LdrInitializeThunk","load_dll","load_native_dll",
        "load_builtin_dll","process_attach","dispatch_exception","raise_exception","RtlRaiseException",
        "NtRaiseException","start_process","CreateProcessInternalW","create_process","exec_process",
        "load_wow64","Wow64LdrpInitialize","DllMain","wineboot","start_services","start_rpcss",
        "CoInitializeEx","CoCreateInstance","CoMarshalInterface","apartment_get_local_server_stream",
        "start_rpcss","RpcBindingFromStringBindingW","MsiInstallProductW","MsiOpenPackageExW",
        "MSI_InstallPackage","ACTION_CustomAction","ACTION_InstallFiles","ACTION_LaunchConditions",
        "create_window","X11DRV_CreateWindow","X11DRV_OpenGLInit","nodrv_CreateWindow",
        "NtCreateFile","NtOpenFile","NtMapViewOfSection","NtCreateSection","RtlFindActivationContextSectionString",
        "CreateActCtxW","get_version","RtlGetVersion","GetVersionExW")
    // Only allowlisted OS/runtime DLL names may leave this parser.
    private val modules=Regex("""(?i)(?<![a-z0-9_.-])(ntdll|kernel32|kernelbase|wow64|wow64cpu|wow64win|mscoree|msi|msiexec|msvcrt|ucrtbase|vcruntime140(?:_1)?|msvcp140|msvcp120|msvcr120|msvcp100|msvcr100|api-ms-win-crt-runtime-l1-1-0|user32|win32u|gdi32|winex11\.drv|ole32|oleaut32|combase|rpcrt4|advapi32|shell32|shlwapi|d3d11|dxgi|winevulkan|ws2_32|wininet|winhttp|crypt32|wintrust|bcrypt|comctl32|setupapi)(?:\.dll|\.exe)?(?![a-z0-9_.-])""")
    // Permit only explicit status/exception/result fields, not arbitrary hex data.
    private val status=Regex("""(?i)\b(?:status|exception(?: code)?|error(?: code)?|hresult|result|failed with)\s*[:=]?\s*(0x[0-9a-f]{1,8}|[c8][0-9a-f]{7})\b""")
    private val msiCode=Regex("""(?i)\b(?:error|error code)\s*[:=]?\s*(1[0-9]{3})\b""")
    private val result3=Regex("""(?i)\breturn value 3\b""")
    private fun classify(s: String, function: String?): String = when {
        function=="import_dll" || "library" in s && "not found" in s || "dll" in s && "not found" in s -> "missing_module"
        "unhandled exception" in s || "access violation" in s || "page fault" in s -> "exception"
        "unimplemented function" in s || "unimplemented api" in s -> "unimplemented_api"
        "bad exe format" in s || "invalid image" in s || "wrong architecture" in s -> "image_format"
        "no such file" in s || "file not found" in s || "path not found" in s -> "missing_file"
        "permission denied" in s || "access denied" in s -> "access_denied"
        "rpc server is unavailable" in s || "rpc_s_server_unavailable" in s || "start_rpcss" == function -> "rpc_service"
        "class not registered" in s || "class not available" in s -> "com_class"
        "failed to load" in s || "could not load" in s || "cannot load" in s || "loading failed" in s -> "load_failed"
        "failed to start" in s || "cannot start" in s || "could not start" in s -> "start_failed"
        "not supported" in s || "unsupported" in s -> "unsupported"
        "failed to create" in s || "cannot create" in s -> "create_failed"
        "out of memory" in s || "not enough memory" in s -> "out_of_memory"
        "timed out" in s || "timeout" in s -> "timeout"
        "failed" in s || "failure" in s -> "failure"
        else -> "other"
    }
    fun parse(line: String, logKind: String): Event? {
        // Bound matching work, and never return raw line text.
        val s=line.take(4096)
        val lower=s.lowercase(java.util.Locale.ROOT)
        val h=header.find(s)
        if(h!=null) {
            val severity=h.groupValues[1]
            if(severity=="trace") return null
            val channel=h.groupValues[2].lowercase(java.util.Locale.ROOT).takeIf { it in channels } ?: "other"
            val fn=h.groupValues[3].takeIf { it in functions }
            val category=classify(lower,fn)
            if(severity=="fixme" && category !in setOf("unimplemented_api","unsupported","missing_module","load_failed","image_format")) return null
            val module=modules.find(s.substring(h.range.last+1))?.value?.lowercase(java.util.Locale.ROOT)
            return Event(severity,channel,category,fn,module,status.find(s)?.groupValues?.get(1)?.lowercase(java.util.Locale.ROOT))
        }
        if(logKind=="msi") {
            if(result3.containsMatchIn(s)) return Event("err","msi","action_failed",code="3")
            msiCode.find(s)?.groupValues?.get(1)?.let { return Event("err","msi","installer_error",code=it) }
        }
        val nativeChannel=when {
            lower.startsWith("[launcher]") -> "launcher"
            lower.startsWith("fex") || lower.startsWith("[fex") -> "fex"
            lower.startsWith("wine:") -> "wine"
            lower.startsWith("wine: ") || lower.startsWith("wine client error:") -> "wine"
            else -> return null
        }
        val category=classify(lower,null)
        if(category=="other" && "error" !in lower && "fatal" !in lower) return null
        return Event("err",nativeChannel,category,systemModule=modules.find(s)?.value?.lowercase(java.util.Locale.ROOT),
            code=status.find(s)?.groupValues?.get(1)?.lowercase(java.util.Locale.ROOT))
    }
}
