package com.sagisawa.accmobile.apk

import java.io.File
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Bundles multiple split APKs into a single .apks archive using STORE method.
 */
object ApksBundler {

    fun writeApksArchive(apkFiles: List<File>, outputStream: OutputStream) {
        ZipOutputStream(outputStream.buffered()).use { zipOut ->
            val buf = ByteArray(64 * 1024)
            for (file in apkFiles) {
                val crc = CRC32()
                var size = 0L
                file.inputStream().buffered().use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        crc.update(buf, 0, n)
                        size += n
                    }
                }

                val entry = ZipEntry(file.name).apply {
                    method = ZipEntry.STORED
                    this.size = size
                    compressedSize = size
                    this.crc = crc.value
                }
                zipOut.putNextEntry(entry)
                file.inputStream().buffered().use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        zipOut.write(buf, 0, n)
                    }
                }
                zipOut.closeEntry()
            }
        }
    }
}
