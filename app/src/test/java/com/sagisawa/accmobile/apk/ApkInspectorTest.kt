package com.sagisawa.accmobile.apk

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ApkInspectorTest {

    @Test
    fun rejectsInvalidAxmlHeader() {
        val caught = runCatching { ApkInspector.parseManifest(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)) }
        assertTrue(caught.isFailure)
    }

    @Test
    fun parsesMinimalManifestAttributes() {
        val strings = listOf("manifest", "package", "versionName", "com.dena.skyleap", "1.62.0", "uses-sdk", "minSdkVersion", "targetSdkVersion")
        val axml = buildMinimalAxml(strings)
        val info = ApkInspector.parseManifest(axml)
        assertTrue(info.packageName == "com.dena.skyleap")
        assertTrue(info.versionName == "1.62.0")
        assertTrue(info.minSdkVersion == 32)
        assertTrue(info.targetSdkVersion == 36)
        assertFalse(info.isSplit)
    }

    private fun buildMinimalAxml(strings: List<String>): ByteArray {
        val sp = buildStringPool(strings)
        val startManifest = buildStartTag(
            nameIdx = 0,
            attrs = listOf(
                Triple(1, 3, 3), // package = com.dena.skyleap (TYPE_STRING = 0x03)
                Triple(2, 4, 4)  // versionName = 1.62.0
            )
        )
        val startSdk = buildStartTag(
            nameIdx = 5,
            attrs = listOf(
                Triple(6, -1, 32), // minSdkVersion = 32 (TYPE_INT_DEC = 0x10)
                Triple(7, -1, 36)  // targetSdkVersion = 36
            ),
            valTypes = listOf(0x10, 0x10)
        )
        val total = 8 + sp.size + startManifest.size + startSdk.size
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x00080003)
            putInt(total)
            put(sp)
            put(startManifest)
            put(startSdk)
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
            putInt(0) // UTF-16
            putInt(stringsStart)
            putInt(0)
            offsets.forEach { putInt(it) }
            put(stringsData)
        }.array()
    }

    private fun buildStartTag(
        nameIdx: Int,
        attrs: List<Triple<Int, Int, Int>>,
        valTypes: List<Int> = List(attrs.size) { 0x03 }
    ): ByteArray {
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
            attrs.forEachIndexed { idx, (n, raw, data) ->
                putInt(-1)
                putInt(n)
                putInt(raw)
                putShort(8)
                put(0)
                put(valTypes[idx].toByte())
                putInt(data)
            }
        }.array()
    }
}
