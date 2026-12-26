package com.sagisawa.accmobile.runtime

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tukaani.xz.XZInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipInputStream

/**
 * Unpacks and manages the embedded ARM64 OpenJDK runtime and pinned lspatch.jar.
 *
 * The OpenJDK launcher ships in jniLibs/arm64-v8a/libjava_exec.so so Android PackageManager
 * extracts it to nativeLibraryDir with execute permission under W^X. The remaining runtime
 * libraries and jlink image live in noBackupFilesDir and are passed via LD_LIBRARY_PATH
 * (lib/ only, never lib/server/ so the launcher does not attempt to re-exec itself).
 */
class JvmRuntimeManager(private val context: Context) {

    data class InstalledRuntime(
        val launcher: File,
        val runtimeHome: File,
        val lspatchJar: File,
        val tempDir: File
    ) {
        val ldLibraryPath: String
            get() = runtimeHome.resolve("lib").absolutePath
    }

    private val mutex = Mutex()
    private val rootDir = context.noBackupFilesDir.resolve("jvm")
    private val tempDir = context.cacheDir.resolve("lspatch_tmp")

    val isAbiSupported: Boolean
        get() = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }

    suspend fun ensureReady(onLog: (String) -> Unit): InstalledRuntime = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (!isAbiSupported) {
                throw IllegalStateException("当前设备不支持 arm64-v8a 架构")
            }

            val launcher = File(context.applicationInfo.nativeLibraryDir, "libjava_exec.so")
            if (!launcher.isFile) {
                throw IOException("未找到内置 JVM 启动器: ${launcher.absolutePath}")
            }

            val expectedId = context.assets.open("jvm/runtime.id").bufferedReader().use { it.readText().trim() }
            val runtimeHome = rootDir.resolve("runtime-$expectedId")
            val stampFile = runtimeHome.resolve(".ready")

            if (!stampFile.isFile || stampFile.readText().trim() != expectedId) {
                val usableBytes = rootDir.usableSpace.takeIf { it > 0L } ?: context.filesDir.usableSpace
                val requiredBytes = 160L * 1024L * 1024L
                if (usableBytes in 1 until requiredBytes) {
                    val freeMb = usableBytes / (1024L * 1024L)
                    throw IOException("可用存储空间不足（当前 ${freeMb} MB，至少需要约 160 MB 以解压内置 JVM）")
                }
                onLog("[*] 首次准备内置 JVM 运行环境（仅需解压一次）...")
                rootDir.mkdirs()
                val staging = rootDir.resolve("runtime-$expectedId.staging").apply {
                    deleteRecursively()
                    mkdirs()
                }
                try {
                    unpackRuntime(staging)
                    staging.resolve(".ready").writeText(expectedId)
                    if (runtimeHome.exists()) runtimeHome.deleteRecursively()
                    if (!staging.renameTo(runtimeHome)) {
                        staging.copyRecursively(runtimeHome, overwrite = true)
                        staging.deleteRecursively()
                    }
                    // Clean old runtime directories
                    rootDir.listFiles()?.forEach { f ->
                        if (f.isDirectory && f.name.startsWith("runtime-") && f.name != runtimeHome.name) {
                            f.deleteRecursively()
                        }
                    }
                    onLog("[+] 内置 JVM 运行环境就绪")
                } catch (e: Throwable) {
                    staging.deleteRecursively()
                    throw e
                }
            }

            val lspatchJar = rootDir.resolve("lspatch-$expectedId.jar")
            if (!lspatchJar.isFile || lspatchJar.length() == 0L) {
                onLog("[*] 释放内置 LSPatch 核心...")
                val tmp = rootDir.resolve("lspatch.jar.tmp")
                context.assets.open("jvm/lspatch.jar").use { input ->
                    FileOutputStream(tmp).use { output ->
                        input.copyTo(output)
                        output.fd.sync()
                    }
                }
                if (lspatchJar.exists()) lspatchJar.delete()
                if (!tmp.renameTo(lspatchJar)) {
                    tmp.copyTo(lspatchJar, overwrite = true)
                    tmp.delete()
                }
                rootDir.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.startsWith("lspatch-") && f.name != lspatchJar.name) {
                        f.delete()
                    }
                }
            }

            tempDir.mkdirs()
            InstalledRuntime(
                launcher = launcher,
                runtimeHome = runtimeHome,
                lspatchJar = lspatchJar,
                tempDir = tempDir
            )
        }
    }

    private fun unpackRuntime(destDir: File) {
        val canonicalBase = destDir.canonicalPath + File.separator
        val buf = ByteArray(64 * 1024)
        context.assets.open("jvm/runtime.zip.xz").use { assetIn ->
            XZInputStream(assetIn.buffered()).use { xzIn ->
                ZipInputStream(xzIn).use { zipIn ->
                    while (true) {
                        val entry = zipIn.nextEntry ?: break
                        if (entry.isDirectory) {
                            zipIn.closeEntry()
                            continue
                        }
                        val outFile = File(destDir, entry.name)
                        if (!outFile.canonicalPath.startsWith(canonicalBase)) {
                            zipIn.closeEntry()
                            continue
                        }
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            while (true) {
                                val n = zipIn.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                        // Ensure read-only permissions on unpacked libraries & image for cleaner OS safety
                        if (entry.name.endsWith(".so") || entry.name.endsWith(".so.1") || entry.name == "lib/modules") {
                            outFile.setReadOnly()
                        }
                        zipIn.closeEntry()
                    }
                }
            }
        }
    }
}
