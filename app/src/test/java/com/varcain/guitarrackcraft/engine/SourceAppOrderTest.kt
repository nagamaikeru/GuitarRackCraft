// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import org.junit.Assert.*
import org.junit.Test

class SourceAppOrderTest {
    private val apps=listOf(SourceAppChoice("rvx","RVX App"),SourceAppChoice("apple","Apple Music"),
        SourceAppChoice("browser","Browser"),SourceAppChoice("duplicate","Apple Music"))

    @Test fun favoritesFirstAndAlphabeticalWithinGroups() {
        assertEquals(listOf("browser","rvx","apple","duplicate"),
            orderSourceApps(apps,setOf("rvx","browser")).map { it.packageName })
        assertEquals(listOf("apple","duplicate","browser","rvx"),
            orderSourceApps(apps,emptySet()).map { it.packageName })
    }

    @Test fun reorderPreservesSelectedPackageNotPosition() {
        val ordered=orderSourceApps(apps,setOf("rvx"))
        assertEquals("browser",ordered[sourceAppSelectionIndex(ordered,"browser")].packageName)
        val unpinned=orderSourceApps(apps,emptySet())
        assertEquals("rvx",unpinned[sourceAppSelectionIndex(unpinned,"rvx")].packageName)
    }

    @Test fun removedAppAndEmptyListAreHandled() {
        val ordered=orderSourceApps(apps,setOf("uninstalled"))
        assertEquals(0,sourceAppSelectionIndex(ordered,"uninstalled"))
        assertEquals(-1,sourceAppSelectionIndex(emptyList(),"rvx"))
        assertEquals(apps.size,orderSourceApps(apps+apps.first(),emptySet()).size)
    }
}
