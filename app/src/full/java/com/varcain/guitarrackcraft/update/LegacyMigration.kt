// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.update

import android.content.Context
import android.net.Uri
import android.system.Os
import android.util.AtomicFile
import com.varcain.guitarrackcraft.engine.LegacyMigrationGate
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

internal object LegacyMigration {
    private const val MAGIC = "GRC-MIGRATION-1\ncom.varcain.guitarrackcraft.musicstereo\n"
    private val directories = setOf("vst_plugins", "presets", "hrtf_sofa", "ir_models", "neural_models",
        "aidax_models", "recordings", "installers", "wineprefix")
    private val preferences = setOf("music", "audio_settings", "plugin_favorites", "model_favorites",
        "plugin_ui_preferences", "recent_presets", "renderer_preferences").map { "$it.xml" }.toSet()
    private val prefix = Regex("wineprefix_[ve][A-Za-z0-9_-]{1,100}")

    fun valid(name: String): Boolean {
        val parts = name.split('/')
        if (parts.size < 2 || parts.any { it.isEmpty() || it == "." || it == ".." ||
                '\\' in it || '\u0000' in it || '\r' in it || '\n' in it }) return false
        return when (parts[0]) {
            "files" -> parts[1] in directories || prefix.matches(parts[1])
            "shared_prefs" -> parts.size == 2 && parts[1] in preferences
            else -> false
        }
    }

    fun validLink(name: String, target: String): Boolean {
        if (!valid(name) || !name.startsWith("files/wineprefix") || name.count { it == '/' } < 2) return false
        if (target == "/" && name.endsWith("/dosdevices/z:")) return true
        if (target.isEmpty() || target.startsWith('/') || '\\' in target || '\u0000' in target) return false
        val parts = name.substringBeforeLast('/').split('/').toMutableList()
        for (part in target.split('/')) {
            if (part == "..") {
                if (parts.isEmpty()) return false
                parts.removeAt(parts.lastIndex)
            } else if (part.isNotEmpty() && part != ".") parts.add(part)
        }
        val resolved = parts.joinToString("/")
        return resolved.startsWith("files/") && (valid(resolved) || resolved.startsWith("files/wine/"))
    }

    private fun readSmall(input: InputStream, max: Int): String {
        val bytes = ByteArray(max + 1)
        var at = 0
        while (at <= max) {
            val n = input.read(bytes, at, bytes.size - at)
            if (n < 0) return String(bytes, 0, at, Charsets.UTF_8)
            at += n
        }
        error("Invalid migration metadata")
    }

    private fun scratch(ctx: Context) = File(ctx.noBackupFilesDir, "migration-staging")
    private fun journal(ctx: Context) = AtomicFile(File(ctx.noBackupFilesDir, "migration-journal"))
    private fun destination(ctx: Context, key: String): File {
        val parent = if (key.startsWith("files/")) ctx.filesDir else
            File(ctx.applicationInfo.dataDir, "shared_prefs")
        return File(parent, key.substringAfter('/'))
    }
    private fun cleanupStage(stage: File) {
        // Files.walkFileTree does not follow Wine symlinks.
        if (!stage.exists()) return
        java.nio.file.Files.walkFileTree(stage.toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun visitFile(file: java.nio.file.Path, attr: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                java.nio.file.Files.delete(file)
                return java.nio.file.FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: java.nio.file.Path, failure: java.io.IOException?): java.nio.file.FileVisitResult {
                if (failure != null) throw failure
                java.nio.file.Files.delete(dir)
                return java.nio.file.FileVisitResult.CONTINUE
            }
        })
    }

    fun recover(ctx: Context) {
        val record = journal(ctx)
        val stage = scratch(ctx)
        val roots = try { record.readFully().toString(Charsets.UTF_8).lineSequence().filter { it.isNotEmpty() }.toList() }
        catch (_: java.io.FileNotFoundException) { emptyList() }
        if (LegacyMigrationGate.needsDecision(ctx)) {
            for (key in roots) {
                require(valid(key) && key.count { it == '/' } == 1)
                val location = destination(ctx, key)
                val saved = File(stage, key)
                if (location.exists() && !saved.exists()) {
                    saved.parentFile?.mkdirs()
                    check(location.renameTo(saved)) { "Could not roll back interrupted migration" }
                }
            }
        }
        record.delete()
        cleanupStage(stage)
    }

    fun restore(ctx: Context, uri: Uri): Int {
        check(LegacyMigrationGate.needsDecision(ctx))
        recover(ctx)
        val stage = scratch(ctx).apply { check(mkdirs()) }
        val roots = linkedSetOf<String>()
        val seen = hashSetOf<String>()
        val links = linkedMapOf<String, String>()
        var count = 0
        var bytes = 0L
        try {
            val source = requireNotNull(ctx.contentResolver.openInputStream(uri))
            ZipInputStream(source.buffered()).use { zip ->
                check(zip.nextEntry?.name == "GRC-MIGRATION" && readSmall(zip, 256) == MAGIC) {
                    "Choose a Music Stereo migration ZIP"
                }
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val link = entry.name.startsWith("links/")
                    val name = entry.name.removePrefix("links/").removeSuffix("/")
                    require(valid(name) && seen.add(name) && seen.size <= 300_000) { "Unsafe migration entry" }
                    roots.add(name.split('/').take(2).joinToString("/"))
                    val output = File(stage, name)
                    when {
                        link -> {
                            val target = readSmall(zip, 4096)
                            require(validLink(name,target)) { "Unsafe Wine drive link" }
                            links[name] = target
                        }
                        entry.isDirectory -> check((output.mkdirs() || output.isDirectory))
                        else -> {
                            check(output.parentFile?.let { it.mkdirs() || it.isDirectory } == true)
                            output.outputStream().buffered().use { sink ->
                                val buffer = ByteArray(128 * 1024)
                                while (true) {
                                    val n = zip.read(buffer)
                                    if (n < 0) break
                                    bytes += n
                                    check(bytes <= 64L * 1024 * 1024 * 1024) { "Migration archive too large" }
                                    sink.write(buffer, 0, n)
                                }
                            }
                        }
                    }
                    count++
                }
            }
            check(count > 0) { "Archive contains no settings or VST data" }
            for (name in seen) {
                var parent = name.substringBeforeLast('/', "")
                while (parent.isNotEmpty()) {
                    check(parent !in links) { "Archive entry nested under a Wine link" }
                    parent = parent.substringBeforeLast('/', "")
                }
            }
            for ((name, target) in links) {
                val output = File(stage, name)
                check(!output.exists())
                check(output.parentFile?.let { it.mkdirs() || it.isDirectory } == true)
                Os.symlink(target,output.path)
            }
            val record = journal(ctx)
            for (key in roots) {
                val where = destination(ctx,key)
                check(!where.exists()) { "Music Stereo already has data for a restored category" }
                check(where.parentFile?.let { it.mkdirs() || it.isDirectory } == true)
            }
            val handle = record.startWrite()
            try {
                handle.write(roots.joinToString("\n").toByteArray(Charsets.UTF_8))
                record.finishWrite(handle)
            } catch (e: Exception) { record.failWrite(handle); throw e }
            for (key in roots) check(File(stage,key).renameTo(destination(ctx,key))) { "Could not restore local data" }
            LegacyMigrationGate.complete(ctx)
            record.delete()
            runCatching { cleanupStage(stage) }
            return count
        } catch (e: Exception) {
            recover(ctx)
            throw e
        }
    }
}
