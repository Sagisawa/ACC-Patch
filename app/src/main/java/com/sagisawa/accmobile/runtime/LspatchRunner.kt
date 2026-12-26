package com.sagisawa.accmobile.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class LspatchOptions(
    val overrideTargetSdk28: Boolean = true,
    val appLabel: String = "",
    val verbose: Boolean = false,
    val timeoutMinutes: Long = 10L,
    val maxHeapMb: Int = 256
)

object LspatchHeapPolicy {
    fun chooseHeapMb(totalInputBytes: Long, totalDeviceRamMb: Long): Int {
        val base = if (totalInputBytes >= 80L * 1024L * 1024L) 512 else 256
        return when {
            totalDeviceRamMb in 1..4608 -> 256
            totalDeviceRamMb in 4609..6144 -> minOf(base, 384)
            else -> base
        }
    }
}

/**
 * Executes JingMatrix/LSPatch inside the embedded ARM64 OpenJDK subprocess.
 */
class LspatchRunner {

    private val activeProcess = AtomicReference<Process?>(null)
    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        cancelled.set(true)
        activeProcess.getAndSet(null)?.destroyForcibly()
    }

    suspend fun run(
        runtime: JvmRuntimeManager.InstalledRuntime,
        moduleApk: File,
        inputApks: List<File>,
        outputDir: File,
        options: LspatchOptions,
        onLog: (String) -> Unit
    ): List<File> = withContext(Dispatchers.IO) {
        require(inputApks.isNotEmpty()) { "未提供输入 APK" }
        validateAppLabel(options.appLabel)

        outputDir.deleteRecursively()
        outputDir.mkdirs()

        val heapMb = options.maxHeapMb.coerceIn(128, 1024)
        val cmd = mutableListOf(
            runtime.launcher.absolutePath,
            "-XX:+UseSerialGC",
            "-Xmx${heapMb}m",
            "-Djava.io.tmpdir=${runtime.tempDir.absolutePath}",
            "-jar", runtime.lspatchJar.absolutePath,
            "-m", moduleApk.absolutePath,
            "-o", outputDir.absolutePath,
            "-f"
        )

        if (options.overrideTargetSdk28) {
            cmd.add("--target-sdk")
            cmd.add("28")
        }
        val trimmedLabel = options.appLabel.trim()
        if (trimmedLabel.isNotEmpty()) {
            cmd.add("--name")
            cmd.add(trimmedLabel)
        }
        if (options.verbose) {
            cmd.add("-v")
        }
        inputApks.forEach { cmd.add(it.absolutePath) }

        onLog("[*] 启动本地 LSPatch 子进程（共 ${inputApks.size} 个输入文件，堆上限 ${heapMb}MB）...")
        val pb = ProcessBuilder(cmd).apply {
            directory(runtime.tempDir)
            environment()["LD_LIBRARY_PATH"] = runtime.ldLibraryPath
            environment()["TMPDIR"] = runtime.tempDir.absolutePath
            redirectErrorStream(true)
        }

        cancelled.set(false)
        val process = pb.start()
        activeProcess.set(process)
        if (cancelled.get()) {
            process.destroyForcibly()
            activeProcess.compareAndSet(process, null)
            throw CancellationException("LSPatch task cancelled")
        }
        val tailLines = ArrayDeque<String>(40)

        try {
            val readerThread = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isBlank()) continue
                            synchronized(tailLines) {
                                if (tailLines.size >= 40) tailLines.removeFirst()
                                tailLines.addLast(line)
                            }
                            if (!line.startsWith(" ManifestTagVisitor child")) {
                                onLog(line)
                            }
                        }
                    }
                }
            }
            readerThread.start()

            val finished = process.waitFor(options.timeoutMinutes, TimeUnit.MINUTES)
            if (!finished) {
                process.destroyForcibly()
                readerThread.join(1000)
                throw IllegalStateException("LSPatch 执行超时（>${options.timeoutMinutes} 分钟）")
            }
            readerThread.join(3000)

            val exitCode = process.exitValue()
            if (cancelled.get()) {
                throw CancellationException("LSPatch task cancelled")
            }
            if (exitCode != 0) {
                val summary = synchronized(tailLines) { tailLines.joinToString("\n") }
                throw IllegalStateException("LSPatch 执行失败（退出码 $exitCode）\n$summary")
            }

            val outputs = outputDir.listFiles()
                ?.filter { it.isFile && it.name.lowercase().endsWith(".apk") }
                ?.sortedBy { it.name }
                .orEmpty()
            if (outputs.isEmpty()) {
                throw IllegalStateException("LSPatch 已退出但未生成输出 APK")
            }
            outputs
        } finally {
            activeProcess.compareAndSet(process, null)
            runCatching { process.destroyForcibly() }
            runtime.tempDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
        }
    }

    private fun validateAppLabel(raw: String) {
        if (raw.isEmpty()) return
        val trimmed = raw.trim()
        require(!raw.startsWith("-") && !trimmed.startsWith("-")) { "自定义应用名不能以 '-' 开头" }
        require(raw.toByteArray(Charsets.UTF_8).size <= 128) { "自定义应用名长度不能超过 128 字节" }
        require(raw.none { it.code < 0x20 || it.code == 0x7F }) { "自定义应用名不能包含控制字符" }
    }
}
