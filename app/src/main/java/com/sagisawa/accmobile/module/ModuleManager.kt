package com.sagisawa.accmobile.module

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.sagisawa.accmobile.apk.ApkInspector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class ModuleStatus(
    val file: File?,
    val versionName: String,
    val versionCode: Long,
    val sha256: String,
    val sourceLabel: String
)

/**
 * Manages the GBF-Accelerator Xposed module APK used during patching:
 * 1. Local cached module imported or downloaded by the user.
 * 2. Installed standalone module on device (com.sagisawa.gbfaccelerator.xposed).
 * 3. Downloading the latest release asset from GitHub (Sagisawa/GBF-Accelerator).
 */
class ModuleManager(private val context: Context) {

    private val moduleDir = context.filesDir.resolve("module").apply { mkdirs() }
    private val cachedModuleFile = moduleDir.resolve("xposed-module.apk")
    private val metaFile = moduleDir.resolve("source.txt")

    fun getCurrentModule(): ModuleStatus {
        if (cachedModuleFile.isFile && cachedModuleFile.length() > 0L) {
            runCatching {
                val info = ApkInspector.validateModuleApk(cachedModuleFile)
                val sha = computeSha256(cachedModuleFile)
                val src = runCatching { metaFile.readText().trim() }.getOrDefault("本地缓存")
                return ModuleStatus(
                    file = cachedModuleFile,
                    versionName = info.versionName.ifEmpty { "unknown" },
                    versionCode = info.versionCode,
                    sha256 = sha,
                    sourceLabel = src
                )
            }
        }

        // Fallback: check if the standalone module APK is already installed on this device
        installedModuleApk()?.let { installed ->
            runCatching {
                val info = ApkInspector.validateModuleApk(installed)
                val sha = computeSha256(installed)
                return ModuleStatus(
                    file = installed,
                    versionName = info.versionName.ifEmpty { "unknown" },
                    versionCode = info.versionCode,
                    sha256 = sha,
                    sourceLabel = "设备已安装模块"
                )
            }
        }

        return ModuleStatus(file = null, versionName = "", versionCode = 0L, sha256 = "", sourceLabel = "未配置")
    }

    private fun installedModuleApk(): File? {
        return try {
            val pm = context.packageManager
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(ApkInspector.EXPECTED_MODULE_PACKAGE, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(ApkInspector.EXPECTED_MODULE_PACKAGE, 0)
            }
            File(appInfo.sourceDir).takeIf { it.isFile && it.length() > 0L }
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun importLocalModule(tempFile: File, label: String): ModuleStatus = withContext(Dispatchers.IO) {
        val info = ApkInspector.validateModuleApk(tempFile)
        val staging = moduleDir.resolve("xposed-module.apk.tmp")
        tempFile.copyTo(staging, overwrite = true)
        if (cachedModuleFile.exists()) cachedModuleFile.delete()
        if (!staging.renameTo(cachedModuleFile)) {
            staging.copyTo(cachedModuleFile, overwrite = true)
            staging.delete()
        }
        metaFile.writeText(label)
        ModuleStatus(
            file = cachedModuleFile,
            versionName = info.versionName.ifEmpty { "unknown" },
            versionCode = info.versionCode,
            sha256 = computeSha256(cachedModuleFile),
            sourceLabel = label
        )
    }

    suspend fun downloadLatestFromGitHub(onLog: (String) -> Unit): ModuleStatus = withContext(Dispatchers.IO) {
        onLog("[*] 正在查询 GitHub Release 最新模块...")
        val apiUrl = "https://api.github.com/repos/Sagisawa/GBF-Accelerator/releases/latest"
        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "accMobile")
        }
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            throw IllegalStateException("查询 GitHub Release 失败（HTTP $code）")
        }
        val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        conn.disconnect()

        val tag = json.optString("tag_name", "latest")
        val assets = json.optJSONArray("assets")
            ?: throw IllegalStateException("Release $tag 未包含资产列表")

        var downloadUrl: String? = null
        var assetName: String? = null
        var expectedSha256: String? = null

        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name", "")
            if (name.endsWith("_Xposed_arm64.apk") || name == "xposed-release.apk") {
                downloadUrl = a.optString("browser_download_url", "")
                assetName = name
                val digest = a.optString("digest", "")
                if (digest.startsWith("sha256:", ignoreCase = true)) {
                    expectedSha256 = digest.substringAfter(':').trim()
                }
                break
            }
        }

        if (downloadUrl.isNullOrEmpty() || assetName.isNullOrEmpty()) {
            throw IllegalStateException("Release $tag 中未找到 Xposed ARM64 APK 资产")
        }

        onLog("[*] 下载 $assetName ($tag)...")
        val tmp = moduleDir.resolve("download.apk.tmp").apply { delete() }
        val dlConn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "accMobile")
        }
        try {
            val dlCode = dlConn.responseCode
            if (dlCode !in 200..299) {
                throw IllegalStateException("下载模块失败（HTTP $dlCode）")
            }
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            dlConn.inputStream.buffered().use { input ->
                FileOutputStream(tmp).use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                        output.write(buf, 0, n)
                    }
                    output.fd.sync()
                }
            }
            val actualSha = md.digest().joinToString("") { "%02x".format(it) }
            if (!expectedSha256.isNullOrEmpty() && !actualSha.equals(expectedSha256, ignoreCase = true)) {
                tmp.delete()
                throw IllegalStateException("模块 SHA-256 校验失败: 期望 $expectedSha256，实际 $actualSha")
            }

            val status = importLocalModule(tmp, "GitHub Release $tag")
            tmp.delete()
            onLog("[+] 模块已更新: v${status.versionName} (code=${status.versionCode})")
            status
        } finally {
            dlConn.disconnect()
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().buffered().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
