// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.ui.vst

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import android.util.Log
import java.io.File

/** Byte-preserving app-private SOFA library. No broad storage permission needed. */
internal object SofaLibrary {
    private const val TAG = "GRC-SOFA"
    private const val MAX_BYTES = 512L * 1024 * 1024
    private fun directory(context: Context) = File(context.filesDir, "sofa_library").apply {
        check(isDirectory || mkdirs()) { "Cannot create SOFA library" }
    }
    fun list(context: Context): List<File> = directory(context).listFiles()
        .orEmpty().filter { it.isFile && it.extension.equals("sofa", true) }
        .sortedBy { it.name.lowercase() }
    fun isSparta(entry: VstRegistryEntry): Boolean =
        entry.displayName.contains("sparta", ignoreCase = true) ||
            entry.displayName.contains("binauraliser", ignoreCase = true)

    internal fun safeStem(displayName: String): String {
        require(displayName.endsWith(".sofa", true)) { "Select a .sofa file" }
        return displayName.dropLast(5).replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_').take(100).ifBlank { "HRTF" }
    }

    @Synchronized
    fun importFile(context: Context, uri: Uri): File {
        val resolver = context.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: error("Cannot determine SOFA filename")
        val stem = safeStem(name)
        val root = directory(context)
        var target = File(root, "$stem.sofa")
        var n = 2
        while (target.exists()) target = File(root, "${stem}_${n++}.sofa")
        val temporary = File.createTempFile("sofa-", ".tmp", root)
        try {
            val input = resolver.openInputStream(uri) ?: error("Cannot open selected file")
            input.use { source ->
                temporary.outputStream().use { dest ->
                    val buffer = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= MAX_BYTES) { "SOFA exceeds 512 MiB import limit" }
                        dest.write(buffer, 0, count)
                    }
                    require(total > 0) { "SOFA file is empty" }
                }
            }
            // SOFA is HDF5/NetCDF4; validate signature only, not HRIR semantics.
            val signature = byteArrayOf(0x89.toByte(), 0x48, 0x44, 0x46, 0x0d, 0x0a, 0x1a, 0x0a)
            val isHdf = java.io.RandomAccessFile(temporary, "r").use { file ->
                var offset = 0L
                val actual = ByteArray(8)
                while (offset + 8 <= file.length()) {
                    file.seek(offset)
                    file.readFully(actual)
                    if (actual.contentEquals(signature)) return@use true
                    offset = if (offset == 0L) 512L else offset * 2
                }
                false
            }
            require(isHdf) { "Not an HDF5 SOFA file" }
            check(temporary.renameTo(target)) { "Cannot save SOFA file" }
            Log.i(TAG, "Imported SOFA (${target.length()} bytes)")
            return target
        } finally {
            temporary.delete()
        }
    }

    /** Stage hardlinks (or byte copies) inside the private C drive. No Z drive traversal. */
    @Synchronized
    fun syncPrefix(context: Context, prefix: File) {
        val root = context.filesDir.canonicalFile
        val canonical = prefix.canonicalFile
        require(canonical.parentFile == root && canonical.name.startsWith("wineprefix_")) {
            "Invalid private Wine prefix"
        }
        val drive = File(canonical, "drive_c")
        if (!drive.isDirectory) return
        val dest = File(drive, "GRC-HRTF")
        check(dest.isDirectory || dest.mkdirs()) { "Cannot create C:/GRC-HRTF" }
        require(dest.canonicalFile.parentFile == drive.canonicalFile) { "Invalid SOFA staging directory" }
        for (source in list(context)) {
            val target = File(dest, source.name)
            if (target.exists()) {
                check(target.isFile && target.length() == source.length()) { "SOFA name conflict: ${source.name}" }
                continue
            }
            val tmp = File.createTempFile("sofa-", ".tmp", dest)
            try {
                check(tmp.delete()) { "Cannot prepare staging file" }
                try { Os.link(source.absolutePath, tmp.absolutePath) }
                catch (_: android.system.ErrnoException) { source.copyTo(tmp, overwrite = false) }
                check(tmp.length() == source.length() && tmp.renameTo(target)) { "Cannot stage SOFA" }
            } finally {
                tmp.delete()
            }
        }
        Log.i(TAG, "SOFA library staged to C drive (${list(context).size} files)")
    }

    fun syncRegisteredSparta(context: Context): List<String> {
        val entries = VstRegistry.read(context).filter(::isSparta)
        if (entries.isEmpty()) return listOf("Saved; files will be staged when SPARTA is imported.")
        return entries.mapNotNull { entry ->
            val prefix = entry.prefixPath?.let(::File) ?: File(context.filesDir, "wineprefix_v" + entry.uuid)
            runCatching { syncPrefix(context, prefix) }.exceptionOrNull()?.let {
                Log.e(TAG, "SOFA staging failed", it)
                "Staging failed: " + (it.message ?: "unknown error")
            }
        }
    }
}
