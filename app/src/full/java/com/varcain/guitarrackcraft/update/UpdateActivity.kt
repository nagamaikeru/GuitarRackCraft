// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.update

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.format.Formatter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.Executors

class UpdateActivity : Activity() {
    private lateinit var layout: LinearLayout
    private lateinit var details: TextView
    private lateinit var status: TextView
    private lateinit var bar: ProgressBar
    private lateinit var check: Button
    private lateinit var download: Button
    private lateinit var pause: Button
    private lateinit var install: Button
    private var transfer: MusicUpdates.Transfer? = null
    private var plan: MusicUpdates.Plan? = null
    private var useFull = false
    private var ready: File? = null
    private var installing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Check for Updates"
        layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (resources.displayMetrics.density * 16).toInt()
            setPadding(padding, padding, padding, padding)
        }
        status = TextView(this).also(layout::addView)
        details = TextView(this).apply { setTextIsSelectable(true) }.also(layout::addView)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        layout.addView(bar)
        check = button("Check for Updates") { search() }
        download = button("Download") { fetch() }
        pause = button("Pause download") { transfer?.cancel() }
        install = button("Install update") { install() }
        button("Delete downloaded updates") {
            if (transfer == null && !installing) work("Deleting downloaded updates") { _, _ ->
                val directory = MusicUpdates.directory(this)
                // This dedicated private directory holds only updater files.
                directory.listFiles()?.forEach { it.deleteRecursively() }
                runOnUiThread { ready = null; status.text = "Downloaded updates removed" }
            }
        }
        setContentView(ScrollView(this).apply { addView(layout) })
        controls()
        search()
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { action() }
        this@UpdateActivity.layout.addView(this)
    }
    private fun controls() {
        check.isEnabled = transfer == null
        download.isEnabled = transfer == null && plan != null && ready == null
        pause.isEnabled = transfer != null
        install.isEnabled = transfer == null && ready != null
        download.text = when {
            useFull || (plan != null && plan?.patch == null) -> "Download / resume full APK"
            plan?.patch != null -> "Download / resume delta"
            else -> "Download / resume"
        }
    }
    private fun search() {
        plan = null; ready = null; useFull = false
        details.text = ""
        work("Checking GitHub Releases") { task, _ ->
            MusicUpdates.cleanup(this)
            val found = MusicUpdates.find(this, task)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                plan = found
                // Always prefer a verified matching delta. A stale partial full APK
                // must not silently override it on the next check.
                useFull = false
                if (found == null) status.text = "This installation is up to date"
                else {
                    val release = found.release
                    val patch = found.patch?.asset.takeUnless { useFull }
                    status.text = "Version ${release.name} available"
                    details.text = buildString {
                        appendLine(if (patch == null) "Full APK · ${size(release.full.bytes)}"
                        else "Delta · ${size(patch.bytes)}  ·  Full APK ${size(release.full.bytes)}")
                        appendLine(found.diagnostic())
                        if (release.notes.isNotBlank()) append(release.notes)
                    }
                }
            }
        }
    }
    private fun fetch() {
        val selected = plan ?: return
        val full = useFull
        work("Preparing download") { task, progress ->
            try {
                val file = MusicUpdates.prepare(this, selected, full, task, progress)
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    ready = file; bar.progress = bar.max; status.text = "APK verified. Ready to install."
                }
            } catch (e: MusicUpdates.DeltaFailed) {
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    useFull = true
                    val cause = e.cause?.message ?: e.message ?: "unknown error"
                    android.util.Log.w("GRC-Update", "Delta failed: $cause", e)
                    status.text = "Delta failed: $cause. Tap Download full APK to continue, or Check for Updates to retry delta."
                    details.text = "Full APK fallback · ${size(selected.release.full.bytes)}\n" + selected.diagnostic()
                }
            }
        }
    }
    private fun size(bytes: Long) = Formatter.formatFileSize(this, bytes)
    private fun work(label: String, action: (MusicUpdates.Transfer, (String, Long, Long) -> Unit) -> Unit) {
        if (transfer != null) return
        val task = MusicUpdates.Transfer()
        transfer = task
        status.text = label
        bar.progress = 0
        controls()
        executor.execute {
            var last = 0L
            try {
                task.check()
                action(task) { phase, done, total ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - last >= 250 || done == total || done == 0L) {
                        last = now
                        runOnUiThread {
                            if (!isDestroyed && transfer === task) {
                                bar.progress = (done * bar.max / total).toInt()
                                status.text = if (total > 1) "$phase · ${size(done)} / ${size(total)}" else phase
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                val paused = runCatching { task.check() }.isFailure
                runOnUiThread {
                    if (!isDestroyed) status.text = if (paused) "Paused. Resume to continue." else e.message ?: "Update failed"
                }
            } finally {
                runOnUiThread {
                    if (!isDestroyed) { transfer = null; controls() }
                }
            }
        }
    }
    private fun install() {
        val apk = ready ?: return
        try {
            if (!packageManager.canRequestPackageInstalls()) {
                status.text = "Allow installs from this app, then tap Install update."
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                return
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
            startActivityForResult(Intent(Intent.ACTION_INSTALL_PACKAGE, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).putExtra(Intent.EXTRA_RETURN_RESULT, true), 41)
            installing = true
        } catch (_: android.content.ActivityNotFoundException) {
            status.text = "Android package installer is unavailable."
        }
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 41) {
            installing = false
            if (resultCode != RESULT_OK) status.text = "Installation cancelled or rejected. The verified APK is ready to retry."
        }
    }
    override fun onDestroy() {
        transfer?.cancel()
        super.onDestroy()
    }
    companion object {
        private val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "APK update").apply { priority = Thread.MIN_PRIORITY }
        }
    }
}
