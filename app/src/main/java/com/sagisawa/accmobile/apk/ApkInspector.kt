package com.sagisawa.accmobile.apk

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

data class ManifestInfo(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val minSdkVersion: Int,
    val targetSdkVersion: Int,
    val splitName: String,
    val isSplit: Boolean
)

data class PackageInspection(
    val packageName: String,
    val versionName: String,
    val minSdkVersion: Int,
    val targetSdkVersion: Int,
    val isSplit: Boolean,
    val totalApks: Int,
    val isAlreadyPatched: Boolean,
    val isSystemWebView: Boolean,
    val unsupportedReason: String?,
    val hasXposedMeta: Boolean,
    val unsupportedBrand: String? = null,
    val unsupportedEngine: String? = null
)

class ModuleValidationException(
    val reason: Reason,
    val detail: String = "",
    message: String
) : IllegalArgumentException(message) {
    enum class Reason {
        MISSING_OR_EMPTY,
        HOST_APP_SELECTED,
        PACKAGE_MISMATCH,
        MISSING_XPOSED_META
    }
}

/**
 * Pure-Kotlin binary AndroidManifest.xml (AXML) and APK inspector.
 * Keeps target validation identical to GBF-Accelerator's PC patcher.
 */
object ApkInspector {

    private const val MAX_MANIFEST_BYTES = 10 * 1024 * 1024
    private const val MAX_STRING_POOL_COUNT = 100_000
    private const val AXML_MAGIC = 0x00080003
    private const val RES_STRING_POOL_TYPE = 0x001C0001
    private const val RES_XML_START_ELEMENT_TYPE = 0x00100102

    private val standaloneEngines = listOf(
        "libmonochrome" to "Chromium (Monochrome)",
        "libchrome.so" to "Chromium",
        "libkiwi.so" to "Chromium (Kiwi)",
        "libbrave.so" to "Chromium (Brave)",
        "libmsedge.so" to "Chromium (Edge)",
        "libedge.so" to "Chromium (Edge)",
        "libxul.so" to "Gecko (Firefox)",
        "libgeckoview.so" to "Gecko (Firefox)"
    )

    private val standalonePackages = mapOf(
        "com.android.chrome" to "Google Chrome",
        "com.chrome.beta" to "Chrome Beta",
        "com.chrome.dev" to "Chrome Dev",
        "com.chrome.canary" to "Chrome Canary",
        "com.kiwibrowser.browser" to "Kiwi Browser",
        "com.brave.browser" to "Brave Browser",
        "com.microsoft.emmx" to "Microsoft Edge",
        "com.sec.android.app.sbrowser" to "Samsung Internet",
        "org.mozilla.firefox" to "Firefox",
        "org.mozilla.fenix" to "Firefox Fenix",
        "org.mozilla.focus" to "Firefox Focus",
        "org.torproject.torbrowser" to "Tor Browser",
        "com.opera.browser" to "Opera",
        "com.opera.mini.native" to "Opera Mini",
        "com.opera.touch" to "Opera Touch",
        "com.opera.gx" to "Opera GX",
        "com.yandex.browser" to "Yandex Browser"
    )

    const val EXPECTED_MODULE_PACKAGE = "com.sagisawa.gbfaccelerator.xposed"
    const val HOST_APP_PACKAGE = "com.sagisawa.gbfaccelerator"

    fun parseManifest(data: ByteArray): ManifestInfo {
        require(data.size >= 8) { "Data too short for AXML header" }
        require(data.size <= MAX_MANIFEST_BYTES) { "AndroidManifest.xml exceeds maximum size limit" }

        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buf.getInt(0)
        require(magic == AXML_MAGIC) { "Invalid AXML magic: 0x${magic.toUInt().toString(16)}" }

        var offset = 8
        var stringPool: List<String> = emptyList()

        while (offset + 8 <= data.size) {
            val chunkType = buf.getInt(offset)
            val chunkSize = buf.getInt(offset + 4)
            if (chunkSize < 8 || offset.toLong() + chunkSize.toLong() > data.size.toLong()) break
            if (chunkType == RES_STRING_POOL_TYPE) {
                stringPool = parseStringPool(data, offset, chunkSize)
                offset += chunkSize
                break
            }
            offset += chunkSize
        }

        require(stringPool.isNotEmpty()) { "AXML StringPool not found or empty" }

        var pkg = ""
        var verName = ""
        var verCode = 0L
        var minSdk = 0
        var targetSdk = 0
        var splitName = ""

        while (offset + 8 <= data.size) {
            val chunkType = buf.getInt(offset)
            val chunkSize = buf.getInt(offset + 4)
            if (chunkSize < 8 || offset.toLong() + chunkSize.toLong() > data.size.toLong()) break

            if (chunkType == RES_XML_START_ELEMENT_TYPE && chunkSize >= 36) {
                val nameIdx = buf.getInt(offset + 20)
                val attrCount = buf.getShort(offset + 28).toInt() and 0xFFFF
                val tag = stringPool.getOrNull(nameIdx).orEmpty()

                if (tag == "manifest" || tag == "uses-sdk") {
                    var attrOffset = offset + 36
                    val chunkEnd = offset + chunkSize
                    for (i in 0 until attrCount) {
                        if (attrOffset + 20 > chunkEnd) break
                        val attrNameIdx = buf.getInt(attrOffset + 4)
                        val attrRawValIdx = buf.getInt(attrOffset + 8)
                        val valType = data[attrOffset + 15].toInt() and 0xFF
                        val valData = buf.getInt(attrOffset + 16)
                        val attrName = stringPool.getOrNull(attrNameIdx).orEmpty()

                        if (tag == "manifest") {
                            val strVal = stringPool.getOrNull(attrRawValIdx)
                                ?: if (valType == 0x03) stringPool.getOrNull(valData).orEmpty() else ""
                            when (attrName) {
                                "package" -> pkg = strVal
                                "versionName" -> verName = strVal
                                "versionCode" -> if (valType == 0x10 || valType == 0x11) verCode = valData.toLong() and 0xFFFFFFFFL
                                "split" -> splitName = strVal
                            }
                        } else if (tag == "uses-sdk") {
                            when (attrName) {
                                "minSdkVersion" -> if (valType == 0x10 || valType == 0x11) minSdk = valData
                                "targetSdkVersion" -> if (valType == 0x10 || valType == 0x11) targetSdk = valData
                            }
                        }
                        attrOffset += 20
                    }
                }
            }
            offset += chunkSize
        }

        return ManifestInfo(
            packageName = pkg,
            versionName = verName,
            versionCode = verCode,
            minSdkVersion = minSdk,
            targetSdkVersion = targetSdk,
            splitName = splitName,
            isSplit = splitName.isNotEmpty()
        )
    }

    private fun parseStringPool(data: ByteArray, offset: Int, chunkSize: Int): List<String> {
        if (chunkSize < 28) return emptyList()
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val stringCount = buf.getInt(offset + 8)
        if (stringCount <= 0 || stringCount > MAX_STRING_POOL_COUNT) return emptyList()
        val flags = buf.getInt(offset + 16)
        val stringsStart = buf.getInt(offset + 20)
        val isUtf8 = (flags and (1 shl 8)) != 0
        val chunkEnd = offset + chunkSize
        val base = offset + stringsStart
        if (base < offset || base > chunkEnd) return emptyList()

        val result = ArrayList<String>(stringCount)
        val offsetsStart = offset + 28
        for (i in 0 until stringCount) {
            if (offsetsStart + i * 4 + 4 > chunkEnd) break
            val rel = buf.getInt(offsetsStart + i * 4)
            var p = base + rel
            if (p < base || p >= chunkEnd) {
                result.add("")
                continue
            }
            if (isUtf8) {
                p = skipLength8(data, p, chunkEnd)
                p = skipLength8(data, p, chunkEnd)
                if (p >= chunkEnd) {
                    result.add("")
                    continue
                }
                var end = p
                while (end < chunkEnd && data[end] != 0.toByte()) end++
                result.add(String(data, p, end - p, Charsets.UTF_8))
            } else {
                if (p + 2 > chunkEnd) {
                    result.add("")
                    continue
                }
                val u16Len = ((data[p].toInt() and 0xFF) or ((data[p + 1].toInt() and 0xFF) shl 8))
                val charCount = if ((u16Len and 0x8000) != 0 && p + 4 <= chunkEnd) {
                    val low = ((data[p + 2].toInt() and 0xFF) or ((data[p + 3].toInt() and 0xFF) shl 8))
                    p += 4
                    ((u16Len and 0x7FFF) shl 16) or low
                } else {
                    p += 2
                    u16Len
                }
                val byteCount = charCount * 2
                if (byteCount < 0 || p + byteCount > chunkEnd) {
                    result.add("")
                } else {
                    result.add(String(data, p, byteCount, Charsets.UTF_16LE))
                }
            }
        }
        return result
    }

    private fun skipLength8(data: ByteArray, pos: Int, end: Int): Int {
        if (pos >= end) return end
        val first = data[pos].toInt() and 0xFF
        return if ((first and 0x80) != 0 && pos + 1 < end) pos + 2 else pos + 1
    }

    fun readManifestFromApk(apkFile: File): ManifestInfo {
        ZipFile(apkFile).use { zip ->
            val entry = zip.getEntry("AndroidManifest.xml")
                ?: throw IllegalArgumentException("AndroidManifest.xml missing in ${apkFile.name}")
            zip.getInputStream(entry).use { input ->
                val bytes = input.readNBytesCompat(MAX_MANIFEST_BYTES + 1)
                require(bytes.size <= MAX_MANIFEST_BYTES) { "AndroidManifest.xml exceeds limit in ${apkFile.name}" }
                return parseManifest(bytes)
            }
        }
    }

    fun inspectApks(apkFiles: List<File>): PackageInspection {
        require(apkFiles.isNotEmpty()) { "No APK files provided" }
        var baseManifest: ManifestInfo? = null
        var hasOrigin = false
        var hasXposedMeta = false
        var unsupportedEngine: String? = null

        for (file in apkFiles) {
            val manifest = readManifestFromApk(file)
            if (!manifest.isSplit && baseManifest == null) {
                baseManifest = manifest
            }
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name
                    if (name == "assets/lspatch/origin.apk") hasOrigin = true
                    if (name == "META-INF/xposed/java_init.list" || name == "META-INF/xposed/module.prop") {
                        hasXposedMeta = true
                    }
                    if (unsupportedEngine == null) {
                        val lower = name.lowercase()
                        for ((pattern, engine) in standaloneEngines) {
                            if (lower.contains(pattern)) {
                                unsupportedEngine = engine
                                break
                            }
                        }
                    }
                }
            }
        }

        val info = baseManifest ?: readManifestFromApk(apkFiles.first())
        val standaloneBrand = standalonePackages[info.packageName]
        val unsupportedReason = when {
            standaloneBrand != null -> "Detected $standaloneBrand using a standalone browser engine. Only Android System WebView browsers are supported."
            unsupportedEngine != null -> "Detected standalone browser engine ($unsupportedEngine). Only Android System WebView browsers are supported."
            else -> null
        }

        return PackageInspection(
            packageName = info.packageName,
            versionName = info.versionName.ifEmpty { "unknown" },
            minSdkVersion = info.minSdkVersion,
            targetSdkVersion = info.targetSdkVersion,
            isSplit = apkFiles.size > 1 || info.isSplit,
            totalApks = apkFiles.size,
            isAlreadyPatched = hasOrigin,
            isSystemWebView = unsupportedReason == null,
            unsupportedReason = unsupportedReason,
            hasXposedMeta = hasXposedMeta,
            unsupportedBrand = standaloneBrand,
            unsupportedEngine = if (standaloneBrand == null) unsupportedEngine else null
        )
    }

    fun validateModuleApk(apkFile: File): ManifestInfo {
        if (!apkFile.isFile || apkFile.length() == 0L) {
            throw ModuleValidationException(
                ModuleValidationException.Reason.MISSING_OR_EMPTY,
                message = "Module APK is missing or empty"
            )
        }
        var hasXposedMeta = false
        ZipFile(apkFile).use { zip ->
            if (zip.getEntry("META-INF/xposed/java_init.list") != null ||
                zip.getEntry("META-INF/xposed/module.prop") != null
            ) {
                hasXposedMeta = true
            }
        }
        val manifest = readManifestFromApk(apkFile)
        if (manifest.packageName == HOST_APP_PACKAGE) {
            throw ModuleValidationException(
                ModuleValidationException.Reason.HOST_APP_SELECTED,
                detail = manifest.packageName,
                message = "Selected host app ($HOST_APP_PACKAGE). Choose the standalone Xposed module APK ($EXPECTED_MODULE_PACKAGE)."
            )
        }
        if (manifest.packageName != EXPECTED_MODULE_PACKAGE) {
            throw ModuleValidationException(
                ModuleValidationException.Reason.PACKAGE_MISMATCH,
                detail = manifest.packageName,
                message = "Module package mismatch: ${manifest.packageName} (expected $EXPECTED_MODULE_PACKAGE)"
            )
        }
        if (!hasXposedMeta) {
            throw ModuleValidationException(
                ModuleValidationException.Reason.MISSING_XPOSED_META,
                message = "Module APK is missing Xposed metadata (META-INF/xposed/)"
            )
        }
        return manifest
    }

    private fun java.io.InputStream.readNBytesCompat(maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < maxBytes) {
            val n = read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }
}
