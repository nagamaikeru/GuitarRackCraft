// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.update

import java.io.DataOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkDeltaTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun copiesRangesAndRejectsInvalidOffsets() {
        val base = folder.newFile("old.apk").apply { writeText("abcdefgh") }
        val expected = folder.newFile("expected.apk").apply { writeText("efg!!abc") }
        val patch = folder.newFile("update.delta")
        val restored = File(folder.root, "restored.apk")
        val oldHash = ApkDelta.sha256(base)
        val newHash = ApkDelta.sha256(expected)

        fun createPatch(offset: Long) {
            fun hashBytes(hash: String) = hash.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            DataOutputStream(GZIPOutputStream(patch.outputStream())).use {
                it.writeBytes("GRCAPK1\n"); it.write(hashBytes(oldHash)); it.write(hashBytes(newHash))
                it.writeLong(8); it.writeLong(8)
                it.writeByte('C'.code); it.writeLong(offset); it.writeLong(3)
                it.writeByte('L'.code); it.writeLong(2); it.writeBytes("!!")
                it.writeByte('C'.code); it.writeLong(0); it.writeLong(3)
                it.writeByte('E'.code)
            }
        }
        createPatch(4)
        ApkDelta.rebuild(base, patch, restored, oldHash, newHash, 8, {}, {})
        assertArrayEquals(expected.readBytes(), restored.readBytes())
        assertTrue(restored.delete())
        createPatch(7)
        try {
            ApkDelta.rebuild(base, patch, restored, oldHash, newHash, 8, {}, {})
            fail("Invalid copy accepted")
        } catch (_: IllegalArgumentException) {
            assertFalse(restored.exists())
        }
    }
}
