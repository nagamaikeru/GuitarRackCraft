// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.content.Context
import com.varcain.guitarrackcraft.BuildConfig
import java.io.File

object LegacyMigrationGate {
    private fun marker(context: Context) = File(context.noBackupFilesDir,"migration-v1-finished")
    var onReady: (() -> Unit)? = null
    fun needsDecision(context: Context) =
        BuildConfig.HAS_VST_HOST && !BuildConfig.DEBUG && !marker(context).isFile

    fun complete(context: Context) {
        check(marker(context).createNewFile() || marker(context).isFile)
    }
    fun startDeferred() {
        val resume = onReady
        onReady = null
        resume?.invoke()
    }
}
