// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

internal data class SourceAppChoice(val packageName: String,val label: String)

internal fun orderSourceApps(apps: List<SourceAppChoice>,favorites: Set<String>): List<SourceAppChoice> =
    apps.distinctBy { it.packageName }.sortedWith(compareBy<SourceAppChoice>(
        { it.packageName !in favorites }, { it.label.lowercase() }, { it.packageName }))

internal fun sourceAppSelectionIndex(apps: List<SourceAppChoice>,preferred: String): Int =
    if(apps.isEmpty()) -1 else apps.indexOfFirst { it.packageName==preferred }.coerceAtLeast(0)
