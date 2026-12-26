package com.sagisawa.accmobile.apk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PackageUnwrapperTest {

    @Test
    fun deduplicatesCollidingSanitizedSplitNames() {
        val tempDir = Files.createTempDirectory("acc_unwrap_test").toFile()
        try {
            val baseOrigin = createMiniApk(tempDir.resolve("orig_base.apk"), splitName = null)
            val splitAOrigin = createMiniApk(tempDir.resolve("orig_a.apk"), splitName = "config.arm")
            val splitBOrigin = createMiniApk(tempDir.resolve("orig_b.apk"), splitName = "config_arm")

            val patchedBase = wrapAsPatched(tempDir.resolve("patched_base.apk"), baseOrigin, splitName = null)
            val patchedA = wrapAsPatched(tempDir.resolve("patched_a.apk"), splitAOrigin, splitName = "config.arm")
            val patchedB = wrapAsPatched(tempDir.resolve("patched_b.apk"), splitBOrigin, splitName = "config_arm")

            val result = PackageUnwrapper.unwrapIfNeeded(
                apkFiles = listOf(patchedBase, patchedA, patchedB),
                workDir = tempDir.resolve("work"),
                onLog = {}
            )

            assertEquals(3, result.size)
            assertEquals(3, result.map { it.name }.toSet().size)
            assertTrue(result.all { it.isFile && it.length() > 0L })
            assertEquals(
                listOf("base.apk", "split_config_arm.apk", "split_config_arm_1.apk"),
                result.map { it.name }
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun createMiniApk(target: File, splitName: String?): File {
        ZipOutputStream(target.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(buildManifestAxml(splitName))
            zip.closeEntry()
        }
        return target
    }

    private fun wrapAsPatched(target: File, origin: File, splitName: String?): File {
        ZipOutputStream(target.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(buildManifestAxml(splitName))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("assets/lspatch/origin.apk"))
            zip.write(origin.readBytes())
            zip.closeEntry()
        }
        return target
    }

    private fun buildManifestAxml(splitName: String?): ByteArray {
        val strings = mutableListOf("manifest", "package", "com.example.test", "versionName", "1.0")
        val attrs = mutableListOf(
            Triple(1, 2, 2),
            Triple(3, 4, 4)
        )
        if (splitName != null) {
            strings.add("split")
            strings.add(splitName)
            attrs.add(Triple(5, 6, 6))
        }
        val sp = buildStringPool(strings)
        val startManifest = buildStartTag(nameIdx = 0, attrs = attrs)
        val total = 8 + sp.size + startManifest.size
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x00080003)
            putInt(total)
            put(sp)
            put(startManifest)
        }.array()
    }

    private fun buildStringPool(strings: List<String>): ByteArray {
        val strBuf = ByteArrayOutputStream()
        val offsets = IntArray(strings.size)
        strings.forEachIndexed { idx, s ->
            offsets[idx] = strBuf.size()
            val bytes = s.toByteArray(Charsets.UTF_16LE)
            val lenBytes = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(s.length.toShort()).array()
            strBuf.write(lenBytes)
            strBuf.write(bytes)
            strBuf.write(byteArrayOf(0, 0))
        }
        while (strBuf.size() % 4 != 0) strBuf.write(0)
        val stringsData = strBuf.toByteArray()
        val stringsStart = 28 + offsets.size * 4
        val chunkSize = stringsStart + stringsData.size
        return ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x001C0001)
            putInt(chunkSize)
            putInt(strings.size)
            putInt(0)
            putInt(0)
            putInt(stringsStart)
            putInt(0)
            offsets.forEach { putInt(it) }
            put(stringsData)
        }.array()
    }

    private fun buildStartTag(nameIdx: Int, attrs: List<Triple<Int, Int, Int>>): ByteArray {
        val chunkSize = 36 + attrs.size * 20
        return ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x00100102)
            putInt(chunkSize)
            putInt(1)
            putInt(-1)
            putInt(-1)
            putInt(nameIdx)
            putShort(0x0014)
            putShort(0x0014)
            putShort(attrs.size.toShort())
            putShort(0)
            putShort(0)
            putShort(0)
            attrs.forEach { (n, raw, data) ->
                putInt(-1)
                putInt(n)
                putInt(raw)
                putShort(8)
                put(0)
                put(0x03)
                putInt(data)
            }
        }.array()
    }
}
