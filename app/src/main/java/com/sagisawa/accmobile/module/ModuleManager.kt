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
import java.net.URI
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
    val sha256: String?,
    val etag: String? = null
)

private class ModuleHttpException(val statusCode: Int, message: String) : IllegalStateException(message)

/**
 * Pure-Kotlin helpers for GitHub Release redirect parsing and URL/host validation.
 */
object ModuleReleaseHelper {
    const val REPO = "Sagisawa/GBF-Accelerator"
    const val LATEST_API_URL = "https://api.github.com/repos/$REPO/releases/latest"
    const val LATEST_WEB_URL = "https://github.com/$REPO/releases/latest"
    const val RELEASE_TAG_PREFIX = "https://github.com/$REPO/releases/tag/"
    const val DOWNLOAD_PREFIX = "https://github.com/$REPO/releases/download/"

    private val safeTagRegex = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]*$""")

    fun isSafeTag(tag: String): Boolean =
        tag.isNotEmpty() && !tag.contains("..") && safeTagRegex.matches(tag)

    fun extractTagFromLocation(location: String?): String? {
        if (location.isNullOrBlank()) return null
        val trimmed = location.trim()
        val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!parsed.scheme.equals("https", ignoreCase = true)) return null
        if (!parsed.host.equals("github.com", ignoreCase = true)) return null
        val rawPath = parsed.path.orEmpty()
        val expectedPathPrefix = "/$REPO/releases/tag/"
        if (!rawPath.startsWith(expectedPathPrefix)) return null
        val tag = rawPath.removePrefix(expectedPathPrefix).substringBefore('/').substringBefore('?').substringBefore('#')
        return tag.takeIf { isSafeTag(it) }
    }

    fun buildFallbackRemoteInfo(tag: String, cached: RemoteModuleInfo? = null): RemoteModuleInfo? {
        if (!isSafeTag(tag)) return null
        if (cached != null && cached.tag == tag && isTrustedDownloadUrl(cached.downloadUrl)) {
            return cached
        }
        val version = tag.removePrefix("v").removePrefix("V")
        val assetName = "GBF_Accelerator_${tag}_Xposed_arm64.apk"
        val url = "${DOWNLOAD_PREFIX}${tag}/${assetName}"
        return RemoteModuleInfo(
            tag = tag,
            versionName = version,
            assetName = assetName,
            downloadUrl = url,
            sha256 = null,
            etag = null
        )
    }

    fun isTrustedDownloadUrl(rawUrl: String): Boolean {
        val parsed = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        if (!parsed.host.equals("github.com", ignoreCase = true)) return false
        val path = parsed.path.orEmpty()
        return rawUrl.trim().startsWith(DOWNLOAD_PREFIX) && !path.contains("..")
    }

    fun isAllowedRedirectUrl(rawUrl: String): Boolean {
        val parsed = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        val host = parsed.host?.lowercase().orEmpty()
        return host == "github.com" ||
            host == "githubusercontent.com" ||
            host.endsWith(".githubusercontent.com")
    }

    fun isRateLimitStatus(statusCode: Int): Boolean = statusCode == 403 || statusCode == 429
}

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
        private const val USER_AGENT = "ACC-Patch"
        private const val MAX_REDIRECTS = 10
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

    suspend fun checkLatestRelease(
        force: Boolean = false,
        onLog: ((String) -> Unit)? = null
    ): RemoteModuleInfo? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = readRemoteCache()
        if (!force && cached != null && !ModuleVersionComparator.shouldRefreshCache(cached.second, now, CHECK_TTL_MS)) {
            return@withContext cached.first
        }
        val fetched = runCatching { fetchLatestRelease(cached?.first, onLog) }.getOrNull()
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
            val etag = json.optString("etag", "").ifEmpty { null }
            if (tag.isEmpty() || url.isEmpty() || asset.isEmpty() || !ModuleReleaseHelper.isTrustedDownloadUrl(url)) {
                return null
            }
            RemoteModuleInfo(tag, version, asset, url, sha, etag) to checkedAt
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
                put("etag", info.etag.orEmpty())
            }
            remoteCacheFile.writeText(json.toString())
        }
    }

    private fun fetchLatestRelease(
        cached: RemoteModuleInfo?,
        onLog: ((String) -> Unit)? = null
    ): RemoteModuleInfo {
        val conn = (URL(ModuleReleaseHelper.LATEST_API_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", USER_AGENT)
            if (!cached?.etag.isNullOrEmpty()) {
                setRequestProperty("If-None-Match", cached?.etag)
            }
        }
        try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED && cached != null) {
                return cached
            }
            if (ModuleReleaseHelper.isRateLimitStatus(code)) {
                val fallback = resolveLatestViaWebRedirect(cached, code, onLog)
                if (fallback != null) {
                    return fallback
                }
                if (cached != null) {
                    onLog?.invoke(context.getString(R.string.log_module_fallback_cache, code, cached.tag))
                    return cached
                }
                throw ModuleHttpException(code, context.getString(R.string.err_module_rate_limited, code))
            }
            if (code !in 200..299) {
                throw ModuleHttpException(code, context.getString(R.string.err_module_query_http, code))
            }
            val etag = conn.getHeaderField("ETag")?.trim()?.ifEmpty { null }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val tag = json.optString("tag_name", "")
            if (!ModuleReleaseHelper.isSafeTag(tag)) {
                throw IllegalStateException(context.getString(R.string.err_module_query_http, code))
            }
            val version = tag.removePrefix("v").removePrefix("V")
            val assets = json.optJSONArray("assets")
                ?: throw IllegalStateException(context.getString(R.string.err_module_no_assets, tag))

            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name", "")
                if (name.endsWith("_Xposed_arm64.apk") || name == "xposed-release.apk") {
                    val url = a.optString("browser_download_url", "")
                    if (!ModuleReleaseHelper.isTrustedDownloadUrl(url)) continue
                    val digest = a.optString("digest", "")
                    val sha = if (digest.startsWith("sha256:", ignoreCase = true)) {
                        digest.substringAfter(':').trim()
                    } else null
                    if (url.isNotEmpty()) {
                        return RemoteModuleInfo(tag, version, name, url, sha, etag)
                    }
                }
            }
            throw IllegalStateException(context.getString(R.string.err_module_asset_missing, tag))
        } finally {
            conn.disconnect()
        }
    }

    private fun resolveLatestViaWebRedirect(
        cached: RemoteModuleInfo?,
        apiStatusCode: Int,
        onLog: ((String) -> Unit)?
    ): RemoteModuleInfo? {
        return runCatching {
            val conn = (URL(ModuleReleaseHelper.LATEST_WEB_URL).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("User-Agent", USER_AGENT)
            }
            try {
                val code = conn.responseCode
                if (code !in 300..399) return@runCatching null
                val location = conn.getHeaderField("Location")
                val tag = ModuleReleaseHelper.extractTagFromLocation(location) ?: return@runCatching null
                val info = ModuleReleaseHelper.buildFallbackRemoteInfo(tag, cached) ?: return@runCatching null
                onLog?.invoke(context.getString(R.string.log_module_fallback_redirect, apiStatusCode, tag))
                info
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun openVerifiedDownloadConnection(initialUrl: String): HttpURLConnection {
        if (!ModuleReleaseHelper.isTrustedDownloadUrl(initialUrl)) {
            throw IllegalStateException(context.getString(R.string.err_module_untrusted_url))
        }
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")?.trim().orEmpty()
                conn.disconnect()
                val resolved = runCatching { URI(currentUrl).resolve(location).toString() }.getOrNull().orEmpty()
                if (resolved.isEmpty() || !ModuleReleaseHelper.isAllowedRedirectUrl(resolved)) {
                    throw IllegalStateException(context.getString(R.string.err_module_untrusted_url))
                }
                currentUrl = resolved
            } else {
                return conn
            }
        }
        throw IllegalStateException(context.getString(R.string.err_module_too_many_redirects))
    }

    suspend fun downloadLatestFromGitHub(
        knownRemote: RemoteModuleInfo? = null,
        onLog: (String) -> Unit
    ): ModuleStatus = withContext(Dispatchers.IO) {
        val cached = readRemoteCache()?.first
        val initialRemote = knownRemote ?: run {
            onLog(context.getString(R.string.log_module_querying))
            fetchLatestRelease(cached, onLog).also { writeRemoteCache(it, System.currentTimeMillis()) }
        }
        try {
            downloadFromRemote(initialRemote, onLog)
        } catch (e: ModuleHttpException) {
            if (knownRemote != null && e.statusCode == HttpURLConnection.HTTP_NOT_FOUND) {
                remoteCacheFile.delete()
                onLog(context.getString(R.string.log_module_querying))
                val refreshed = fetchLatestRelease(cached = null, onLog = onLog)
                    .also { writeRemoteCache(it, System.currentTimeMillis()) }
                return@withContext downloadFromRemote(refreshed, onLog)
            }
            throw e
        }
    }

    private suspend fun downloadFromRemote(
        remote: RemoteModuleInfo,
        onLog: (String) -> Unit
    ): ModuleStatus {
        onLog(context.getString(R.string.log_module_downloading, remote.assetName, remote.tag))
        if (remote.sha256.isNullOrEmpty()) {
            onLog(context.getString(R.string.log_module_redirect_no_digest))
        }
        val tmp = moduleDir.resolve("download.apk.tmp").apply { delete() }
        val dlConn = openVerifiedDownloadConnection(remote.downloadUrl)
        try {
            val dlCode = dlConn.responseCode
            if (dlCode !in 200..299) {
                if (ModuleReleaseHelper.isRateLimitStatus(dlCode)) {
                    throw ModuleHttpException(dlCode, context.getString(R.string.err_module_rate_limited, dlCode))
                }
                throw ModuleHttpException(dlCode, context.getString(R.string.err_module_download_http, dlCode))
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
            return status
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
