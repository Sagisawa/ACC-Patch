package com.sagisawa.accmobile

import android.app.ActivityManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.sagisawa.accmobile.apk.ApkInspector
import com.sagisawa.accmobile.apk.ApksBundler
import com.sagisawa.accmobile.apk.PackageInspection
import com.sagisawa.accmobile.apk.PackageUnwrapper
import com.sagisawa.accmobile.install.InstallResultReceiver
import com.sagisawa.accmobile.install.PackageInstallerHelper
import com.sagisawa.accmobile.module.ModuleManager
import com.sagisawa.accmobile.module.ModuleVersionComparator
import com.sagisawa.accmobile.module.RemoteModuleInfo
import com.sagisawa.accmobile.runtime.JvmRuntimeManager
import com.sagisawa.accmobile.runtime.LspatchHeapPolicy
import com.sagisawa.accmobile.runtime.LspatchOptions
import com.sagisawa.accmobile.runtime.LspatchRunner
import com.sagisawa.accmobile.ui.AppPickerBottomSheet
import com.sagisawa.accmobile.ui.InstalledAppFilter
import com.sagisawa.accmobile.ui.InstalledAppItem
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

    private lateinit var tvAppVersionTag: TextView
    private lateinit var targetStage: LinearLayout
    private lateinit var targetIconFrame: FrameLayout
    private lateinit var ivTargetIcon: ImageView
    private lateinit var tvTargetTitle: TextView
    private lateinit var tvTargetSubtitle: TextView
    private lateinit var targetMetaRow: LinearLayout
    private lateinit var tvTargetPillStruct: TextView
    private lateinit var tvTargetPillSdk: TextView
    private lateinit var tvTargetPillPatched: TextView
    private lateinit var tvTargetNote: TextView
    private lateinit var tvTargetWarning: TextView
    private lateinit var btnPickInstalled: MaterialButton
    private lateinit var btnPickFile: MaterialButton

    private lateinit var tvModuleBadge: TextView
    private lateinit var tvModuleSub: TextView
    private lateinit var btnUpdateModule: MaterialButton
    private lateinit var btnImportModule: MaterialButton

    private lateinit var swTargetSdk28: MaterialSwitch
    private lateinit var etAppLabel: EditText

    private lateinit var logToggleRow: LinearLayout
    private lateinit var tvLogCount: TextView
    private lateinit var btnClearLogs: MaterialButton
    private lateinit var ivLogChevron: ImageView
    private lateinit var logScroll: ScrollView
    private lateinit var tvLogs: TextView

    private lateinit var patchProgressBar: LinearProgressIndicator
    private lateinit var tvOutputInfo: TextView
    private lateinit var btnPatch: MaterialButton
    private lateinit var postPatchActions: LinearLayout
    private lateinit var btnInstall: MaterialButton
    private lateinit var btnExport: MaterialButton
    private lateinit var btnRepatch: MaterialButton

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
    private var latestRemoteModule: RemoteModuleInfo? = null
    private var logsExpanded = false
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
                expandLogs(true)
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
                    appendLog("[+] 已导出到所选位置")
                    toast("导出成功")
                }
            }.onFailure { e ->
                withContext(Dispatchers.Main) {
                    expandLogs(true)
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

        val scrollContent = findViewById<LinearLayout>(R.id.scrollContent)
        val bottomDock = findViewById<LinearLayout>(R.id.bottomDock)
        val density = resources.displayMetrics.density
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rootContainer)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            scrollContent.setPadding(
                (16 * density).toInt() + bars.left,
                (14 * density).toInt() + bars.top,
                (16 * density).toInt() + bars.right,
                (20 * density).toInt()
            )
            bottomDock.setPadding(
                bars.left,
                0,
                bars.right,
                bars.bottom
            )
            insets
        }

        runtimeManager = JvmRuntimeManager(applicationContext)
        moduleManager = ModuleManager(applicationContext)

        bindViews()
        bindActions()

        runCatching {
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            tvAppVersionTag.text = "v${pi.versionName}"
        }

        InstallResultReceiver.listener = { success, msg ->
            runOnUiThread {
                if (!success) expandLogs(true)
                appendLog(if (success) "[+] $msg" else "[-] $msg")
                toast(msg)
            }
        }

        refreshModuleUi()
        silentCheckModuleUpdate()

        appendLog("[*] ACC Patch ready (ABI=${Build.SUPPORTED_ABIS.joinToString(",")}, Android ${Build.VERSION.RELEASE} API ${Build.VERSION.SDK_INT})")
        if (!runtimeManager.isAbiSupported) {
            expandLogs(true)
            appendLog("[-] 当前设备不支持 arm64-v8a，无法运行内置修补核心")
            btnPatch.isEnabled = false
        }
    }

    override fun onDestroy() {
        InstallResultReceiver.listener = null
        patchRunner.cancel()
        super.onDestroy()
    }

    private fun bindViews() {
        tvAppVersionTag = findViewById(R.id.tvAppVersionTag)
        targetStage = findViewById(R.id.targetStage)
        targetIconFrame = findViewById(R.id.targetIconFrame)
        ivTargetIcon = findViewById(R.id.ivTargetIcon)
        tvTargetTitle = findViewById(R.id.tvTargetTitle)
        tvTargetSubtitle = findViewById(R.id.tvTargetSubtitle)
        targetMetaRow = findViewById(R.id.targetMetaRow)
        tvTargetPillStruct = findViewById(R.id.tvTargetPillStruct)
        tvTargetPillSdk = findViewById(R.id.tvTargetPillSdk)
        tvTargetPillPatched = findViewById(R.id.tvTargetPillPatched)
        tvTargetNote = findViewById(R.id.tvTargetNote)
        tvTargetWarning = findViewById(R.id.tvTargetWarning)
        btnPickInstalled = findViewById(R.id.btnPickInstalled)
        btnPickFile = findViewById(R.id.btnPickFile)

        tvModuleBadge = findViewById(R.id.tvModuleBadge)
        tvModuleSub = findViewById(R.id.tvModuleSub)
        btnUpdateModule = findViewById(R.id.btnUpdateModule)
        btnImportModule = findViewById(R.id.btnImportModule)

        swTargetSdk28 = findViewById(R.id.swTargetSdk28)
        etAppLabel = findViewById(R.id.etAppLabel)

        logToggleRow = findViewById(R.id.logToggleRow)
        tvLogCount = findViewById(R.id.tvLogCount)
        btnClearLogs = findViewById(R.id.btnClearLogs)
        ivLogChevron = findViewById(R.id.ivLogChevron)
        logScroll = findViewById(R.id.logScroll)
        tvLogs = findViewById(R.id.tvLogs)

        patchProgressBar = findViewById(R.id.patchProgressBar)
        tvOutputInfo = findViewById(R.id.tvOutputInfo)
        btnPatch = findViewById(R.id.btnPatch)
        postPatchActions = findViewById(R.id.postPatchActions)
        btnInstall = findViewById(R.id.btnInstall)
        btnExport = findViewById(R.id.btnExport)
        btnRepatch = findViewById(R.id.btnRepatch)
    }

    private fun bindActions() {
        targetStage.setOnClickListener {
            showInstalledAppPicker()
        }

        btnPickInstalled.setOnClickListener {
            showInstalledAppPicker()
        }

        btnPickFile.setOnClickListener {
            pickTargetFileLauncher.launch(arrayOf("*/*"))
        }

        btnUpdateModule.setOnClickListener {
            btnUpdateModule.isEnabled = false
            tvModuleBadge.text = "下载中"
            tvModuleBadge.setBackgroundResource(R.drawable.bg_badge_soft)
            tvModuleBadge.setTextColor(getColor(R.color.accent))
            lifecycleScope.launch {
                runCatching {
                    moduleManager.downloadLatestFromGitHub(knownRemote = null, onLog = ::appendLog)
                }.onSuccess {
                    latestRemoteModule = null
                    refreshModuleUi(verifiedUpToDate = true)
                    toast("模块已更新")
                }.onFailure { e ->
                    refreshModuleUi()
                    expandLogs(true)
                    appendLog("[-] 在线更新模块失败: ${e.message}")
                    toast("更新失败: ${e.message}")
                }
                btnUpdateModule.isEnabled = activePatchJob?.isActive != true
            }
        }

        btnImportModule.setOnClickListener {
            pickModuleLauncher.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream", "*/*"))
        }

        swTargetSdk28.setOnCheckedChangeListener { _, _ ->
            selectedInspection?.let { updateTargetSdkPill(it) }
        }

        logToggleRow.setOnClickListener {
            expandLogs(!logsExpanded)
        }

        btnClearLogs.setOnClickListener {
            logLines.clear()
            tvLogs.text = ""
            updateLogSummary()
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
            promptAndInstall()
        }

        btnExport.setOnClickListener {
            startExport()
        }

        btnRepatch.setOnClickListener {
            startPatch()
        }
    }

    private fun expandLogs(expand: Boolean) {
        logsExpanded = expand
        logScroll.visibility = if (expand) View.VISIBLE else View.GONE
        btnClearLogs.visibility = if (expand) View.VISIBLE else View.GONE
        ivLogChevron.animate().rotation(if (expand) 180f else 0f).setDuration(150).start()
        updateLogSummary()
        if (expand) {
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun updateLogSummary() {
        tvLogCount.text = if (logsExpanded) {
            "${logLines.size} 行"
        } else {
            if (logLines.isEmpty()) "点击展开" else "${logLines.size} 行 · 点击展开"
        }
    }

    private fun refreshModuleUi(verifiedUpToDate: Boolean = false) {
        val status = moduleManager.getCurrentModule()
        if (status.file == null) {
            tvModuleBadge.text = "未配置"
            tvModuleBadge.setBackgroundResource(R.drawable.bg_status_warn)
            tvModuleBadge.setTextColor(getColor(R.color.warn))
            tvModuleSub.text = "点击「更新」自动获取最新模块"
            btnUpdateModule.setTextColor(getColor(R.color.accent))
            return
        }

        val shortSource = when {
            status.sourceLabel.startsWith("GitHub Release") -> "GitHub 官方发布"
            else -> status.sourceLabel
        }
        tvModuleSub.text = "v${status.versionName} · $shortSource"
        val remote = latestRemoteModule
        when {
            remote != null && ModuleVersionComparator.isRemoteNewer(status.versionName, remote.versionName) -> {
                tvModuleBadge.text = "新版 v${remote.versionName}"
                tvModuleBadge.setBackgroundResource(R.drawable.bg_status_warn)
                tvModuleBadge.setTextColor(getColor(R.color.warn))
                btnUpdateModule.setTextColor(getColor(R.color.warn))
            }
            verifiedUpToDate || remote != null -> {
                tvModuleBadge.text = "已是最新"
                tvModuleBadge.setBackgroundResource(R.drawable.bg_status_ok)
                tvModuleBadge.setTextColor(getColor(R.color.ok))
                btnUpdateModule.setTextColor(getColor(R.color.accent))
            }
            else -> {
                tvModuleBadge.text = "就绪"
                tvModuleBadge.setBackgroundResource(R.drawable.bg_status_ok)
                tvModuleBadge.setTextColor(getColor(R.color.ok))
                btnUpdateModule.setTextColor(getColor(R.color.accent))
            }
        }
    }

    private fun silentCheckModuleUpdate() {
        lifecycleScope.launch {
            val remote = moduleManager.checkLatestRelease() ?: return@launch
            latestRemoteModule = remote
            refreshModuleUi()
            val local = moduleManager.getCurrentModule()
            if (local.file != null && ModuleVersionComparator.isRemoteNewer(local.versionName, remote.versionName)) {
                appendLog("[*] 检测到加速模块新版 ${remote.tag}（当前 v${local.versionName}），可点击【更新】升级")
            }
        }
    }

    private fun promptAndInstall() {
        val outputs = lastOutputApks
        if (outputs.isEmpty()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("需要安装权限")
                .setMessage("请允许本应用安装未知应用，然后返回再次点击【立即安装】。")
                .setPositiveButton("去授权") { _, _ ->
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        val pkgName = selectedInspection?.packageName.orEmpty()
        val msg = if (pkgName == "com.dena.skyleap") {
            "修补包使用本地密钥重签名，与官方签名不同。若手机已安装官方正版 SkyLeap，请先卸载正版再继续安装（否则会报签名冲突）。"
        } else {
            "即将安装修补后的安装包（共 ${outputs.size} 个文件）。若与已安装版本签名不同，请先卸载原版。"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("确认安装")
            .setMessage(msg)
            .setPositiveButton("继续安装") { _, _ ->
                lifecycleScope.launch {
                    runCatching {
                        PackageInstallerHelper.installApks(this@MainActivity, outputs, ::appendLog)
                    }.onFailure { e ->
                        expandLogs(true)
                        appendLog("[-] 提交安装失败: ${e.message}")
                        toast("安装失败: ${e.message}")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startExport() {
        val outputs = lastOutputApks
        if (outputs.isEmpty()) return
        val pkg = selectedInspection?.packageName?.ifEmpty { "patched" } ?: "patched"
        val ver = selectedInspection?.versionName?.ifEmpty { "1.0" } ?: "1.0"
        val ext = if (outputs.size > 1) "apks" else "apk"
        exportDocumentLauncher.launch("${pkg}_v${ver}_patched.$ext")
    }

    private fun showPatchSuccessDialog(
        outputs: List<File>,
        totalMb: Double,
        elapsedMs: Long,
        verified: PackageInspection
    ) {
        val summary = String.format(
            Locale.US,
            "共生成 %d 个文件（%.1f MB），耗时 %.1f 秒，输出 targetSdk=%d。",
            outputs.size, totalMb, elapsedMs / 1000.0, verified.targetSdkVersion
        )
        val sdkNote = if (verified.targetSdkVersion >= 29) {
            "\n\n注意：当前输出 targetSdk >= 29，在 Android 10+ 上可能导致内嵌核心无法启动。"
        } else {
            ""
        }
        val signNote = if (verified.packageName == "com.dena.skyleap") {
            "\n提示：若手机上安装的是官方原版 SkyLeap，安装前需先卸载原版（签名不同无法直接覆盖）。"
        } else {
            "\n提示：若与已安装版本签名不同，安装前需先卸载原版。"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("修补完成，请安装以生效")
            .setMessage("$summary\n\n修补包尚未自动安装，需要安装到手机后加速模块才会生效。$signNote$sdkNote")
            .setPositiveButton("立即安装") { _, _ -> promptAndInstall() }
            .setNeutralButton("导出保存") { _, _ -> startExport() }
            .setNegativeButton("稍后再说", null)
            .show()
    }

    private fun showInstalledAppPicker() {
        btnPickInstalled.isEnabled = false
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                val pm = packageManager
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, 0)
                }
                val preferred = InstalledAppFilter.PREFERRED_PACKAGES
                resolved
                    .map { it.activityInfo.applicationInfo }
                    .distinctBy { it.packageName }
                    .filter { it.packageName != packageName && it.packageName != ApkInspector.EXPECTED_MODULE_PACKAGE }
                    .map { appInfo ->
                        val label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                            .getOrDefault(appInfo.packageName)
                        val version = runCatching {
                            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                pm.getPackageInfo(appInfo.packageName, PackageManager.PackageInfoFlags.of(0))
                            } else {
                                @Suppress("DEPRECATION")
                                pm.getPackageInfo(appInfo.packageName, 0)
                            }
                            pi.versionName.orEmpty()
                        }.getOrDefault("")
                        val idx = preferred.indexOf(appInfo.packageName)
                        InstalledAppItem(
                            packageName = appInfo.packageName,
                            label = label,
                            versionName = version,
                            isRecommended = idx >= 0,
                            recommendedRank = if (idx >= 0) idx else Int.MAX_VALUE,
                            isSplit = !appInfo.splitSourceDirs.isNullOrEmpty()
                        )
                    }
            }
            btnPickInstalled.isEnabled = activePatchJob?.isActive != true

            if (items.isEmpty()) {
                toast("未找到可选的已安装应用")
                return@launch
            }

            AppPickerBottomSheet.show(
                context = this@MainActivity,
                scope = lifecycleScope,
                items = items
            ) { selected ->
                lifecycleScope.launch {
                    loadTargetFromInstalledApp(selected.packageName, selected.label)
                }
            }
        }
    }

    private suspend fun loadTargetFromInstalledApp(pkgName: String, displayLabel: String) {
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
                val icon = runCatching { pm.getApplicationIcon(appInfo) }.getOrNull()
                Triple(copied, inspection, icon)
            }
        }.onSuccess { (files, inspection, icon) ->
            applySelectedTarget(files, inspection, displayLabel, icon)
        }.onFailure { e ->
            expandLogs(true)
            appendLog("[-] 读取已安装应用失败: ${e.message}")
            toast("读取失败: ${e.message}")
        }
    }

    private suspend fun loadTargetFromUri(uri: Uri) {
        runCatching {
            withContext(Dispatchers.IO) {
                inputDir.deleteRecursively()
                inputDir.mkdirs()

                val displayName = queryDisplayName(uri) ?: "input.apk"
                val lowerName = displayName.lowercase(Locale.ROOT)
                val collected = mutableListOf<File>()

                if (lowerName.endsWith(".apks") || lowerName.endsWith(".xapk") || lowerName.endsWith(".zip")) {
                    val canonicalBase = inputDir.canonicalPath + File.separator
                    val usedNames = mutableSetOf<String>()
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
                                val rawFlat = File(entry.name).name
                                if (rawFlat.isEmpty()) {
                                    zip.closeEntry()
                                    continue
                                }
                                var flatName = rawFlat
                                if (!usedNames.add(flatName.lowercase(Locale.ROOT))) {
                                    val stem = rawFlat.substringBeforeLast('.')
                                    var suffix = 1
                                    do {
                                        flatName = "${stem}_$suffix.apk"
                                        suffix++
                                    } while (!usedNames.add(flatName.lowercase(Locale.ROOT)))
                                }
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
                val icon = runCatching {
                    val pm = packageManager
                    val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getPackageArchiveInfo(collected.first().absolutePath, PackageManager.PackageInfoFlags.of(0))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getPackageArchiveInfo(collected.first().absolutePath, 0)
                    }
                    pi?.applicationInfo?.let { ai ->
                        ai.sourceDir = collected.first().absolutePath
                        ai.publicSourceDir = collected.first().absolutePath
                        pm.getApplicationIcon(ai)
                    }
                }.getOrNull()
                Triple(collected, inspection, icon)
            }
        }.onSuccess { (files, inspection, icon) ->
            applySelectedTarget(files, inspection, inspection.packageName, icon)
        }.onFailure { e ->
            expandLogs(true)
            appendLog("[-] 解析安装包失败: ${e.message}")
            toast("解析失败: ${e.message}")
        }
    }

    private fun applySelectedTarget(
        files: List<File>,
        inspection: PackageInspection,
        displayTitle: String,
        icon: Drawable?
    ) {
        selectedInputApks = files
        selectedInspection = inspection
        lastOutputApks = emptyList()
        showIdleDock()

        val iconPx = (56 * resources.displayMetrics.density).toInt()
        if (icon != null) {
            targetIconFrame.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            ivTargetIcon.layoutParams = FrameLayout.LayoutParams(iconPx, iconPx)
            ivTargetIcon.setImageDrawable(icon)
        } else {
            targetIconFrame.setBackgroundResource(R.drawable.bg_icon_tile)
            val smallPx = (26 * resources.displayMetrics.density).toInt()
            ivTargetIcon.layoutParams = FrameLayout.LayoutParams(smallPx, smallPx).apply {
                gravity = android.view.Gravity.CENTER
            }
            ivTargetIcon.setImageResource(R.drawable.ic_file)
        }

        tvTargetTitle.text = displayTitle.ifEmpty { inspection.packageName }
        tvTargetSubtitle.text = "${inspection.packageName}  v${inspection.versionName}"

        targetMetaRow.visibility = View.VISIBLE
        tvTargetPillStruct.text = if (inspection.isSplit) "分包 ${inspection.totalApks}" else "单包 APK"
        updateTargetSdkPill(inspection)
        tvTargetPillPatched.visibility = if (inspection.isAlreadyPatched) View.VISIBLE else View.GONE

        if (inspection.isSystemWebView) {
            tvTargetWarning.visibility = View.GONE
            tvTargetNote.visibility = if (inspection.packageName != "com.dena.skyleap") View.VISIBLE else View.GONE
            btnPatch.isEnabled = runtimeManager.isAbiSupported
        } else {
            tvTargetNote.visibility = View.GONE
            tvTargetWarning.visibility = View.VISIBLE
            tvTargetWarning.text = inspection.unsupportedReason ?: "不支持该浏览器内核"
            btnPatch.isEnabled = false
        }

        appendLog("[+] 已加载目标: ${inspection.packageName} v${inspection.versionName} (${tvTargetPillStruct.text}, targetSdk=${inspection.targetSdkVersion})")
    }

    private fun updateTargetSdkPill(inspection: PackageInspection) {
        val current = inspection.targetSdkVersion
        if (swTargetSdk28.isChecked && current != 28) {
            tvTargetPillSdk.text = "SDK $current → 28"
            tvTargetPillSdk.setBackgroundResource(R.drawable.bg_status_ok)
            tvTargetPillSdk.setTextColor(getColor(R.color.ok))
        } else {
            tvTargetPillSdk.text = "SDK $current"
            val warn = current >= 29
            tvTargetPillSdk.setBackgroundResource(if (warn) R.drawable.bg_status_warn else R.drawable.bg_status_ok)
            tvTargetPillSdk.setTextColor(getColor(if (warn) R.color.warn else R.color.ok))
        }
    }

    private fun showIdleDock() {
        patchProgressBar.visibility = View.GONE
        tvOutputInfo.visibility = View.GONE
        postPatchActions.visibility = View.GONE
        btnPatch.visibility = View.VISIBLE
        btnPatch.text = getString(R.string.btn_patch)
        btnPatch.isEnabled = runtimeManager.isAbiSupported && (selectedInspection?.isSystemWebView != false)
    }

    private fun showRunningDock() {
        patchProgressBar.visibility = View.VISIBLE
        tvOutputInfo.visibility = View.GONE
        postPatchActions.visibility = View.GONE
        btnPatch.visibility = View.VISIBLE
        btnPatch.isEnabled = true
        btnPatch.text = getString(R.string.btn_cancel)
    }

    private fun showDoneDock(summary: String) {
        patchProgressBar.visibility = View.GONE
        btnPatch.visibility = View.GONE
        tvOutputInfo.visibility = View.VISIBLE
        tvOutputInfo.text = summary
        postPatchActions.visibility = View.VISIBLE
    }

    private fun setInputsEnabled(enabled: Boolean) {
        targetStage.isEnabled = enabled
        btnUpdateModule.isEnabled = enabled
        btnImportModule.isEnabled = enabled
        btnPickInstalled.isEnabled = enabled
        btnPickFile.isEnabled = enabled
        swTargetSdk28.isEnabled = enabled
        etAppLabel.isEnabled = enabled
    }

    private fun startPatch() {
        val moduleStatus = moduleManager.getCurrentModule()
        val moduleFile = moduleStatus.file
        if (moduleFile == null) {
            toast("请先点击【更新】获取或导入加速模块")
            return
        }
        val inputFiles = selectedInputApks
        val inspection = selectedInspection
        if (inputFiles.isEmpty() || inspection == null) {
            showInstalledAppPicker()
            return
        }
        if (!inspection.isSystemWebView) {
            toast(inspection.unsupportedReason ?: "不支持该浏览器内核")
            return
        }

        val totalInputBytes = inputFiles.sumOf { it.length() }
        val usableBytes = cacheDir.usableSpace
        val minRequiredBytes = maxOf(120L * 1024L * 1024L, totalInputBytes * 3L)
        if (usableBytes in 1 until minRequiredBytes) {
            val freeMb = usableBytes / (1024L * 1024L)
            val needMb = minRequiredBytes / (1024L * 1024L)
            expandLogs(true)
            appendLog("[-] 可用存储空间不足：当前 ${freeMb} MB，建议至少预留 ${needMb} MB")
            toast("存储空间不足（需约 ${needMb} MB）")
            return
        }

        val memInfo = ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(memInfo)
        val totalRamMb = memInfo.totalMem / (1024L * 1024L)
        val heapMb = LspatchHeapPolicy.chooseHeapMb(totalInputBytes, totalRamMb)

        val options = LspatchOptions(
            overrideTargetSdk28 = swTargetSdk28.isChecked,
            appLabel = etAppLabel.text?.toString().orEmpty(),
            maxHeapMb = heapMb
        )

        showRunningDock()
        setInputsEnabled(false)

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
                val summary = String.format(
                    Locale.US,
                    "修补完成 · %d 个文件 · %.1f MB · %.1fs · targetSdk=%d（需安装生效）",
                    outputs.size, totalMb, elapsed / 1000.0, verified.targetSdkVersion
                )
                showDoneDock(summary)
                appendLog(String.format(Locale.US, "[+] 全部完成！耗时 %.2fs，输出 targetSdk=%d（请安装修补包以生效）", elapsed / 1000.0, verified.targetSdkVersion))
                showPatchSuccessDialog(outputs, totalMb, elapsed, verified)
            } catch (_: CancellationException) {
                showIdleDock()
                appendLog("[*] 修补任务已取消")
            } catch (e: Throwable) {
                showIdleDock()
                expandLogs(true)
                appendLog("[-] 修补失败: ${e.message}")
                toast("修补失败，已展开日志")
            } finally {
                setInputsEnabled(true)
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
            updateLogSummary()
            if (logsExpanded) {
                logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
