// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

internal object LoopbackProtocol {
    const val MAX_BLOCK_BYTES=8192
    const val QUEUE_BLOCKS=16
    fun shellIdentity(processUid: Int, packageUid: Int, attributionUid: Int, attributionPackage: String?): Boolean =
        processUid==2000 && packageUid==processUid && attributionUid==processUid &&
            attributionPackage=="com.android.shell"
    fun isolatedUid(caller: Int, target: Int, packageCount: Int): Boolean =
        caller%100000>=10000 && target%100000>=10000 && caller!=target &&
            caller/100000==target/100000 && packageCount==1
    fun blockValid(bytes: Int, frameBytes: Int): Boolean =
        frameBytes in listOf(4,8) && bytes in frameBytes..MAX_BLOCK_BYTES && bytes%frameBytes==0
}
