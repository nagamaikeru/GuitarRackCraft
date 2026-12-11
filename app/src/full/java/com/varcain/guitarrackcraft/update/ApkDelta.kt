// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.update

import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

internal object ApkDelta {
    private const val BUFFER = 256 * 1024
    fun sha256(file: File, check: () -> Unit = {}): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER)
        file.inputStream().use { input ->
            while (true) {
                check()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().hex()
    }

    fun rebuild(base: File, patch: File, output: File, baseHash: String, targetHash: String,
                targetBytes: Long, check: () -> Unit, progress: (Long) -> Unit) {
        require(output.createNewFile()) { "Temporary APK already exists" }
        try {
            val buffer = ByteArray(BUFFER)
            val digest = MessageDigest.getInstance("SHA-256")
            DataInputStream(GZIPInputStream(patch.inputStream().buffered(), BUFFER)).use { instructions ->
                RandomAccessFile(base, "r").use { source ->
                    val magic = ByteArray(8).also(instructions::readFully)
                    val oldHash = ByteArray(32).also(instructions::readFully)
                    val newHash = ByteArray(32).also(instructions::readFully)
                    require(magic.contentEquals("GRCAPK1\n".toByteArray(Charsets.US_ASCII)) &&
                        oldHash.hex() == baseHash && newHash.hex() == targetHash) { "Patch does not match these APKs" }
                    require(instructions.readLong() == source.length() && instructions.readLong() == targetBytes)
                    output.outputStream().buffered(BUFFER).use { destination ->
                        var written = 0L
                        while (written < targetBytes) {
                            check()
                            val opcode = instructions.readUnsignedByte()
                            require(opcode == 'C'.code || opcode == 'L'.code) { "Invalid patch opcode" }
                            val copy = opcode == 'C'.code
                            val offset = if (copy) instructions.readLong() else 0L
                            var remaining = instructions.readLong()
                            require(remaining in 1..(targetBytes - written))
                            if (copy) {
                                require(offset in 0..source.length() && remaining <= source.length() - offset)
                                source.seek(offset)
                            }
                            while (remaining > 0) {
                                check()
                                val count = minOf(remaining, buffer.size.toLong()).toInt()
                                if (copy) source.readFully(buffer, 0, count)
                                else instructions.readFully(buffer, 0, count)
                                destination.write(buffer, 0, count)
                                digest.update(buffer, 0, count)
                                written += count
                                remaining -= count
                                progress(written)
                            }
                        }
                        require(instructions.readUnsignedByte() == 'E'.code && instructions.read() == -1)
                    }
                }
            }
            require(digest.digest().hex() == targetHash) { "Restored APK SHA-256 mismatch" }
        } catch (e: Exception) {
            output.delete()
            throw e
        }
    }

    fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
}
