// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

internal interface MusicCapture {
    var routeAvailable: Boolean
    val monitoring: Boolean
    fun start()
    fun close()
    fun confirmOriginalSilent(): Boolean
    fun reportOriginalAudible(): Boolean
}
