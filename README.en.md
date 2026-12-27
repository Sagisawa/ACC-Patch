# ACC Patch

<p align="center">
  <a href="README.md">简体中文</a> | <b>English</b> | <a href="README.ja.md">日本語</a>
</p>

A standalone, PC-free on-device Android browser patcher for [GBF-Accelerator](https://github.com/Sagisawa/GBF-Accelerator). It embeds the Xposed acceleration module directly into browsers built on Android System WebView (such as SkyLeap) on the phone.

## Preview

<p align="center">
  <img src="docs/images/preview.en.jpg" width="320" alt="ACC Patch UI preview" />
</p>

## Architecture

Based on the embedded JVM approach from [MorpheApp/morphe-manager](https://github.com/MorpheApp/morphe-manager) and [MorpheApp/morphe-jvm](https://github.com/MorpheApp/morphe-jvm):

- Automatically downloads and verifies via SHA-256 at build time:
  - `MorpheApp/morphe-jvm` (`jdk-25.0.5.1-3` ARM64 OpenJDK)
  - `JingMatrix/LSPatch` (`v1.2 Build 487` `lspatch.jar`)
- Uses `jlink` to trim the JVM down to a tested minimal 4-module set: `java.base`, `java.logging`, `java.xml`, and `jdk.unsupported`, compressed as `assets/jvm/runtime.zip.xz` (ARM64 BCJ + LZMA2).
- Ships the OpenJDK launcher as `jniLibs/arm64-v8a/libjava_exec.so` (`useLegacyPackaging = true`) to satisfy Android 10+ W^X execution rules; extracts the remaining runtime libraries into `noBackupFilesDir` and launches subprocesses with `LD_LIBRARY_PATH=<runtime>/lib` (excluding `lib/server`).
- Passes `--target-sdk 28` by default when patching so the embedded `libgbfcore.so` can start from the app private directory on Android 10+.
- Supports reading installed apps (including Split APKs) or importing `.apk` / `.apks` / `.xapk` / `.zip`, unwraps `assets/lspatch/origin.apk` from already-patched packages before repatching, and installs via Android `PackageInstaller.Session` or exports via SAF.

## Requirements

- Android SDK (`compileSdk 35`, `build-tools 36+`)
- JDK 25 (used by `jlink` at build time for `morphe-jvm` 25 `jmods`; override with `-PjlinkPath=...`; Android Studio JBR is auto-detected on Windows)
- Target device: `arm64-v8a`, Android 8.0+ (`minSdk 26`)

## Build & Test

```powershell
# Run unit tests and build Debug APK
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

The output APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

Release signing credentials can be injected via environment variables (falling back to debug signing when unset): `ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD`.

## CI & Release

- `.github/workflows/ci.yml`: Runs `:app:lintDebug`, `:app:testDebugUnitTest`, and `:app:assembleDebug` on every push or pull request to `main` (JDK 25 provides `jlink`; JDK 21 runs Gradle).
- `.github/workflows/release.yml`: Triggered by pushing a `v*` tag (matching `versionName` in `app/build.gradle.kts`) or via manual `workflow_dispatch`. Signs `ACC_Patch_vX.Y.Z_arm64.apk` using repository secrets (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`), verifies the signature, and creates a **Draft Pre-release** for manual review. Without signing secrets, only `dry_run=true` is allowed.

## Compatibility & Verification Boundaries

- **Environment Verified**:
  - OnePlus 13 (ColorOS / Android 16 / API 36 / `arm64-v8a`): single-APK and SkyLeap 5-split patching, silent module update checks (6-hour cache TTL), and install prompt flow.
  - Xiaomi 12s Pro (HyperOS 2–3 / Android 15, user-reported): direct split-APK install and launch work normally.
- **Known Limitations**: Supports `arm64-v8a` and Android System WebView browsers only (`SkyLeap` preferred; standalone Chromium/Gecko engines are not supported). Android ACGPower (`acgp`) is not supported. Before patching a browser other than SkyLeap, verify that the unpatched browser can log in to GBF normally.
- **Not verified in current environment**: Native split-APK installation on older MIUI / HyperOS builds (an export fallback hint for `.apks` + SAI / Shizuku is provided on failure), Android 8–14, 16 KB memory page devices, and very large APKs on 4 GB RAM devices.

## License & Credits

Licensed under **GNU General Public License v3.0 (GPL-3.0)**. Design references and builds upon:

- [MorpheApp/morphe-manager](https://github.com/MorpheApp/morphe-manager) (GPL-3.0)
- [MorpheApp/morphe-jvm](https://github.com/MorpheApp/morphe-jvm) (MIT)
- [JingMatrix/LSPatch](https://github.com/JingMatrix/LSPatch) (GPL-3.0)

This repository does not bundle any official third-party browser APK (such as SkyLeap). Users must obtain genuine installers themselves and patch locally.
