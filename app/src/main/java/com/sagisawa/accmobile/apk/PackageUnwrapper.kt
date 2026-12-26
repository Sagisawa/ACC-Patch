package com.sagisawa.accmobile.apk

import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipFile

/**
 * Safely unwraps LSPatch-patched APKs by streaming out assets/lspatch/origin.apk
 * with size caps, single-layer nested patch rejection, and CRC-32 verification.
 */
object PackageUnwrapper {

    private const val ORIGIN_ENTRY = "assets/lspatch/origin.apk"
    private const val MAX_SINGLE_ENTRY_BYTES = 1024L * 1024L * 1024L // 1 GiB

    fun unwrapIfNeeded(apkFiles: List<File>, workDir: File, onLog: (String) -> Unit): List<File> {
        val anyPatched = apkFiles.any { hasOriginEntry(it) }
        if (!anyPatched) return apkFiles

        onLog("[*] 检测到已修补安装包，正在提取原始 APK...")
        val outDir = workDir.resolve("unwrapped").apply {
            deleteRecursively()
            mkdirs()
        }

        val extracted = mutableListOf<Pair<File, ManifestInfo>>()
        apkFiles.forEachIndexed { idx, src ->
            if (!hasOriginEntry(src)) {
                val dest = outDir.resolve("raw_$idx.apk")
                src.copyTo(dest, overwrite = true)
                extracted.add(dest to ApkInspector.readManifestFromApk(dest))
                return@forEachIndexed
            }

            val dest = outDir.resolve("origin_$idx.apk")
            extractOrigin(src, dest)
            require(!hasOriginEntry(dest)) {
                "检测到嵌套修补包 (${src.name})，已中止以避免异常"
            }
            extracted.add(dest to ApkInspector.readManifestFromApk(dest))
        }

        val baseIndex = extracted.indexOfFirst { !it.second.isSplit }.takeIf { it >= 0 } ?: 0
        val result = mutableListOf<File>()

        val baseFile = outDir.resolve("base.apk")
        extracted[baseIndex].first.renameTo(baseFile)
        result.add(baseFile)

        var splitIdx = 0
        extracted.forEachIndexed { idx, pair ->
            if (idx == baseIndex) return@forEachIndexed
            val safeName = sanitizeSplitName(pair.second.splitName).ifEmpty { "part_$splitIdx" }
            val splitFile = outDir.resolve("split_$safeName.apk")
            pair.first.renameTo(splitFile)
            result.add(splitFile)
            splitIdx++
        }

        onLog("[+] 已还原原始安装包（共 ${result.size} 个文件）")
        return result
    }

    private fun hasOriginEntry(apkFile: File): Boolean =
        runCatching { ZipFile(apkFile).use { it.getEntry(ORIGIN_ENTRY) != null } }.getOrDefault(false)

    private fun extractOrigin(srcApk: File, destApk: File) {
        ZipFile(srcApk).use { zip ->
            val entry = zip.getEntry(ORIGIN_ENTRY)
                ?: throw IllegalStateException("$ORIGIN_ENTRY not found in ${srcApk.name}")
            if (entry.size > MAX_SINGLE_ENTRY_BYTES) {
                throw IllegalStateException("$ORIGIN_ENTRY exceeds size limit in ${srcApk.name}")
            }
            val crc = CRC32()
            var copied = 0L
            val buf = ByteArray(64 * 1024)
            zip.getInputStream(entry).use { input ->
                FileOutputStream(destApk).use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        copied += n
                        if (copied > MAX_SINGLE_ENTRY_BYTES) {
                            destApk.delete()
                            throw IllegalStateException("$ORIGIN_ENTRY exceeded copy cap")
                        }
                        crc.update(buf, 0, n)
                        output.write(buf, 0, n)
                    }
                    output.fd.sync()
                }
            }
            if (copied == 0L || (entry.size > 0L && copied != entry.size)) {
                destApk.delete()
                throw IllegalStateException("Extracted size mismatch for ${srcApk.name}")
            }
            if (entry.crc != -1L && entry.crc != 0L && crc.value != entry.crc) {
                destApk.delete()
                throw IllegalStateException("CRC-32 mismatch for ${srcApk.name}")
            }
        }
    }

    private fun sanitizeSplitName(raw: String): String =
        raw.trim()
            .replace('.', '_')
            .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
            .trim('_', '-')
}
