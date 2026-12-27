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
import com.sagisawa.accmobile.apk.ModuleValidationException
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
                val name = queryDisplayName(uri) ?: getString(R.string.local_apk_fallback)
                val status = moduleManager.importLocalModule(temp, "local_import:$name")
                temp.delete()
                refreshModuleUi()
                appendLog(getString(R.string.log_module_imported, status.versionName, status.versionCode))
            }.onFailure { e ->
                val msg = formatError(e)
                expandLogs(true)
                appendLog(getString(R.string.log_module_import_failed, msg))
                toast(getString(R.string.toast_import_failed, msg))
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
                } ?: error(getString(R.string.err_cannot_write_file))
                withContext(Dispatchers.Main) {
                    appendLog(getString(R.string.log_export_success))
                    toast(getString(R.string.toast_export_success))
                }
            }.onFailure { e ->
                val msg = formatError(e)
                withContext(Dispatchers.Main) {
                    expandLogs(true)
                    appendLog(getString(R.string.log_export_failed, msg))
                    toast(getString(R.string.toast_export_failed, msg))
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
            tvAppVersionTag.text = getString(R.string.version_tag, pi.versionName.orEmpty())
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

        appendLog(getString(R.string.log_ready, Build.SUPPORTED_ABIS.joinToString(","), Build.VERSION.RELEASE, Build.VERSION.SDK_INT))
        if (!runtimeManager.isAbiSupported) {
            expandLogs(true)
            appendLog(getString(R.string.log_abi_unsupported))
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
            tvModuleBadge.text = getString(R.string.module_badge_downloading)
            tvModuleBadge.setBackgroundResource(R.drawable.bg_badge_soft)
            tvModuleBadge.setTextColor(getColor(R.color.accent))
            lifecycleScope.launch {
                runCatching {
                    val localVer = moduleManager.getCurrentModule().versionName
                    val knownNewer = latestRemoteModule?.takeIf {
                        localVer.isEmpty() || ModuleVersionComparator.isRemoteNewer(localVer, it.versionName)
                    }
                    moduleManager.downloadLatestFromGitHub(knownRemote = knownNewer, onLog = ::appendLog)
                }.onSuccess {
                    latestRemoteModule = null
                    refreshModuleUi(verifiedUpToDate = true)
                    toast(getString(R.string.toast_module_updated))
                }.onFailure { e ->
                    val msg = formatError(e)
                    refreshModuleUi()
                    expandLogs(true)
                    appendLog(getString(R.string.log_module_update_failed, msg))
                    toast(getString(R.string.toast_module_update_failed, msg))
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
                appendLog(getString(R.string.log_cancel_requested))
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
            resources.getQuantityString(R.plurals.logs_line_count, logLines.size, logLines.size)
        } else {
            if (logLines.isEmpty()) {
                getString(R.string.logs_tap_expand)
            } else {
                resources.getQuantityString(R.plurals.logs_line_count_collapsed, logLines.size, logLines.size)
            }
        }
    }

    private fun refreshModuleUi(verifiedUpToDate: Boolean = false) {
        val status = moduleManager.getCurrentModule()
        if (status.file == null) {
            tvModuleBadge.text = getString(R.string.module_badge_missing)
            tvModuleBadge.setBackgroundResource(R.drawable.bg_status_warn)
            tvModuleBadge.setTextColor(getColor(R.color.warn))
            tvModuleSub.text = getString(R.string.module_empty_desc)
            btnUpdateModule.setTextColor(getColor(R.color.accent))
            return
        }

        val shortSource = formatModuleSource(status.sourceLabel)
        tvModuleSub.text = getString(R.string.module_sub_format, status.versionName, shortSource)
        val remote = latestRemoteModule
        when {
            remote != null && ModuleVersionComparator.isRemoteNewer(status.versionName, remote.versionName) -> {
                tvModuleBadge.text = getString(R.string.module_badge_new_version, remote.versionName)
                tvModuleBadge.setBackgroundResource(R.drawable.bg_status_warn)
                tvModuleBadge.setTextColor(getColor(R.color.warn))
                btnUpdateModule.setTextColor(getColor(R.color.warn))
            }
            verifiedUpToDate || remote != null -> {
                tvModuleBadge.text = getString(R.string.module_badge_up_to_date)
                tvModuleBadge.setBackgroundResource(R.drawable.bg_status_ok)
                tvModuleBadge.setTextColor(getColor(R.color.ok))
                btnUpdateModule.setTextColor(getColor(R.color.accent))
            }
            else -> {
                tvModuleBadge.text = getString(R.string.module_badge_ready)
                tvModuleBadge.setBackgroundResource(R.drawable.bg_status_ok)
                tvModuleBadge.setTextColor(getColor(R.color.ok))
                btnUpdateModule.setTextColor(getColor(R.color.accent))
            }
        }
    }

    private fun formatModuleSource(raw: String): String = when {
        raw.startsWith("GitHub Release") -> getString(R.string.module_source_github)
        raw == "installed_module" || raw == "设备已安装模块" -> getString(R.string.module_source_installed)
        raw == "local_cache" || raw == "本地缓存" -> getString(R.string.module_source_cache)
        raw.startsWith("local_import:") -> getString(R.string.module_source_local_import, raw.removePrefix("local_import:"))
        raw.startsWith("本地导入 (") && raw.endsWith(")") ->
            getString(R.string.module_source_local_import, raw.removePrefix("本地导入 (").removeSuffix(")"))
        else -> raw
    }

    private fun formatUnsupportedReason(inspection: PackageInspection): String = when {
        inspection.unsupportedBrand != null -> getString(R.string.err_unsupported_brand, inspection.unsupportedBrand)
        inspection.unsupportedEngine != null -> getString(R.string.err_unsupported_engine, inspection.unsupportedEngine)
        else -> inspection.unsupportedReason ?: getString(R.string.err_unsupported_generic)
    }

    private fun formatError(e: Throwable): String = when (e) {
        is ModuleValidationException -> when (e.reason) {
            ModuleValidationException.Reason.MISSING_OR_EMPTY -> getString(R.string.err_module_missing_or_empty)
            ModuleValidationException.Reason.HOST_APP_SELECTED ->
                getString(R.string.err_module_is_host_app, ApkInspector.HOST_APP_PACKAGE, ApkInspector.EXPECTED_MODULE_PACKAGE)
            ModuleValidationException.Reason.PACKAGE_MISMATCH ->
                getString(R.string.err_module_package_mismatch, e.detail, ApkInspector.EXPECTED_MODULE_PACKAGE)
            ModuleValidationException.Reason.MISSING_XPOSED_META -> getString(R.string.err_module_missing_xposed_meta)
        }
        else -> e.message.orEmpty()
    }

    private fun silentCheckModuleUpdate() {
        lifecycleScope.launch {
            val remote = moduleManager.checkLatestRelease() ?: return@launch
            latestRemoteModule = remote
            refreshModuleUi()
            val local = moduleManager.getCurrentModule()
            if (local.file != null && ModuleVersionComparator.isRemoteNewer(local.versionName, remote.versionName)) {
                appendLog(getString(R.string.log_module_new_available, remote.tag, local.versionName))
            }
        }
    }

    private fun promptAndInstall() {
        val outputs = lastOutputApks
        if (outputs.isEmpty()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialog_perm_title)
                .setMessage(R.string.dialog_perm_message)
                .setPositiveButton(R.string.dialog_perm_grant) { _, _ ->
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
            return
        }
        val pkgName = selectedInspection?.packageName.orEmpty()
        val msg = if (pkgName == "com.dena.skyleap") {
            getString(R.string.dialog_install_skyleap_msg)
        } else {
            getString(R.string.dialog_install_generic_msg, outputs.size)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_install_title)
            .setMessage(msg)
            .setPositiveButton(R.string.dialog_install_confirm) { _, _ ->
                lifecycleScope.launch {
                    runCatching {
                        PackageInstallerHelper.installApks(this@MainActivity, outputs, ::appendLog)
                    }.onFailure { e ->
                        val err = formatError(e)
                        expandLogs(true)
                        appendLog(getString(R.string.log_install_submit_failed, err))
                        toast(getString(R.string.toast_install_submit_failed, err))
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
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
        val summary = getString(
            R.string.dialog_patch_done_summary,
            outputs.size,
            totalMb,
            elapsedMs / 1000.0,
            verified.targetSdkVersion
        )
        val sdkNote = if (verified.targetSdkVersion >= 29) {
            getString(R.string.dialog_patch_done_sdk_warn)
        } else {
            ""
        }
        val signNote = if (verified.packageName == "com.dena.skyleap") {
            getString(R.string.dialog_patch_done_sign_skyleap)
        } else {
            getString(R.string.dialog_patch_done_sign_generic)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_patch_done_title)
            .setMessage(getString(R.string.dialog_patch_done_body, summary, signNote, sdkNote))
            .setPositiveButton(R.string.btn_install) { _, _ -> promptAndInstall() }
            .setNeutralButton(R.string.dialog_patch_done_export) { _, _ -> startExport() }
            .setNegativeButton(R.string.dialog_patch_done_later, null)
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
                toast(getString(R.string.toast_no_installed_apps))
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
            val msg = formatError(e)
            expandLogs(true)
            appendLog(getString(R.string.log_load_app_failed, msg))
            toast(getString(R.string.toast_load_app_failed, msg))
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
                                        require(extractedBytes <= 2L * 1024L * 1024L * 1024L) { getString(R.string.err_archive_too_large) }
                                        out.write(buf, 0, n)
                                    }
                                }
                                collected.add(outFile)
                                zip.closeEntry()
                            }
                        }
                    } ?: error(getString(R.string.err_cannot_read_file))
                    require(collected.isNotEmpty()) { getString(R.string.err_archive_no_apk) }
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
            val msg = formatError(e)
            expandLogs(true)
            appendLog(getString(R.string.log_parse_failed, msg))
            toast(getString(R.string.toast_parse_failed, msg))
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
        tvTargetSubtitle.text = getString(R.string.target_subtitle_format, inspection.packageName, inspection.versionName)

        targetMetaRow.visibility = View.VISIBLE
        tvTargetPillStruct.text = if (inspection.isSplit) {
            getString(R.string.pill_split_count, inspection.totalApks)
        } else {
            getString(R.string.pill_single_apk)
        }
        updateTargetSdkPill(inspection)
        tvTargetPillPatched.visibility = if (inspection.isAlreadyPatched) View.VISIBLE else View.GONE

        if (inspection.isSystemWebView) {
            tvTargetWarning.visibility = View.GONE
            tvTargetNote.visibility = if (inspection.packageName != "com.dena.skyleap") View.VISIBLE else View.GONE
            btnPatch.isEnabled = runtimeManager.isAbiSupported
        } else {
            tvTargetNote.visibility = View.GONE
            tvTargetWarning.visibility = View.VISIBLE
            tvTargetWarning.text = formatUnsupportedReason(inspection)
            btnPatch.isEnabled = false
        }

        appendLog(
            getString(
                R.string.log_target_loaded,
                inspection.packageName,
                inspection.versionName,
                tvTargetPillStruct.text.toString(),
                inspection.targetSdkVersion
            )
        )
    }

    private fun updateTargetSdkPill(inspection: PackageInspection) {
        val current = inspection.targetSdkVersion
        if (swTargetSdk28.isChecked && current != 28) {
            tvTargetPillSdk.text = getString(R.string.pill_sdk_override, current)
            tvTargetPillSdk.setBackgroundResource(R.drawable.bg_status_ok)
            tvTargetPillSdk.setTextColor(getColor(R.color.ok))
        } else {
            tvTargetPillSdk.text = getString(R.string.pill_sdk, current)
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
            toast(getString(R.string.toast_module_required))
            return
        }
        val inputFiles = selectedInputApks
        val inspection = selectedInspection
        if (inputFiles.isEmpty() || inspection == null) {
            showInstalledAppPicker()
            return
        }
        if (!inspection.isSystemWebView) {
            toast(formatUnsupportedReason(inspection))
            return
        }

        val totalInputBytes = inputFiles.sumOf { it.length() }
        val usableBytes = cacheDir.usableSpace
        val minRequiredBytes = maxOf(120L * 1024L * 1024L, totalInputBytes * 3L)
        if (usableBytes in 1 until minRequiredBytes) {
            val freeMb = usableBytes / (1024L * 1024L)
            val needMb = minRequiredBytes / (1024L * 1024L)
            expandLogs(true)
            appendLog(getString(R.string.log_low_storage, freeMb, needMb))
            toast(getString(R.string.toast_low_storage, needMb))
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
        val unwrapMessages = PackageUnwrapper.Messages(
            start = getString(R.string.log_unwrap_start),
            done = { count -> getString(R.string.log_unwrap_done, count) },
            nested = { name -> getString(R.string.err_unwrap_nested, name) },
            cleanupFailed = { name -> getString(R.string.err_unwrap_cleanup, name) }
        )
        val lspatchMessages = LspatchRunner.Messages(
            noInput = getString(R.string.err_lspatch_no_input),
            starting = { count, maxHeap -> getString(R.string.log_lspatch_starting, count, maxHeap) },
            timeout = { min -> getString(R.string.err_lspatch_timeout, min) },
            exitError = { code, summary -> getString(R.string.err_lspatch_exit, code, summary) },
            noOutput = getString(R.string.err_lspatch_no_output),
            labelLeadingDash = getString(R.string.err_label_leading_dash),
            labelTooLong = getString(R.string.err_label_too_long),
            labelControlChar = getString(R.string.err_label_control_char)
        )

        showRunningDock()
        setInputsEnabled(false)

        activePatchJob = lifecycleScope.launch {
            try {
                val startMs = System.currentTimeMillis()
                val runtime = runtimeManager.ensureReady(::appendLog)
                val cleanInputs = withContext(Dispatchers.IO) {
                    PackageUnwrapper.unwrapIfNeeded(inputFiles, workRoot, ::appendLog, unwrapMessages)
                }
                val outputs = patchRunner.run(
                    runtime = runtime,
                    moduleApk = moduleFile,
                    inputApks = cleanInputs,
                    outputDir = outputDir,
                    options = options,
                    onLog = ::appendLog,
                    messages = lspatchMessages
                )
                val elapsed = System.currentTimeMillis() - startMs
                val totalMb = outputs.sumOf { it.length() }.toDouble() / (1024.0 * 1024.0)
                val verified = withContext(Dispatchers.IO) { ApkInspector.inspectApks(outputs) }

                lastOutputApks = outputs
                val summary = getString(
                    R.string.dock_patch_done_summary,
                    outputs.size,
                    totalMb,
                    elapsed / 1000.0,
                    verified.targetSdkVersion
                )
                showDoneDock(summary)
                appendLog(getString(R.string.log_patch_done, elapsed / 1000.0, verified.targetSdkVersion))
                showPatchSuccessDialog(outputs, totalMb, elapsed, verified)
            } catch (_: CancellationException) {
                showIdleDock()
                appendLog(getString(R.string.log_patch_cancelled))
            } catch (e: Throwable) {
                showIdleDock()
                expandLogs(true)
                appendLog(getString(R.string.log_patch_failed, formatError(e)))
                toast(getString(R.string.toast_patch_failed))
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
        } ?: error(getString(R.string.err_cannot_open_file))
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
