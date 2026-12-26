# accMobile (ACC Patch) 开发与治理规范 (AGENTS.md)

> 本规范为 `Sagisawa/accMobile` 仓库最高开发约束与事实来源 (Canonical Source of Truth)。
> 修改前必须对照自查；违背 P0 安全边界、签名连续性或测试诚信法则的改动必须立即回滚。

---

## 0. 项目定位与叙事原则

1. **项目定位**:
   - 产品名称: `ACC Patch` (`com.sagisawa.accmobile`)。
   - 定位: 面向 [GBF-Accelerator](https://github.com/Sagisawa/GBF-Accelerator) 的独立免 PC 安卓本地浏览器修补工具（GPL-3.0 协议，独立仓库，不并入桌面端 Go 仓库源码）。
   - 权威版本源: `app/build.gradle.kts` 中的 `versionCode` 与 `versionName`（布局内 `tvAppVersionTag` 使用 `tools:text`，运行时读取 `PackageInfo.versionName`）。
2. **目录与模块职责**:
   - `buildSrc/src/main/kotlin/PrepareJvmAssetsTask.kt`: 构建期下载、SHA-256 校验、`jlink` 裁剪打包嵌入式 ARM64 JVM 与 `lspatch.jar`，避免大二进制入库。
   - `app/src/main/java/com/sagisawa/accmobile/`:
     - `MainActivity.kt`: 主页面状态机、文件导入/导出、权限检查、修补流程编排与日志。
     - `apk/`: 纯 Kotlin `ApkInspector.kt` (AXML 解析、引擎识别、模块校验)、`PackageUnwrapper.kt` (提取并还原 `assets/lspatch/origin.apk`)、`ApksBundler.kt` (`.apks` 打包)。
     - `runtime/`: `JvmRuntimeManager.kt` (运行时释放与 `runtime.id` 失效重建)、`LspatchRunner.kt` (子进程调用、`LspatchHeapPolicy`、取消与超时清理)。
     - `module/`: `ModuleManager.kt` (本地缓存与已安装模块择优、GitHub Releases 6 小时 TTL 静默检查、SHA-256 下载校验)。
     - `install/`: `PackageInstallerHelper.kt` (`PackageInstaller.Session` 单包/分包安装)、`InstallResultReceiver.kt` (回调与 ROM 失败导出提示)。
     - `ui/`: `AppPickerBottomSheet.kt`、`InstalledAppItem.kt` (可搜索已安装应用选择器与推荐置顶排序)。
   - `app/src/main/res/`: 三语资源 (`values/` 默认简体中文、`values-en/`、`values-ja/`)、布局与矢量图标。
   - `app/src/test/`: JUnit 单元测试 (`ApkInspectorTest`、`PackageUnwrapperTest`、`ModuleVersionComparatorTest`、`LspatchHeapPolicyTest`、`InstalledAppFilterTest`、`StringsParityTest`)。
   - `docs/images/`: 三语 README 实机预览图 (`preview.jpg`、`preview.en.jpg`、`preview.ja.jpg`)。
3. **文风与合规准则**:
   - 保持客观、简洁、量化；严禁营销夸张词（如“彻底解决”、“100%保证”、“完美”、“起飞”、“秒杀”）。
   - 严禁宣称“免除封号”、“规避风控”或“对抗检测”。
   - 严禁在仓库中内置或分发任何官方第三方浏览器 APK（如 SkyLeap）。

---

## P0 级: 不可逾越的安全与架构红线

### 1. 业务零篡改与修补范围边界
- 本工具仅用于在本地将官方 `GBF-Accelerator` 独立 Xposed 模块 (`com.sagisawa.gbfaccelerator.xposed`) 注入基于 Android 系统原生 WebView 的浏览器，并按需附加 `--target-sdk 28`。
- 严禁修改游戏业务逻辑，严禁注入作弊、挂机、自动化 DOM 脚本或伪造反检测/指纹逻辑。
- 严禁在 `ApkInspector` 中放宽对独立浏览器内核（Chromium / Gecko 等）的拦截校验，除非经过真实兼容性验证并由维护者明确批准。

### 2. 嵌入式 JVM 与 LSPatch 构建期固定校验
- 依赖源与 SHA-256 必须保持在 `app/build.gradle.kts` 中显式锁定：
  - `MorpheApp/morphe-jvm` (`jdk-25.0.5.1-3` ARM64 OpenJDK)
  - `JingMatrix/LSPatch` (`v1.2 Build 487` `lspatch.jar`)
- 保持 `jlink` 已实测最小 4 模块集合：`java.base`、`java.logging`、`java.xml`、`jdk.unsupported`；调整模块或运行时文件列表时必须同步确认 `runtime.id` 自动刷新并在真机验证修补流程。
- 保持 `jniLibs/arm64-v8a/libjava_exec.so` 与 `packaging.jniLibs.useLegacyPackaging = true`（满足 Android 10+ W^X 执行要求）；子进程 `LD_LIBRARY_PATH` 仅指向 `<runtime>/lib`，严禁包含 `lib/server`。
- `noCompress += listOf("xz")` 必须保留，避免重复压缩 `runtime.zip.xz`。

### 3. 文件、子进程与模块输入安全
- **压缩包与路径隔离**: 解压 `.apks` / `.xapk` / `.zip`、`runtime.zip.xz` 及 `assets/lspatch/origin.apk` 必须进行规范路径前缀校验（防 Zip Slip）、解压体积上限检查、同名去重以及 CRC-32 校验（`PackageUnwrapper` 必须拒绝嵌套修补包）。
- **模块校验**: `ApkInspector.validateModuleApk` 必须拒绝宿主 App (`com.sagisawa.gbfaccelerator`)、非目标包名及缺少 `META-INF/xposed/` 元数据的 APK；在线下载必须校验 GitHub Release 提供的 `digest` SHA-256（若存在）。
- **自定义应用名校验**: `LspatchRunner.validateAppLabel` 必须阻止 `-` 开头（防参数注入）、超 128 字节及控制字符。
- **子进程生命周期**: `LspatchRunner` 必须具备超时控制（默认 10 分钟）、`AtomicBoolean` 取消竞态防护、`destroyForcibly()` 清理及 `MainActivity.onDestroy()` 主动取消；临时目录必须在 `finally` 中回收。
- **密钥与凭证隔离**: 严禁将任何 keystore 文件、密码、签名凭据或 GitHub Token 写入仓库、日志、提交记录或对话输出；正式签名仅通过环境变量 / GitHub Actions Secrets 注入。

### 4. 网络与静默更新约束
- 启动时的模块更新检查必须完全异步静默，严禁弹窗打扰用户。
- 保留 `ModuleManager.CHECK_TTL_MS`（6 小时）缓存节流，避免触发 GitHub API 匿名限流。
- 仅从 `https://api.github.com/repos/Sagisawa/GBF-Accelerator/releases/latest` 查询 `*_Xposed_arm64.apk`（兼容 `xposed-release.apk`），下载前确认状态码在 `200..299`。

---

## P1 级: 多语言、UI、兼容性与文档规范

### 1. 三语一致性（简体中文 / English / 日本語）
- Android 资源目录：
  - `app/src/main/res/values/strings.xml`（默认简体中文）
  - `app/src/main/res/values-en/strings.xml`（English）
  - `app/src/main/res/values-ja/strings.xml`（日本語）
- `app_name` 保持 `translatable="false"`，值固定为 `ACC Patch`。
- 布局与源码中新增用户可见文案、提示、弹窗与错误消息必须外置到三语资源；英文涉及数量文案必须使用 `<plurals>` 区分单复数。
- 纯 Kotlin 模块 (`apk/`、`runtime/`) 保持无 Android `Context` 依赖，通过类型化异常或可选 `Messages` 数据类交由调用方本地化；`lspatch.jar` 子进程原始输出保持原样不翻译。
- `ModuleManager` 的 `source.txt` 持久化稳定标识（`installed_module`、`local_cache`、`local_import:<name>`），并在 `MainActivity.formatModuleSource` 保留旧版中文缓存文本兼容映射。
- 任何文案修改必须通过 `StringsParityTest`（校验三语 `<string>` / `<plurals>` 键集合、空值、重复键与格式占位符一致）并确保 `lintDebug` 中 `HardcodedText`、`SetTextI18n`、`MissingTranslation`、`ExtraTranslation`、`UnusedQuantity` 为 `0`。

### 2. UI 与实机排版防回归
- 保持 `minSdk = 26`、`targetSdk = 35`、`arm64-v8a` 单架构。
- 双列按钮等固定高度控件必须注意日文/英文换行截断风险（必要时设置 `maxLines="1"`、`ellipsize="end"` 与紧凑水平内边距）。
- 涉及界面或文案长度变化时，优先使用 `adb shell cmd locale set-app-locales com.sagisawa.accmobile --locales <zh-CN|ja|en>` 做实机排版检查，结束后恢复 `--locales ""`。
- 自动化或回归测试期间严禁卸载或覆盖用户手机上已安装的 SkyLeap。

### 3. 文档与推荐口径
- README 维持三语同步：`README.md`、`README.en.md`、`README.ja.md`，顶部保留语言切换栏，预览图分别指向 `docs/images/preview.jpg`、`docs/images/preview.en.jpg`、`docs/images/preview.ja.jpg`。
- **不推荐 Via 浏览器**（登录 GBF 存在已知问题）。
- **README 不提及 Tarou**（`InstalledAppItem.kt` 与 `AndroidManifest.xml` 中现有包名仅在用户明确要求时变更）。
- 兼容性说明必须明确三项事实：仅支持 `arm64-v8a` + Android 系统原生 WebView、暂不支持安卓版 ACGPower (`acgp`)、修补非 SkyLeap 浏览器前建议先确认原版可正常登录 GBF。

---

## P1 级: 测试诚信、验证分级与 CI/发布规范

### 1. 测试诚信法则
- 严禁通过修改、删除、跳过或弱化现有测试断言来使测试通过。
- 修复失败时必须定位生产代码或资源缺陷；若规范本身变更，须说明依据并获确认后同步更新测试。

### 2. 证据三态分级
汇报时严格区分，严禁混淆：
- `Implemented`：源码/文档已修改或已提交。
- `Automated Verified`：`:app:lintDebug`、`:app:testDebugUnitTest`、`:app:assembleDebug` / `:app:assembleRelease` 或 GitHub Actions CI 通过。
- `Environment Verified`：已在真实 Android 设备安装/渲染/运行验证（注明机型、Android 版本、ABI 与具体验证场景）。
- 未覆盖项必须显式标注 `Not verified in current environment`（如 MIUI/HyperOS 分包安装、Android 8–15、16 KB 内存页、4 GB 低内存设备超大包等）。

### 3. 变更操作协议（五步流水线）
1. **Audit First**：通读相关源码、布局与资源文件确认现状。
2. **Risk Assessment**：对照 P0/P1 检查安全边界、签名兼容性、三语一致性与排版截断。
3. **Minimal Change**：仅修改任务必需的最小范围，避免顺手重构无关模块。
4. **Automated Verification**：在仓库根目录执行（Windows 本地如需代理，给 `-Dhttp(s).proxy*` 参数加单引号）：
   ```powershell
   .\gradlew.bat :app:lintDebug :app:testDebugUnitTest :app:assembleDebug --no-daemon
   ```
   （非 Windows 环境使用 `./gradlew` 并可通过 `-PjlinkPath=<jdk25>/bin/jlink` 指定 JDK 25。）
5. **Diff Review**：运行 `git status` 与 `git diff` 逐行核对，确保无临时文件、密钥或非预期改动。

### 4. Git 提交规范
- Git Commit 的 Subject 与 Body **必须 100% 使用英文**，严禁包含任何中文字符。
- 遵循 Conventional Commits：`feat(...)`、`fix(...)`、`docs(...)`、`ci(...)`、`refactor(...)`、`test(...)`、`release: vX.Y.Z - <short English summary>`。

### 5. 发布与签名流程
- 正式签名使用仓库 Secrets：`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`；本地无 Secret 时仅回退 debug 签名（CI 在非 `dry_run` 下缺少 Secret 必须失败中止）。
- 发版必须保持既有正式签名证书连续性（支持已安装用户原地覆盖升级），并通过 `apksigner verify --print-certs` 核对证书指纹。
- 发版步骤：
  1. 在 `app/build.gradle.kts` 递增 `versionCode` 并更新 `versionName = "X.Y.Z"`。
  2. 本地完成 lint、单元测试与 diff 检查。
  3. 英文提交推送至 `main`，创建并推送附注标签 `git tag -a vX.Y.Z -m "Release vX.Y.Z"`（未经用户明确确认严禁推送发布标签或将草稿正式公开）。
  4. `.github/workflows/release.yml` 自动执行 lint/test/release 构建、验签、计算 SHA-256 并创建 **Draft Pre-release**，唯一资产为 `ACC_Patch_vX.Y.Z_arm64.apk`。
  5. 根据 `git log <上一版本Tag>..HEAD --oneline` 更新草稿 Release 说明与资产校验表，待用户确认后再取消草稿正式发布。
- **跨仓库链接提示**: 只要本仓库发布仍为 Pre-release，外部仓库（如 `GBF-Accelerator`）的下载页链接应指向 `/releases` 列表而非 `/releases/latest`（GitHub `/releases/latest` 会跳过 Pre-release）。
