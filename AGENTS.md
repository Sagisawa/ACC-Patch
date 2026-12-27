# ACC Patch (`Sagisawa/ACC-Patch`) — AGENTS.md

> 高信噪比工程契约（Canonical Source of Truth）。仅保留无法靠读目录树看出的**量化预算、跨仓库契约、安全红线、历史踩坑与人工决策边界**。
> 产品定位：`ACC Patch` (`com.sagisawa.accmobile`)，GPL-3.0 独立免 PC 安卓浏览器本地修补器；权威版本源为 `app/build.gradle.kts`（`versionCode` / `versionName`）。

---

## 1. Hard Stop（必须先停下来等维护者确认）

- 修改 `applicationId`、签名密钥、`minSdk` (`26`)、`targetSdk` (`35`) 或放宽 `arm64-v8a` 限制。
- 放宽 `ApkInspector` 对独立浏览器内核（Chromium / Gecko）的拦截，或移除默认 `--target-sdk 28`。
- 修改 tag 格式、`ACC_Patch_v*_arm64.apk` 命名规则或 `release.yml` 签名校验逻辑。
- 推送 `v*` 发布标签、将 Draft Pre-release 公开正式发布、卸载或覆盖测试机上已安装的 SkyLeap。
- 引入重量级依赖（Hilt/Dagger、Room、Retrofit/OkHttp、Compose、多 Gradle module 拆分）。

---

## 2. 跨仓库契约（改任何一侧前必核）

| 外部依赖方 | 耦合点 | 破坏后果 |
| --- | --- | --- |
| `GBF-Accelerator` 模块源 | `/releases/latest` 的 `*_Xposed_arm64.apk`（兼容 `xposed-release.apk`）、`digest` SHA-256、包名 `com.sagisawa.gbfaccelerator.xposed`、`META-INF/xposed/` | 拉取失败或模块拒载 |
| `GBF-Accelerator` PC 安装器 (`acc_patch.go`) | `/releases?per_page=10`、`ACC_Patch_v*_arm64.apk`、`digest` SHA-256、包名 `com.sagisawa.accmobile`、V2 证书 SHA-256 `ee2ba7777ac88e9db43a2f2d6db2815f1e085785c144f860b63f31300dcf6973` | 桌面端一键安装失败或签名冲突无法覆盖升级 |
| `MorpheApp/morphe-jvm` (`jdk-25.0.5.1-3`) + `JingMatrix/LSPatch` (`v1.2 Build 487`) | `app/build.gradle.kts` SHA-256 锁定、`libjava_exec.so`、`LD_LIBRARY_PATH=<runtime>/lib`（**严禁包含 `lib/server`**）、`-m -o -f --target-sdk 28 --name` | 启动器自递归 exec，或 Android 10+ 无法从私有目录加载 `libgbfcore.so` |
| GitHub Pre-release 语义 | `/releases/latest` 自动跳过 Pre-release | 外部下载页必须指向 `/releases` 而非 `/releases/latest` |

---

## 3. 性能预算与热路径约束

- **包体积上限**: Release APK `<= 32 MiB`（`v0.2.0` 基线 `27.10 MiB` / `28,415,953` B，`runtime.zip.xz` `~12 MiB` + `lspatch.jar` `~10.3 MiB`）。保留 `jlink` 最小 4 模块（`java.base`、`java.logging`、`java.xml`、`jdk.unsupported`）、`ARM64Options` + `LZMA2Options(6)`、`noCompress += listOf("xz")` 与 `useLegacyPackaging = true`。
- **内存与 GC**: `LspatchRunner` 保持 `-XX:+UseSerialGC` 与 `LspatchHeapPolicy`（`256 / 384 / 512 MiB` 分档）；更改 GC 或提高堆上限须附 4 GB / 6 GB RAM 机型 RSS 实测。
- **磁盘峰值**: 保留 JVM 首次解压 `160 MB` 与修补前 `max(120 MB, 3x 输入体积)` 空间守卫，以及旧 `runtime-*` / `lspatch-*.jar` 与 `patch_workspace/` 清理。
- **主线程 I/O 禁令**: 新增代码严禁在主线程执行 `ZipFile`、`MessageDigest`、网络请求或全量 `PackageManager` 扫描/图标解码。
- **网络节流**: 启动检查必须静默异步，零弹窗打扰；保留 `ModuleManager.CHECK_TTL_MS`（6 小时缓存）。
- **纯核心分层**: `apk/` 与 `LspatchHeapPolicy` 保持零 Android `Context` 依赖（JVM 单测毫秒级执行，无需模拟器/Robolectric）。

---

## 4. P0 安全与合规红线

- **业务零篡改**: 仅做本地 Xposed 模块注入与可选 `--target-sdk 28`；严禁注入作弊/挂机/DOM 脚本或反检测/指纹伪装代码。
- **文件与参数安全**: 解压 `.apks`/`.xapk`/`.zip`、`runtime.zip.xz`、`assets/lspatch/origin.apk` 必须做路径前缀校验（防 Zip Slip）、解压上限、同名去重与 CRC-32 校验；`PackageUnwrapper` 拒绝嵌套修补包；`validateAppLabel` 阻止 `-` 开头、超 128 字节及控制字符。
- **模块校验**: 拒绝宿主 App (`com.sagisawa.gbfaccelerator`)、包名不匹配及缺少 `META-INF/xposed/` 的 APK；下载存在 `digest` 时必须校验 SHA-256。
- **子进程收口**: 超时控制（默认 10 min）、`AtomicBoolean` 取消竞态防护、`destroyForcibly()`、`MainActivity.onDestroy()` 主动取消、`finally` 回收临时目录。
- **凭证隔离**: 严禁将 keystore、密码、Token 写入仓库、日志、提交或对话输出；正式签名仅走环境变量 / GitHub Secrets（CI 非 `dry_run` 缺 Secret 必须失败）。
- **合规与文风**: 客观严谨，零夸张词（禁“100%保证/彻底解决/完美/起飞”），禁宣称规避风控/免封号；不内置任何第三方浏览器 APK；不推荐 Via；README 不提及 Tarou。

---

## 5. Known Footguns（真实踩过的坑）

- **AGP 9.x**: 保持 `addGeneratedSourceDirectory`，别改回废弃的 `srcDir(Provider)`。
- **日文双列按钮裁字**: 44dp 等宽按钮内 `インストール済み` 曾换行裁掉 `み`；此类按钮保持 `maxLines="1"` + `ellipsize="end"` 并用 per-app locale 实机复核。
- **Android 复数规则**: 英文数量文案用 `<plurals>`（避免 `1 lines`）；中日文仅保留 `other`（否则 lint 报 `UnusedQuantity`）。
- **来源缓存兼容**: `ModuleManager` 的 `source.txt` 存稳定标识（`installed_module`、`local_cache`、`local_import:<name>`）；勿删 `MainActivity.formatModuleSource` 对旧版中文缓存文本的映射。
- **Windows 工具链**: PowerShell 5.1 禁管道重定向抓取 `adb exec-out screencap` PNG（损坏二进制）；勿用 `ConvertFrom-Json` 解析含中文的 SARIF（用 Python UTF-8）。
- **`jlink` 版本**: 必须用 JDK 25 的 `jlink` 链接 `morphe-jvm` 25，Gradle 由 JDK 21 运行。

---

## 6. Known Tech Debt（如实登记，勿继续叠加）

- `MainActivity.onCreate()` 主线程调用 `refreshModuleUi()` → `ModuleManager.getCurrentModule()` 会对本地缓存与已安装模块各执行一次 `validateModuleApk()` + `computeSha256()`（`silentCheckModuleUpdate()` 后再执行一次）。后续应迁至 IO 线程或按 `(size, mtime)` 缓存。
- `InstalledAppItem.kt` 与 `AndroidManifest.xml` 仍保留 `com.watanuki.tarou`（仅在维护者要求时清理）。
- GitHub Actions `setup-java@v4` 存在非阻塞 Node 20 弃用提示。

---

## 7. 反过度工程（Anti-Overengineering）

- 本仓库是 ~10 个 Kotlin 类的单用途工具。优先用标准库、原生 `PackageInstaller.Session`、`HttpURLConnection`、`org.json` 与最小视图层；只有当基准数据证明收益高于包体积、冷启动和维护成本时才允许引入新抽象或依赖。

---

## 8. 门禁、三语、文档与发布协议

- **五步流程**: Audit First → Risk Assessment → Minimal Change → Automated Verification → Diff Review。
- **本地验证命令**（Windows 需代理时为 `-Dhttp(s).proxy*` 加单引号；非 Windows 用 `./gradlew -PjlinkPath=<jdk25>/bin/jlink`）:
  ```powershell
  .\gradlew.bat :app:lintDebug :app:testDebugUnitTest :app:assembleDebug --no-daemon
  ```
- **测试诚信**: 严禁删改/弱化测试断言来“凑绿”。三语 `<string>` / `<plurals>` 必须通过 `StringsParityTest`（`app_name` 保持 `translatable="false"` = `ACC Patch`），`lintDebug` 中 `HardcodedText`、`SetTextI18n`、`MissingTranslation`、`ExtraTranslation`、`UnusedQuantity` 必须为 `0`。纯 Kotlin 模块通过类型化异常或 `Messages` 交由 UI 层本地化，`lspatch.jar` 原始输出不翻译。
- **三语 README**: `README.md` / `README.en.md` / `README.ja.md` 同步维护顶部语言栏与 `docs/images/preview{,.en,.ja}.jpg`；必须如实标注仅支持 `arm64-v8a` + 系统原生 WebView、不支持 `acgp`、非 SkyLeap 浏览器先确认原版可登录 GBF。
- **实机验证**: 优先用 `adb shell cmd locale set-app-locales com.sagisawa.accmobile --locales <zh-CN|ja|en>` 验排版，完成后恢复 `--locales ""`。汇报严格区分 `Implemented`、`Automated Verified`、`Environment Verified` 与 `Not verified in current environment`。
- **Git 与发布**: Commit Subject/Body 必须 100% 英文 Conventional Commits；发版仅在 `app/build.gradle.kts` 升版本 → 验证 → 英文提交并推送 `vX.Y.Z` 附注标签 → `release.yml` 自动产出 Draft Pre-release 与 `ACC_Patch_vX.Y.Z_arm64.apk` → 按 `git log <prevTag>..HEAD --oneline` 更新说明 → 待用户确认后正式发布。
