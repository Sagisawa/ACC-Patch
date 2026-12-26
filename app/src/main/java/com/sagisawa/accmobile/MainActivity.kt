package com.sagisawa.accmobile

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.sagisawa.accmobile.apk.ApkInspector
import com.sagisawa.accmobile.apk.ApksBundler
import com.sagisawa.accmobile.apk.PackageInspection
import com.sagisawa.accmobile.apk.PackageUnwrapper
import com.sagisawa.accmobile.install.InstallResultReceiver
import com.sagisawa.accmobile.install.PackageInstallerHelper
import com.sagisawa.accmobile.module.ModuleManager
import com.sagisawa.accmobile.runtime.JvmRuntimeManager
import com.sagisawa.accmobile.runtime.LspatchOptions
import com.sagisawa.accmobile.runtime.LspatchRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var tvModuleInfo: TextView
    private lateinit var btnUpdateModule: MaterialButton
    private lateinit var btnImportModule: MaterialButton
    private lateinit var tvTargetInfo: TextView
    private lateinit var btnPickInstalled: MaterialButton
    private lateinit var btnPickFile: MaterialButton
    private lateinit var swTargetSdk28: MaterialSwitch
    private lateinit var etAppLabel: TextInputEditText
    private lateinit var tvOutputInfo: TextView
    private lateinit var btnPatch: MaterialButton
    private lateinit var btnInstall: MaterialButton
    private lateinit var btnExport: MaterialButton
    private lateinit var logScroll: ScrollView
    private lateinit var tvLogs: TextView
    private lateinit var btnClearLogs: MaterialButton

    private lateinit var runtimeManager: JvmRuntimeManager
    private lateinit var moduleManager: ModuleManager
    private val patchRunner = LspatchRunner()

    private val workRoot by lazy { File(cacheDir, "patch_workspace").apply { mkdirs() } }
    private val inputDir by lazy { File(workRoot, "input").apply { mkdirs() } }
    private val outputDir by lazy { File(workRoot, "output").apply { mkdirs() } }

    private var selectedInputApks: List<File> = emptyList()
    private var selectedInspection: PackageInspection? = null
    private var lastOutputApks: List<File> = emptyList()
    private var activePatchJob: Job? = null
    private val logLines = ArrayDeque<String>(200)

    private val pickModuleLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        lifecycleScope.launch {
            runCatching {
                val temp = File(cacheDir, "imported_module.apk")
                copyUriToFile(uri, temp)
                val name = queryDisplayName(uri) ?: "本地 APK"
                val status = moduleManager.importLocalModule(temp, "本地导入 ($name)")
                temp.delete()
                refreshModuleUi()
                appendLog("[+] 已导入模块 v${status.versionName} (code=${status.versionCode})")
            }.onFailure { e ->
                appendLog("[-] 导入模块失败: ${e.message}")
                toast("导入失败: ${e.message}")
            }
        }
    }

    private val pickTargetFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        lifecycleScope.launch {
            loadTargetFromUri(uri)
        }
    }

    private val exportDocumentLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri ?: return@registerForActivityResult
        val outputs = lastOutputApks
        if (outputs.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                contentResolver.openOutputStream(uri)?.use { out ->
                    if (outputs.size == 1) {
                        outputs.first().inputStream().buffered().use { it.copyTo(out) }
                    } else {
                        ApksBundler.writeApksArchive(outputs, out)
                    }
                } ?: error("无法写入目标文件")
                withContext(Dispatchers.Main) {
                    appendLog("[+] 已导出到用户所选位置")
                    toast("导出成功")
                }
            }.onFailure { e ->
                withContext(Dispatchers.Main) {
                    appendLog("[-] 导出失败: ${e.message}")
                    toast("导出失败: ${e.message}")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val rootContent = findViewById<LinearLayout>(R.id.rootContent)
        ViewCompat.setOnApplyWindowInsetsListener(rootContent) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(
                (16 * resources.displayMetrics.density).toInt() + bars.left,
                (16 * resources.displayMetrics.density).toInt() + bars.top,
                (16 * resources.displayMetrics.density).toInt() + bars.right,
                (24 * resources.displayMetrics.density).toInt() + bars.bottom
            )
            insets
        }

        runtimeManager = JvmRuntimeManager(applicationContext)
        moduleManager = ModuleManager(applicationContext)

        bindViews()
        bindActions()

        InstallResultReceiver.listener = { success, msg ->
            runOnUiThread {
                appendLog(if (success) "[+] $msg" else "[-] $msg")
                toast(msg)
            }
        }

        refreshModuleUi()
        appendLog("[*] GBF-ACC Patcher ready (ABI=${Build.SUPPORTED_ABIS.joinToString(",")}, Android ${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT})")
        if (!runtimeManager.isAbiSupported) {
            appendLog("[-] 当前设备不支持 arm64-v8a，无法运行内置修补核心")
            btnPatch.isEnabled = false
        }
    }

    override fun onDestroy() {
        InstallResultReceiver.listener = null
        super.onDestroy()
    }

    private fun bindViews() {
        tvModuleInfo = findViewById(R.id.tvModuleInfo)
        btnUpdateModule = findViewById(R.id.btnUpdateModule)
        btnImportModule = findViewById(R.id.btnImportModule)
        tvTargetInfo = findViewById(R.id.tvTargetInfo)
        btnPickInstalled = findViewById(R.id.btnPickInstalled)
        btnPickFile = findViewById(R.id.btnPickFile)
        swTargetSdk28 = findViewById(R.id.swTargetSdk28)
        etAppLabel = findViewById(R.id.etAppLabel)
        tvOutputInfo = findViewById(R.id.tvOutputInfo)
        btnPatch = findViewById(R.id.btnPatch)
        btnInstall = findViewById(R.id.btnInstall)
        btnExport = findViewById(R.id.btnExport)
        logScroll = findViewById(R.id.logScroll)
        tvLogs = findViewById(R.id.tvLogs)
        btnClearLogs = findViewById(R.id.btnClearLogs)
    }

    private fun bindActions() {
        btnUpdateModule.setOnClickListener {
            btnUpdateModule.isEnabled = false
            lifecycleScope.launch {
                runCatching {
                    moduleManager.downloadLatestFromGitHub(::appendLog)
                }.onSuccess {
                    refreshModuleUi()
                    toast("模块已更新")
                }.onFailure { e ->
                    appendLog("[-] 在线更新模块失败: ${e.message}")
                    toast("更新失败: ${e.message}")
                }
                btnUpdateModule.isEnabled = true
            }
        }

        btnImportModule.setOnClickListener {
            pickModuleLauncher.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream", "*/*"))
        }

        btnPickInstalled.setOnClickListener {
            showInstalledAppPicker()
        }

        btnPickFile.setOnClickListener {
            pickTargetFileLauncher.launch(arrayOf("*/*"))
        }

        btnPatch.setOnClickListener {
            if (activePatchJob?.isActive == true) {
                patchRunner.cancel()
                activePatchJob?.cancel()
                appendLog("[*] 已请求取消修补任务")
                return@setOnClickListener
            }
            startPatch()
        }

        btnInstall.setOnClickListener {
            val outputs = lastOutputApks
            if (outputs.isEmpty()) return@setOnClickListener
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                AlertDialog.Builder(this)
                    .setTitle("需要安装权限")
                    .setMessage("请允许本应用安装未知应用，然后返回再次点击【一键安装】。")
                    .setPositiveButton("去授权") { _, _ ->
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                    }
                    .setNegativeButton("取消", null)
                    .show()
                return@setOnClickListener
            }
            val pkgName = selectedInspection?.packageName.orEmpty()
            val msg = if (pkgName == "com.dena.skyleap") {
                "修补包使用本地密钥重签名，与官方签名不同。若手机已安装官方正版 SkyLeap，请先卸载正版再继续安装（否则会报签名冲突）。"
            } else {
                "即将安装修补后的安装包（共 ${outputs.size} 个文件）。若与已安装版本签名不同，请先卸载原版。"
            }
            AlertDialog.Builder(this)
                .setTitle("确认安装")
                .setMessage(msg)
                .setPositiveButton("继续安装") { _, _ ->
                    lifecycleScope.launch {
                        runCatching {
                            PackageInstallerHelper.installApks(this@MainActivity, outputs, ::appendLog)
                        }.onFailure { e ->
                            appendLog("[-] 提交安装失败: ${e.message}")
                            toast("安装失败: ${e.message}")
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }

        btnExport.setOnClickListener {
            val outputs = lastOutputApks
            if (outputs.isEmpty()) return@setOnClickListener
            val pkg = selectedInspection?.packageName?.ifEmpty { "patched" } ?: "patched"
            val ver = selectedInspection?.versionName?.ifEmpty { "1.0" } ?: "1.0"
            val ext = if (outputs.size > 1) "apks" else "apk"
            exportDocumentLauncher.launch("${pkg}_v${ver}_patched.$ext")
        }

        btnClearLogs.setOnClickListener {
            logLines.clear()
            tvLogs.text = ""
        }
    }

    private fun refreshModuleUi() {
        val status = moduleManager.getCurrentModule()
        if (status.file != null) {
            tvModuleInfo.text = "v${status.versionName} (code ${status.versionCode})\n来源: ${status.sourceLabel}\nSHA-256: ${status.sha256.take(16)}..."
            tvModuleInfo.setTextColor(getColor(R.color.ok))
        } else {
            tvModuleInfo.text = "尚未配置加速模块（请点击【在线获取最新】或【本地导入】）"
            tvModuleInfo.setTextColor(getColor(R.color.warn))
        }
    }

    private fun showInstalledAppPicker() {
        val preferred = listOf("com.dena.skyleap", "mark.via.gp", "mark.via", "com.watanuki.tarou")
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        val items = resolved
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != packageName && it.packageName != ApkInspector.EXPECTED_MODULE_PACKAGE }
            .sortedWith(compareBy<android.content.pm.ApplicationInfo> {
                val idx = preferred.indexOf(it.packageName)
                if (idx >= 0) idx else 100
            }.thenBy { pm.getApplicationLabel(it).toString().lowercase(Locale.ROOT) })

        if (items.isEmpty()) {
            toast("未找到可选的已安装应用")
            return
        }

        val labels = items.map { info ->
            val label = pm.getApplicationLabel(info).toString()
            val tag = if (info.packageName in preferred) " [推荐]" else ""
            "$label$tag\n${info.packageName}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("选择已安装浏览器")
            .setItems(labels) { _, which ->
                val appInfo = items[which]
                lifecycleScope.launch {
                    loadTargetFromInstalledApp(appInfo.packageName)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private suspend fun loadTargetFromInstalledApp(pkgName: String) {
        runCatching {
            withContext(Dispatchers.IO) {
                val pm = packageManager
                val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getApplicationInfo(pkgName, PackageManager.ApplicationInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(pkgName, 0)
                }
                inputDir.deleteRecursively()
                inputDir.mkdirs()

                val copied = mutableListOf<File>()
                val baseSrc = File(appInfo.sourceDir)
                val baseDst = inputDir.resolve("base.apk")
                baseSrc.copyTo(baseDst, overwrite = true)
                copied.add(baseDst)

                appInfo.splitSourceDirs?.forEachIndexed { idx, path ->
                    val src = File(path)
                    val dst = inputDir.resolve(src.name.ifEmpty { "split_$idx.apk" })
                    src.copyTo(dst, overwrite = true)
                    copied.add(dst)
                }
                val inspection = ApkInspector.inspectApks(copied)
                copied to inspection
            }
        }.onSuccess { (files, inspection) ->
            applySelectedTarget(files, inspection)
        }.onFailure { e ->
            appendLog("[-] 读取已安装应用失败: ${e.message}")
            toast("读取失败: ${e.message}")
        }
    }

    private suspend fun loadTargetFromUri(uri: Uri) {
        runCatching {
            withContext(Dispatchers.IO) {
                inputDir.deleteRecursively()
                inputDir.mkdirs()

                val displayName = (queryDisplayName(uri) ?: "input.apk").lowercase(Locale.ROOT)
                val collected = mutableListOf<File>()

                if (displayName.endsWith(".apks") || displayName.endsWith(".xapk") || displayName.endsWith(".zip")) {
                    val canonicalBase = inputDir.canonicalPath + File.separator
                    var extractedBytes = 0L
                    val buf = ByteArray(64 * 1024)
                    contentResolver.openInputStream(uri)?.use { raw ->
                        ZipInputStream(raw.buffered()).use { zip ->
                            while (true) {
                                val entry = zip.nextEntry ?: break
                                if (entry.isDirectory || !entry.name.lowercase(Locale.ROOT).endsWith(".apk")) {
                                    zip.closeEntry()
                                    continue
                                }
                                val flatName = File(entry.name).name
                                val outFile = File(inputDir, flatName)
                                if (!outFile.canonicalPath.startsWith(canonicalBase)) {
                                    zip.closeEntry()
                                    continue
                                }
                                FileOutputStream(outFile).use { out ->
                                    while (true) {
                                        val n = zip.read(buf)
                                        if (n <= 0) break
                                        extractedBytes += n
                                        require(extractedBytes <= 2L * 1024L * 1024L * 1024L) { "压缩包解压总大小超限" }
                                        out.write(buf, 0, n)
                                    }
                                }
                                collected.add(outFile)
                                zip.closeEntry()
                            }
                        }
                    } ?: error("无法读取所选文件")
                    require(collected.isNotEmpty()) { "压缩包中未找到 .apk 文件" }
                } else {
                    val dest = inputDir.resolve("base.apk")
                    copyUriToFile(uri, dest)
                    collected.add(dest)
                }

                val inspection = ApkInspector.inspectApks(collected)
                collected to inspection
            }
        }.onSuccess { (files, inspection) ->
            applySelectedTarget(files, inspection)
        }.onFailure { e ->
            appendLog("[-] 解析安装包失败: ${e.message}")
            toast("解析失败: ${e.message}")
        }
    }

    private fun applySelectedTarget(files: List<File>, inspection: PackageInspection) {
        selectedInputApks = files
        selectedInspection = inspection
        lastOutputApks = emptyList()
        btnInstall.isEnabled = false
        btnExport.isEnabled = false
        tvOutputInfo.visibility = View.GONE

        val typeStr = if (inspection.isSplit) "Split APK (${inspection.totalApks} 个分包)" else "单包 APK"
        val patchedTag = if (inspection.isAlreadyPatched) "\n状态: 检测到已修补（开始时将自动还原原始包再修补）" else ""
        val engineTag = if (inspection.isSystemWebView) "\n内核: Android 系统原生 WebView（支持）" else "\n警告: ${inspection.unsupportedReason}"
        tvTargetInfo.text = "${inspection.packageName} v${inspection.versionName}\n结构: $typeStr\nSDK: min=${inspection.minSdkVersion} / target=${inspection.targetSdkVersion}$patchedTag$engineTag"
        tvTargetInfo.setTextColor(getColor(if (inspection.isSystemWebView) R.color.fg_primary else R.color.err))
        appendLog("[+] 已加载目标: ${inspection.packageName} v${inspection.versionName} ($typeStr, targetSdk=${inspection.targetSdkVersion})")
    }

    private fun startPatch() {
        val moduleStatus = moduleManager.getCurrentModule()
        val moduleFile = moduleStatus.file
        if (moduleFile == null) {
            toast("请先获取或导入 Xposed 加速模块")
            return
        }
        val inputFiles = selectedInputApks
        val inspection = selectedInspection
        if (inputFiles.isEmpty() || inspection == null) {
            toast("请先选择目标浏览器或 APK")
            return
        }
        if (!inspection.isSystemWebView) {
            toast(inspection.unsupportedReason ?: "不支持该浏览器内核")
            return
        }

        val options = LspatchOptions(
            overrideTargetSdk28 = swTargetSdk28.isChecked,
            appLabel = etAppLabel.text?.toString().orEmpty()
        )

        btnPatch.text = getString(R.string.btn_cancel)
        btnInstall.isEnabled = false
        btnExport.isEnabled = false
        btnUpdateModule.isEnabled = false
        btnImportModule.isEnabled = false
        btnPickInstalled.isEnabled = false
        btnPickFile.isEnabled = false
        tvOutputInfo.visibility = View.GONE

        activePatchJob = lifecycleScope.launch {
            try {
                val startMs = System.currentTimeMillis()
                val runtime = runtimeManager.ensureReady(::appendLog)
                val cleanInputs = withContext(Dispatchers.IO) {
                    PackageUnwrapper.unwrapIfNeeded(inputFiles, workRoot, ::appendLog)
                }
                val outputs = patchRunner.run(
                    runtime = runtime,
                    moduleApk = moduleFile,
                    inputApks = cleanInputs,
                    outputDir = outputDir,
                    options = options,
                    onLog = ::appendLog
                )
                val elapsed = System.currentTimeMillis() - startMs
                val totalMb = outputs.sumOf { it.length() }.toDouble() / (1024.0 * 1024.0)
                val verified = withContext(Dispatchers.IO) { ApkInspector.inspectApks(outputs) }

                lastOutputApks = outputs
                btnInstall.isEnabled = true
                btnExport.isEnabled = true
                tvOutputInfo.visibility = View.VISIBLE
                tvOutputInfo.text = String.format(
                    Locale.US,
                    "修补完成：共 %d 个文件 (%.1f MB)，耗时 %.1f 秒，输出 targetSdk=%d",
                    outputs.size, totalMb, elapsed / 1000.0, verified.targetSdkVersion
                )
                appendLog(String.format(Locale.US, "[+] 全部完成！耗时 %.2fs，输出 targetSdk=%d", elapsed / 1000.0, verified.targetSdkVersion))
                toast("修补完成")
            } catch (_: CancellationException) {
                appendLog("[*] 修补任务已取消")
            } catch (e: Throwable) {
                appendLog("[-] 修补失败: ${e.message}")
                toast("修补失败")
            } finally {
                btnPatch.text = getString(R.string.btn_patch)
                btnUpdateModule.isEnabled = true
                btnImportModule.isEnabled = true
                btnPickInstalled.isEnabled = true
                btnPickFile.isEnabled = true
                activePatchJob = null
            }
        }
    }

    private suspend fun copyUriToFile(uri: Uri, dest: File) = withContext(Dispatchers.IO) {
        dest.parentFile?.mkdirs()
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        } ?: error("无法打开所选文件")
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    private fun appendLog(line: String) {
        runOnUiThread {
            if (logLines.size >= 200) logLines.removeFirst()
            logLines.addLast(line)
            tvLogs.text = logLines.joinToString("\n")
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
