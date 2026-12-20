// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

internal object MusicUpdates {
    private const val REPO = "nagamaikeru/GuitarRackCraft"
    private const val MANIFEST = "music-update.json"
    private const val MAX_APK = 2_147_483_647L
    private val sha = Regex("[0-9a-f]{64}")
    private val asset = Regex("[A-Za-z0-9._-]{1,120}")
    private val tag = Regex("music-v[A-Za-z0-9._+-]{1,80}")
    private val http = OkHttpClient.Builder().followSslRedirects(false).build()

    data class Asset(val name: String, val bytes: Long, val sha256: String)
    data class Patch(val base: String, val asset: Asset, val baseCode: Long? = null)
    data class Release(val tag: String, val name: String, val code: Long, val certificate: String,
                       val notes: String, val full: Asset, val patches: List<Patch>)
    data class Plan(val release: Release, val installedApk: File, val patch: Patch?,
                    val installedCode: Long, val installedName: String, val installedHash: String?,
                    val reason: String) {
        fun diagnostic(): String = buildString {
            appendLine("Installed: $installedName (code $installedCode)")
            appendLine("Target: ${release.name} (code ${release.code})")
            appendLine(reason)
            if (installedHash != null) appendLine("Installed APK SHA-256: $installedHash")
            if (release.patches.isNotEmpty()) {
                appendLine("Available delta bases:")
                release.patches.forEach { appendLine("${it.baseCode ?: it.asset.name}: ${it.base}") }
            }
        }.trimEnd()
    }
    class BadAsset(message: String) : IOException(message)
    class DeltaFailed(cause: Exception) : IOException("Delta verification or reconstruction failed", cause)

    class Transfer {
        private val paused = AtomicBoolean()
        @Volatile private var call: Call? = null
        fun cancel() { paused.set(true); call?.cancel() }
        fun check() { if (paused.get()) throw CancellationException() }
        fun <T> request(request: Request, use: (okhttp3.Response) -> T): T {
            val next = http.newCall(request)
            call = next
            try {
                check()
                return next.execute().use { use(it) }
            } finally { call = null }
        }
    }

    private fun url(tag: String, file: String): String {
        require(this.tag.matches(tag) && asset.matches(file) && file !in listOf(".", ".."))
        return "https://github.com/$REPO/releases/download/$tag/$file"
    }
    private fun request(url: String) = Request.Builder().url(url).header("User-Agent", "GuitarRackCraft-Update")
        .header("Accept-Encoding", "identity")
    private fun smallJson(url: String, transfer: Transfer, limit: Int): String =
        transfer.request(request(url).build()) { res ->
            check(res.isSuccessful) { "GitHub returned HTTP ${res.code}" }
            val source = requireNotNull(res.body).source()
            require(!source.request(limit.toLong()+1)) { "GitHub metadata exceeds size limit" }
            source.readUtf8()
        }
    private fun JSONObject.readAsset(): Asset {
        val name = getString("name")
        val bytes = getLong("bytes")
        val hash = getString("sha256")
        require(asset.matches(name) && name !in listOf(".", "..") && bytes in 1..MAX_APK && sha.matches(hash))
        return Asset(name, bytes, hash)
    }

    private fun PackageInfo.code(): Long = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
    @Suppress("DEPRECATION")
    private fun PackageInfo.certs(): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else this.signatures
        return signatures.orEmpty().map {
            with(ApkDelta) { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hex() }
        }.toSet()
    }
    private val signatureFlag get() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES
    fun installedVersion(ctx: Context) = ctx.packageManager.getPackageInfo(ctx.packageName, 0).code()
    fun find(ctx: Context, transfer: Transfer): Plan? {
        val installed = ctx.packageManager.getPackageInfo(ctx.packageName, signatureFlag)
        var release: Release? = null
        pages@ for (page in 1..3) {
            val list = JSONArray(smallJson("https://api.github.com/repos/$REPO/releases?per_page=20&page=$page", transfer, 2_000_000))
            for (i in 0 until list.length()) {
                val item = list.getJSONObject(i)
                val selected = item.getString("tag_name")
                if (!tag.matches(selected) || item.optBoolean("draft")) continue
                val assets = item.getJSONArray("assets")
                if ((0 until assets.length()).none { assets.getJSONObject(it).getString("name") == MANIFEST }) continue
                val data = JSONObject(smallJson(url(selected, MANIFEST), transfer, 65536))
                require(data.getInt("schema") == 1 && data.getString("package") == ctx.packageName)
                val code = data.getLong("versionCode")
                val signer = data.getString("signerSha256")
                require(code in 1..2_100_000_000L && sha.matches(signer))
                val full = data.getJSONObject("full").readAsset()
                val patches = data.getJSONArray("deltas")
                val options = (0 until patches.length()).map { index ->
                    val row = patches.getJSONObject(index)
                    val base = row.getString("baseSha256")
                    require(sha.matches(base))
                    Patch(base, row.readAsset(), row.optLong("baseVersionCode", -1).takeIf { it > 0 })
                }.filter { it.asset.bytes < full.bytes }
                release = Release(selected, data.getString("versionName"), code, signer,
                    item.optString("body").take(8000), full, options)
                break@pages
            }
            if (list.length() < 20) break
        }
        val latest = release ?: error("No signed Music Stereo release has been published")
        if (latest.code <= installed.code()) return null
        require(installed.certs() == setOf(latest.certificate)) {
            "The installed APK uses a different signing key. Android requires the same key to preserve app data."
        }
        val base = File(ctx.applicationInfo.sourceDir)
        val split = !ctx.applicationInfo.splitSourceDirs.isNullOrEmpty()
        val hash = if (latest.patches.isNotEmpty() && !split)
            ApkDelta.sha256(base, transfer::check) else null
        val patch = latest.patches.filter { it.base == hash }.minByOrNull { it.asset.bytes }
        val reason = when {
            patch != null -> "Delta available: installed APK matches exactly."
            latest.patches.isEmpty() -> "Full APK required: no delta published."
            split -> "Full APK required: installed package has split APKs."
            latest.patches.all { it.baseCode != null && it.baseCode != installed.code() } ->
                "Full APK required: no delta for installed version."
            else -> "Full APK required: installed APK SHA-256 does not match a published delta base."
        }
        val plan = Plan(latest, base, patch, installed.code(), installed.versionName ?: "unknown", hash, reason)
        android.util.Log.i("GRC-Update", plan.diagnostic())
        return plan
    }

    private fun download(release: Release, file: Asset, destination: File, transfer: Transfer, progress: (Long) -> Unit) {
        if (destination.length() > file.bytes) destination.delete()
        val offset = destination.length()
        if (offset < file.bytes) {
            val req = request(url(release.tag, file.name)).apply {
                if (offset > 0) header("Range", "bytes=$offset-")
            }.build()
            transfer.request(req) { res ->
                val append = offset > 0 && res.code == 206
                if (append) {
                    val range = res.header("Content-Range")
                    require(range == "bytes $offset-${file.bytes-1}/${file.bytes}") { "Unexpected download range" }
                } else check(res.code == 200) { "Download failed (HTTP ${res.code})" }
                var total = if (append) offset else 0L
                val body = requireNotNull(res.body)
                val declared = body.contentLength()
                if (declared >= 0 && declared != file.bytes - total) throw BadAsset("Incorrect download size")
                java.io.FileOutputStream(destination, append).buffered().use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            transfer.check()
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count > file.bytes - total) throw BadAsset("Download exceeds manifest size")
                            out.write(buffer, 0, count)
                            total += count
                            progress(total)
                        }
                    }
                }
                if (total != file.bytes) throw IOException("Download incomplete. Resume to continue.")
            }
        }
        if (ApkDelta.sha256(destination, transfer::check) != file.sha256) {
            destination.delete()
            throw BadAsset("Download SHA-256 mismatch")
        }
    }

    fun directory(ctx: Context) = File(ctx.filesDir, "music-update")
    fun cleanup(ctx: Context) {
        val version = installedVersion(ctx)
        File(directory(ctx), "ready").listFiles()?.forEach { file ->
            val readyVersion = file.name.removePrefix("music-").removeSuffix(".apk").toLongOrNull()
            if (readyVersion != null && readyVersion <= version) file.delete()
        }
    }

    fun prepare(ctx: Context, plan: Plan, full: Boolean, transfer: Transfer,
                progress: (String, Long, Long) -> Unit): File {
        val root = directory(ctx).apply { mkdirs() }
        val readyDir = File(root, "ready").apply { mkdirs() }
        val release = plan.release
        val patch = if (full) null else plan.patch
        val download = patch?.asset ?: release.full
        val temp = File(root, "${download.sha256}.part")
        val reconstructed = File(root, "rebuild.apk")
        val finalApk = File(readyDir, "music-${release.code}.apk")
        if (finalApk.isFile && ApkDelta.sha256(finalApk, transfer::check) == release.full.sha256) {
            verify(ctx, release, finalApk)
            return finalApk
        }
        finalApk.delete()
        // Only retain the current plan's partial file. Leave verified files in ready/
        // available for installer retries until a successful update or explicit cleanup.
        root.listFiles()?.filter { it.extension == "part" && it != temp }?.forEach { it.delete() }
        reconstructed.delete()
        val needed = download.bytes - temp.length().coerceIn(0, download.bytes) +
            (if (patch == null) 0 else release.full.bytes) + 16 * 1024 * 1024
        check(root.usableSpace >= needed) { "Not enough storage to download and restore this update" }
        var verifyingOrRestoring = false
        try {
            download(release, download, temp, transfer) { progress("Downloading", it, download.bytes) }
            verifyingOrRestoring = true
            if (patch != null) {
                ApkDelta.rebuild(plan.installedApk, temp, reconstructed, patch.base, release.full.sha256,
                    release.full.bytes, transfer::check) { progress("Restoring", it, release.full.bytes) }
            } else check(temp.renameTo(reconstructed)) { "Could not stage APK for verification" }
            progress("Verifying APK", 0, 1)
            verify(ctx, release, reconstructed)
            transfer.check()
            check(reconstructed.renameTo(finalApk)) { "Could not stage the verified APK" }
            if (patch != null) temp.delete()
            return finalApk
        } catch (e: Exception) {
            transfer.check()
            if (e is BadAsset || e is IllegalArgumentException || e is IllegalStateException) temp.delete()
            if (patch != null && (e is BadAsset || e !is IOException || verifyingOrRestoring)) {
                temp.delete()
                throw DeltaFailed(e)
            }
            throw e
        } finally { reconstructed.delete() }
    }

    private fun verify(ctx: Context, release: Release, apk: File) {
        val manager = ctx.packageManager
        val archive = requireNotNull(manager.getPackageArchiveInfo(apk.absolutePath, signatureFlag)) { "Invalid APK" }
        val installed = manager.getPackageInfo(ctx.packageName, signatureFlag)
        require(archive.packageName == installed.packageName && archive.code() == release.code && release.code > installed.code())
        require(archive.certs() == installed.certs() && archive.certs() == setOf(release.certificate)) {
            "APK signing certificate mismatch"
        }
    }
}
