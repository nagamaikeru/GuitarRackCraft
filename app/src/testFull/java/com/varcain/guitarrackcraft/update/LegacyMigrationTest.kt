// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.update

import org.junit.Assert.*
import org.junit.Test

class LegacyMigrationTest {
    @Test fun acceptsUserDataOnly() {
        assertTrue(LegacyMigration.valid("files/hrtf_sofa/test.sofa"))
        assertTrue(LegacyMigration.valid("files/wineprefix_vplugin/drive_c/program.exe"))
        assertTrue(LegacyMigration.valid("shared_prefs/music.xml"))
        assertFalse(LegacyMigration.valid("shared_prefs/tone3000_prefs.xml"))
        assertFalse(LegacyMigration.valid("files/wineprefix_vplugin/../../bad"))
        assertFalse(LegacyMigration.valid("files/music-update/ready/update.apk"))
    }
    @Test fun confinesWineLinksApartFromStandardZDrive() {
        assertTrue(LegacyMigration.validLink("files/wineprefix_vplugin/dosdevices/c:", "../drive_c"))
        assertTrue(LegacyMigration.validLink("files/wineprefix_vplugin/dosdevices/z:", "/"))
        assertFalse(LegacyMigration.validLink("files/wineprefix_vplugin/dosdevices/q:", "/"))
        assertFalse(LegacyMigration.validLink("files/wineprefix_vplugin/dosdevices/c:", "../../../../etc"))
        assertFalse(LegacyMigration.validLink("files/wineprefix_vplugin", "wineprefix"))
    }
}
