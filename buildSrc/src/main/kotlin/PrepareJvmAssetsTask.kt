import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.tukaani.xz.ARM64Options
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZInputStream
import org.tukaani.xz.XZOutputStream
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject

/**
 * Prepares the trimmed ARM64 embedded JVM runtime (from MorpheApp/morphe-jvm)
 * and pinned LSPatch jar (from JingMatrix/LSPatch) at build time so large binaries
 * are never committed to Git.
 *
 * Output layout:
 * - [nativeLibsDir]/arm64-v8a/libjava_exec.so  (OpenJDK launcher placed in jniLibs for W^X exec)
 * - [assetsDir]/jvm/runtime.zip.xz             (jlink 4-module runtime + native libs + notices)
 * - [assetsDir]/jvm/lspatch.jar                (verified JingMatrix/LSPatch v1.2 Build 487)
 */
abstract class PrepareJvmAssetsTask : DefaultTask() {

    @get:Input
    abstract val jvmUrl: Property<String>

    @get:Input
    abstract val jvmSha256: Property<String>

    @get:Input
    abstract val jvmCacheFileName: Property<String>

    @get:Input
    abstract val lspatchUrl: Property<String>

    @get:Input
    abstract val lspatchSha256: Property<String>

    @get:Input
    abstract val lspatchCacheFileName: Property<String>

    @get:Input
    abstract val modules: ListProperty<String>

    @get:Input
    abstract val runtimeFiles: ListProperty<String>

    @get:Input
    abstract val jlinkPath: Property<String>

    @get:Internal
    abstract val downloadCacheDir: DirectoryProperty

    @get:OutputDirectory
    abstract val nativeLibsDir: DirectoryProperty

    @get:OutputDirectory
    abstract val assetsDir: DirectoryProperty

    @get:Inject
    abstract val archives: ArchiveOperations

    @get:Inject
    abstract val fileSystem: FileSystemOperations

    @get:Inject
    abstract val execOps: ExecOperations

    @TaskAction
    fun run() {
        val cacheDir = downloadCacheDir.get().asFile.apply { mkdirs() }
        val jvmArchive = ensureDownloaded(jvmUrl.get(), jvmSha256.get(), cacheDir.resolve(jvmCacheFileName.get()))
        val lspatchJar = ensureDownloaded(lspatchUrl.get(), lspatchSha256.get(), cacheDir.resolve(lspatchCacheFileName.get()))

        val work = temporaryDir.apply {
            deleteRecursively()
            mkdirs()
        }

        // 1. Decompress morphe-jvm tar.xz -> tar -> directory
        val tarFile = work.resolve("jvm.tar")
        XZInputStream(jvmArchive.inputStream().buffered()).use { input ->
            tarFile.outputStream().buffered().use { output -> input.copyTo(output) }
        }
        val unpacked = work.resolve("unpacked")
        fileSystem.copy {
            from(archives.tarTree(tarFile))
            into(unpacked)
        }
        tarFile.delete()

        val jdkRoot = unpacked.listFiles()?.singleOrNull { it.isDirectory }
            ?: if (unpacked.resolve("lib/modules").exists()) unpacked
            else throw GradleException("Unexpected morphe-jvm archive layout in $unpacked")

        // 2. Link minimal module image using JDK 25 jlink
        val jlink = resolveJlink()
        val linked = work.resolve("linked")
        val moduleList = modules.get()
        logger.lifecycle("Linking embedded JVM with jlink ($jlink): ${moduleList.joinToString(",")}")
        execOps.exec {
            commandLine(
                jlink,
                "--module-path", jdkRoot.resolve("jmods").absolutePath,
                "--add-modules", moduleList.joinToString(","),
                "--strip-debug",
                "--no-header-files",
                "--no-man-pages",
                "--output", linked.absolutePath
            )
        }

        val linkedModules = readReleaseModules(linked.resolve("release"))
        val legalDirs = linkedModules.map { "legal/$it" }

        // 3. Stage runtime files + linked lib/modules + legal notices
        val stage = work.resolve("stage")
        fileSystem.copy {
            from(linked) { include("release", "lib/modules") }
            from(jdkRoot) {
                (runtimeFiles.get() + legalDirs).forEach { entry ->
                    include(entry, "$entry/**")
                }
            }
            into(stage)
        }

        // 4. Copy OpenJDK launcher into jniLibs/arm64-v8a/libjava_exec.so
        val nativeOut = nativeLibsDir.get().asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        val launcherSrc = jdkRoot.resolve("bin/java")
        if (!launcherSrc.isFile) {
            throw GradleException("Missing bin/java inside morphe-jvm archive: ${launcherSrc.absolutePath}")
        }
        launcherSrc.copyTo(nativeOut.resolve("arm64-v8a/libjava_exec.so"), overwrite = true)

        // 5. Pack runtime stage as ZIP wrapped in XZ (ARM64 BCJ + LZMA2 preset 6)
        val assetsOut = assetsDir.get().asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        val jvmAssetsOut = assetsOut.resolve("jvm").apply { mkdirs() }
        val runtimeArchive = jvmAssetsOut.resolve("runtime.zip.xz")
        val files = stage.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(stage).invariantSeparatorsPath }.toList()
        val lzma = LZMA2Options(6)
        XZOutputStream(runtimeArchive.outputStream().buffered(), arrayOf(ARM64Options(), lzma)).use { xzOut ->
            ZipOutputStream(xzOut).use { zipOut ->
                zipOut.setLevel(ZipOutputStream.STORED)
                for (file in files) {
                    val rel = file.relativeTo(stage).invariantSeparatorsPath
                    val entry = ZipEntry(rel).apply { time = 0L }
                    zipOut.putNextEntry(entry)
                    file.inputStream().buffered().use { it.copyTo(zipOut) }
                    zipOut.closeEntry()
                }
            }
        }
        logger.lifecycle("Packed embedded JVM runtime: ${runtimeArchive.name} (${runtimeArchive.length() / (1024 * 1024)} MiB, ${files.size} files)")

        // 6. Copy verified lspatch.jar to assets/jvm/lspatch.jar
        lspatchJar.copyTo(jvmAssetsOut.resolve("lspatch.jar"), overwrite = true)

        // 7. Write runtime metadata stamp used by JvmRuntimeManager to invalidate stale unpacks
        val runtimeId = sha256OfString(
            jvmSha256.get() + "|" + lspatchSha256.get() + "|" + linkedModules.joinToString(",") + "|" + runtimeFiles.get().joinToString(",")
        ).take(16)
        jvmAssetsOut.resolve("runtime.id").writeText(runtimeId)
    }

    private fun resolveJlink(): String {
        val explicit = jlinkPath.orNull?.trim().orEmpty()
        if (explicit.isNotEmpty() && File(explicit).isFile) {
            return explicit
        }
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        val exe = if (isWin) "jlink.exe" else "jlink"
        val candidates = listOfNotNull(
            System.getenv("JAVA_HOME")?.let { File(it, "bin/$exe") },
            File(System.getProperty("java.home"), "bin/$exe"),
            if (isWin) File("C:/Program Files/Android/Android Studio/jbr/bin/$exe") else null
        )
        for (c in candidates) {
            if (c.isFile) return c.absolutePath
        }
        throw GradleException("Could not find JDK 25 jlink tool. Set -PjlinkPath=<path> or JAVA_HOME to JDK 25.")
    }

    private fun readReleaseModules(releaseFile: File): List<String> {
        val line = releaseFile.readLines().firstOrNull { it.startsWith("MODULES=") }
            ?: throw GradleException("No MODULES= entry in $releaseFile")
        return line.removePrefix("MODULES=").trim('"').split(' ').filter { it.isNotBlank() }
    }

    private fun ensureDownloaded(url: String, expectedSha256: String, target: File): File {
        if (target.isFile && sha256OfFile(target).equals(expectedSha256, ignoreCase = true)) {
            logger.lifecycle("Using cached verified file: ${target.name}")
            return target
        }
        logger.lifecycle("Downloading $url -> ${target.name}")
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.delete()
        val conn = URI(url).toURL().openConnection().apply {
            connectTimeout = 30_000
            readTimeout = 120_000
            setRequestProperty("User-Agent", "accMobile-Gradle")
        }
        conn.getInputStream().buffered().use { input ->
            tmp.outputStream().buffered().use { output -> input.copyTo(output) }
        }
        val actual = sha256OfFile(tmp)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            tmp.delete()
            throw GradleException("SHA-256 mismatch for ${target.name}: expected $expectedSha256, got $actual")
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return target
    }

    private fun sha256OfFile(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256OfString(text: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
