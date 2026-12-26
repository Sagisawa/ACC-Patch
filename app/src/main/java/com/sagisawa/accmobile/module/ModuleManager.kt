package com.sagisawa.accmobile.module

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.sagisawa.accmobile.R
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

data class RemoteModuleInfo(
    val tag: String,
    val versionName: String,
    val assetName: String,
    val downloadUrl: String,
    val sha256: String?
)

object ModuleVersionComparator {
    fun normalizeVersion(raw: String): List<Int> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V").substringBefore('-').substringBefore('+')
        if (cleaned.isEmpty()) return emptyList()
        return cleaned.split('.').mapNotNull { it.trim().toIntOrNull() }
    }

    fun isRemoteNewer(localVersion: String, remoteTagOrVersion: String): Boolean {
        val remote = normalizeVersion(remoteTagOrVersion)
        if (remote.isEmpty()) return false
        val local = normalizeVersion(localVersion)
        if (local.isEmpty()) return true
        val maxLen = maxOf(local.size, remote.size)
        for (i in 0 until maxLen) {
            val l = local.getOrElse(i) { 0 }
            val r = remote.getOrElse(i) { 0 }
            if (r != l) return r > l
        }
        return false
    }

    fun shouldRefreshCache(lastCheckedMs: Long, nowMs: Long, ttlMs: Long): Boolean {
        if (lastCheckedMs <= 0L || nowMs < lastCheckedMs) return true
        return (nowMs - lastCheckedMs) >= ttlMs
    }
}

/**
 * Manages the GBF-Accelerator Xposed module APK:
 * - Picks the higher versionCode between local cache and standalone installed module.
 * - Silently checks GitHub Releases for newer builds without interrupting the user.
 * - Downloads and verifies SHA-256 + manifest metadata on demand.
 */
class ModuleManager(private val context: Context) {

    private val moduleDir = context.filesDir.resolve("module").apply { mkdirs() }
    private val cachedModuleFile = moduleDir.resolve("xposed-module.apk")
    private val metaFile = moduleDir.resolve("source.txt")
    private val remoteCacheFile = moduleDir.resolve("remote_cache.json")

    companion object {
        const val CHECK_TTL_MS = 6L * 60L * 60L * 1000L // 6 hours to respect GitHub anonymous rate limits
    }

    fun getCurrentModule(): ModuleStatus {
        val cached = readCachedModule()
        val installed = readInstalledModule()

        val chosen = when {
            cached != null && installed != null ->
                if (installed.versionCode > cached.versionCode) installed else cached
            cached != null -> cached
            installed != null -> installed
            else -> null
        }

        return chosen ?: ModuleStatus(
            file = null,
            versionName = "",
            versionCode = 0L,
            sha256 = "",
            sourceLabel = ""
        )
    }

    private fun readCachedModule(): ModuleStatus? {
        if (!cachedModuleFile.isFile || cachedModuleFile.length() == 0L) return null
        return runCatching {
            val info = ApkInspector.validateModuleApk(cachedModuleFile)
            val src = runCatching { metaFile.readText().trim() }.getOrDefault("local_cache")
            ModuleStatus(
                file = cachedModuleFile,
                versionName = info.versionName.ifEmpty { "unknown" },
                versionCode = info.versionCode,
                sha256 = computeSha256(cachedModuleFile),
                sourceLabel = src
            )
        }.getOrNull()
    }

    private fun readInstalledModule(): ModuleStatus? {
        val apk = installedModuleApk() ?: return null
        return runCatching {
            val info = ApkInspector.validateModuleApk(apk)
            ModuleStatus(
                file = apk,
                versionName = info.versionName.ifEmpty { "unknown" },
                versionCode = info.versionCode,
                sha256 = computeSha256(apk),
                sourceLabel = "installed_module"
            )
        }.getOrNull()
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

    suspend fun checkLatestRelease(force: Boolean = false): RemoteModuleInfo? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = readRemoteCache()
        if (!force && cached != null && !ModuleVersionComparator.shouldRefreshCache(cached.second, now, CHECK_TTL_MS)) {
            return@withContext cached.first
        }
        val fetched = runCatching { fetchLatestRelease() }.getOrNull()
        if (fetched != null) {
            writeRemoteCache(fetched, now)
            return@withContext fetched
        }
        cached?.first
    }

    private fun readRemoteCache(): Pair<RemoteModuleInfo, Long>? {
        if (!remoteCacheFile.isFile) return null
        return runCatching {
            val json = JSONObject(remoteCacheFile.readText())
            val checkedAt = json.optLong("checked_at_ms", 0L)
            val tag = json.optString("tag", "")
            val version = json.optString("version_name", "")
            val asset = json.optString("asset_name", "")
            val url = json.optString("download_url", "")
            val sha = json.optString("sha256", "").ifEmpty { null }
            if (tag.isEmpty() || url.isEmpty() || asset.isEmpty()) return null
            RemoteModuleInfo(tag, version, asset, url, sha) to checkedAt
        }.getOrNull()
    }

    private fun writeRemoteCache(info: RemoteModuleInfo, checkedAtMs: Long) {
        runCatching {
            val json = JSONObject().apply {
                put("checked_at_ms", checkedAtMs)
                put("tag", info.tag)
                put("version_name", info.versionName)
                put("asset_name", info.assetName)
                put("download_url", info.downloadUrl)
                put("sha256", info.sha256.orEmpty())
            }
            remoteCacheFile.writeText(json.toString())
        }
    }

    private fun fetchLatestRelease(): RemoteModuleInfo {
        val apiUrl = "https://api.github.com/repos/Sagisawa/GBF-Accelerator/releases/latest"
        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "accMobile")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException(context.getString(R.string.err_module_query_http, code))
            }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val tag = json.optString("tag_name", "latest")
            val version = tag.removePrefix("v").removePrefix("V")
            val assets = json.optJSONArray("assets")
                ?: throw IllegalStateException(context.getString(R.string.err_module_no_assets, tag))

            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name", "")
                if (name.endsWith("_Xposed_arm64.apk") || name == "xposed-release.apk") {
                    val url = a.optString("browser_download_url", "")
                    val digest = a.optString("digest", "")
                    val sha = if (digest.startsWith("sha256:", ignoreCase = true)) {
                        digest.substringAfter(':').trim()
                    } else null
                    if (url.isNotEmpty()) {
                        return RemoteModuleInfo(tag, version, name, url, sha)
                    }
                }
            }
            throw IllegalStateException(context.getString(R.string.err_module_asset_missing, tag))
        } finally {
            conn.disconnect()
        }
    }

    suspend fun downloadLatestFromGitHub(
        knownRemote: RemoteModuleInfo? = null,
        onLog: (String) -> Unit
    ): ModuleStatus = withContext(Dispatchers.IO) {
        val remote = knownRemote ?: run {
            onLog(context.getString(R.string.log_module_querying))
            fetchLatestRelease().also { writeRemoteCache(it, System.currentTimeMillis()) }
        }
        onLog(context.getString(R.string.log_module_downloading, remote.assetName, remote.tag))
        val tmp = moduleDir.resolve("download.apk.tmp").apply { delete() }
        val dlConn = (URL(remote.downloadUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "accMobile")
        }
        try {
            val dlCode = dlConn.responseCode
            if (dlCode !in 200..299) {
                throw IllegalStateException(context.getString(R.string.err_module_download_http, dlCode))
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
            if (!remote.sha256.isNullOrEmpty() && !actualSha.equals(remote.sha256, ignoreCase = true)) {
                tmp.delete()
                throw IllegalStateException(context.getString(R.string.err_module_sha256_mismatch, remote.sha256, actualSha))
            }

            val status = importLocalModule(tmp, "GitHub Release ${remote.tag}")
            tmp.delete()
            onLog(context.getString(R.string.log_module_updated, status.versionName, status.versionCode))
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
