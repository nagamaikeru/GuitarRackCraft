// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.update

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.varcain.guitarrackcraft.engine.LegacyMigrationGate
import java.util.concurrent.Executors

class MigrationActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var restoreButton: Button
    private lateinit var skip: Button
    private var restoring = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!LegacyMigrationGate.needsDecision(this)) { done(); return }
        title = "Music Stereo Data Migration"
        val column = LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            val inset=(resources.displayMetrics.density*20).toInt()
            setPadding(inset,inset,inset,inset)
        }
        status = TextView(this).apply {
            text = "Restore a verified Music Stereo migration ZIP from your previous CI build before starting the app."
        }
        column.addView(status)
        restoreButton = Button(this).apply {
            text="Restore backup ZIP"
            setOnClickListener {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/zip"),10)
            }
        }
        skip = Button(this).apply {
            text="Continue with existing or empty data"
            setOnClickListener {
                android.app.AlertDialog.Builder(this@MigrationActivity)
                    .setMessage("Finish first-run setup without importing a backup?")
                    .setNegativeButton("Cancel",null)
                    .setPositiveButton("Continue") { _,_ ->
                        task {
                            LegacyMigration.recover(applicationContext)
                            LegacyMigrationGate.complete(applicationContext)
                        }
                    }.show()
            }
        }
        column.addView(restoreButton); column.addView(skip)
        setContentView(column)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode==10 && resultCode==RESULT_OK) {
            val uri=data?.data ?: return
            task { LegacyMigration.restore(applicationContext,uri) }
        }
    }
    private fun task(action: () -> Unit) {
        if(restoring) return
        restoring=true; restoreButton.isEnabled=false; skip.isEnabled=false
        status.text="Verifying and restoring data…"
        executor.execute {
            try {
                action()
                runOnUiThread { if(!isDestroyed) done() }
            } catch(e: Exception) {
                runOnUiThread {
                    if(!isDestroyed) {
                        restoring=false; restoreButton.isEnabled=true; skip.isEnabled=true
                        status.text="Restore stopped. ${e.message ?: "Check the ZIP and free storage."}"
                    }
                }
            }
        }
    }
    override fun onBackPressed() {
        if(!restoring) super.onBackPressed()
    }
    private fun done() {
        LegacyMigrationGate.startDeferred()
        setResult(RESULT_OK)
        finish()
    }
    companion object { private val executor=Executors.newSingleThreadExecutor() }
}
