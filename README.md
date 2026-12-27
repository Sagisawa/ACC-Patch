# ACC Patch

<p align="center">
  <b>简体中文</b> | <a href="README.en.md">English</a> | <a href="README.ja.md">日本語</a>
</p>

独立的 Android 免 PC 本地浏览器修补工具，用于为 [GBF-Accelerator](https://github.com/Sagisawa/GBF-Accelerator) 在手机端直接将 Xposed 加速模块注入基于 Android 系统原生 WebView 的浏览器（如 SkyLeap）。

## 界面预览

<p align="center">
  <img src="docs/images/preview.jpg" width="320" alt="ACC Patch 界面预览" />
</p>

## 架构说明

参考 [MorpheApp/morphe-manager](https://github.com/MorpheApp/morphe-manager) 与 [MorpheApp/morphe-jvm](https://github.com/MorpheApp/morphe-jvm) 的嵌入式 JVM 方案：

- 构建期自动下载并按 SHA-256 校验：
  - `MorpheApp/morphe-jvm`（`jdk-25.0.5.1-3` ARM64 OpenJDK）
  - `JingMatrix/LSPatch`（`v1.2 Build 487` `lspatch.jar`）
- 使用 `jlink` 将 JVM 裁剪为已实测的最小 4 模块集合：`java.base`、`java.logging`、`java.xml`、`jdk.unsupported`，打包为 `assets/jvm/runtime.zip.xz`（ARM64 BCJ + LZMA2）。
- 将 OpenJDK 启动器以 `jniLibs/arm64-v8a/libjava_exec.so`（`useLegacyPackaging = true`）随包分发，满足 Android 10+ W^X 执行要求；其余运行时库解压至 `noBackupFilesDir`，并通过 `LD_LIBRARY_PATH=<runtime>/lib`（不包含 `lib/server`）拉起子进程。
- 修补时默认附加 `--target-sdk 28`，确保内嵌的 `libgbfcore.so` 在 Android 10+ 上能够从应用私有目录正常启动。
- 支持读取已安装浏览器（含 Split APK）或导入 `.apk` / `.apks` / `.xapk` / `.zip`，自动识别并还原已修补包中的 `assets/lspatch/origin.apk` 后再重修补，最终通过 Android 原生 `PackageInstaller.Session` 安装或通过 SAF 导出。

## 环境要求

- Android SDK (`compileSdk 35`, `build-tools 36+`)
- JDK 25（用于构建期 `jlink` 链接 `morphe-jvm` 25 的 `jmods`，可通过 `-PjlinkPath=...` 指定；Windows 下默认自动探测 Android Studio JBR）
- 目标设备：`arm64-v8a`，Android 8.0+ (`minSdk 26`)

## 构建与测试

```powershell
# 运行单元测试并构建 Debug APK
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

输出 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

正式签名可通过环境变量注入（未设置时回退 debug 签名）：`ANDROID_KEYSTORE_PATH`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`。

## CI 与发布流程

- `.github/workflows/ci.yml`：每次推送或 PR 到 `main` 自动执行 `:app:lintDebug`、`:app:testDebugUnitTest` 与 `:app:assembleDebug`（JDK 25 提供 `jlink`，JDK 21 运行 Gradle）。
- `.github/workflows/release.yml`：推送 `v*` 标签（需与 `app/build.gradle.kts` 中 `versionName` 一致）或手动 `workflow_dispatch` 触发，使用仓库 Secret（`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`）签名构建 `ACC_Patch_vX.Y.Z_arm64.apk`，校验签名并创建 **Draft Pre-release** 供人工确认发布；未配置签名 Secret 时仅允许 `dry_run=true` 演练。

## 兼容性与验证边界

- **已实机验证（Environment Verified）**：
  - OnePlus 13（ColorOS / Android 16 / API 36 / `arm64-v8a`）：单包与 SkyLeap 5 个 Split APK 修补、模块静默更新检测（6 小时缓存节流）、安装引导流程。
  - 小米 12s Pro（HyperOS 2–3 / Android 15，用户实测反馈）：分包直装与启动正常。
- **已知限制**：仅支持 `arm64-v8a` 与 Android 系统原生 WebView 浏览器（优先 `SkyLeap`，不支持独立 Chromium/Gecko 内核）；暂不支持安卓版 ACGPower (`acgp`)；修补非 SkyLeap 浏览器前建议先确认原版可正常登录 GBF。
- **尚未在多机型验证（Not verified in current environment）**：较早版本 MIUI / HyperOS 的原生分包安装行为（失败时已提示导出 `.apks` 配合 SAI / Shizuku 安装）、Android 8–14、16 KB 内存页设备以及 4 GB 低内存机型超大 APK 场景。

## 版权与开源协议

本项目基于 **GNU General Public License v3.0 (GPL-3.0)** 许可，设计参考并使用了以下开源项目：

- [MorpheApp/morphe-manager](https://github.com/MorpheApp/morphe-manager) (GPL-3.0)
- [MorpheApp/morphe-jvm](https://github.com/MorpheApp/morphe-jvm) (MIT)
- [JingMatrix/LSPatch](https://github.com/JingMatrix/LSPatch) (GPL-3.0)

本仓库不内置任何官方第三方浏览器 APK（如 SkyLeap），用户须自行获取正版安装包并在本地完成修补。
