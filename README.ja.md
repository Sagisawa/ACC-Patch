# ACC Patch

<p align="center">
  <a href="README.md">简体中文</a> | <a href="README.en.md">English</a> | <b>日本語</b>
</p>

[GBF-Accelerator](https://github.com/Sagisawa/GBF-Accelerator) 向けの独立した PC 不要・端末内完結型 Android ブラウザパッチツールです。Android システム標準の WebView を使用するブラウザ（SkyLeap など）に Xposed 高速化モジュールを端末上で直接組み込みます。

## 画面プレビュー

<p align="center">
  <img src="docs/images/preview.ja.jpg" width="320" alt="ACC Patch 画面プレビュー" />
</p>

## アーキテクチャ

[MorpheApp/morphe-manager](https://github.com/MorpheApp/morphe-manager) と [MorpheApp/morphe-jvm](https://github.com/MorpheApp/morphe-jvm) の組み込み JVM 方式を参考にしています。

- ビルド時に自動ダウンロードし、SHA-256 で検証:
  - `MorpheApp/morphe-jvm`（`jdk-25.0.5.1-3` ARM64 OpenJDK）
  - `JingMatrix/LSPatch`（`v1.2 Build 487` `lspatch.jar`）
- `jlink` で動作確認済みの最小 4 モジュール構成（`java.base`、`java.logging`、`java.xml`、`jdk.unsupported`）に削減し、`assets/jvm/runtime.zip.xz`（ARM64 BCJ + LZMA2）として同梱します。
- Android 10+ の W^X 実行制約を満たすため、OpenJDK ランチャーを `jniLibs/arm64-v8a/libjava_exec.so`（`useLegacyPackaging = true`）として配置します。その他のランタイムライブラリは `noBackupFilesDir` に展開し、`LD_LIBRARY_PATH=<runtime>/lib`（`lib/server` は除外）を指定してサブプロセスを起動します。
- Android 10+ で組み込みの `libgbfcore.so` をアプリ専用ディレクトリから正常に起動できるよう、パッチ適用時は既定で `--target-sdk 28` を付与します。
- インストール済みアプリ（Split APK を含む）の読み取りや `.apk` / `.apks` / `.xapk` / `.zip` の取り込みに対応し、パッチ済みパッケージ内の `assets/lspatch/origin.apk` を自動復元してから再パッチできます。生成物は Android 標準の `PackageInstaller.Session` でインストール、または SAF でエクスポートできます。

## 動作・ビルド要件

- Android SDK（`compileSdk 35`、`build-tools 36+`）
- JDK 25（ビルド時に `morphe-jvm` 25 の `jmods` を `jlink` するため。`-PjlinkPath=...` で指定可能。Windows では Android Studio 同梱の JBR を自動検出）
- 対象端末：`arm64-v8a`、Android 8.0 以上（`minSdk 26`）

## ビルドとテスト

```powershell
# ユニットテストを実行し、Debug APK をビルド
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

出力された APK は `app/build/outputs/apk/debug/app-debug.apk` に生成されます。

リリース署名は環境変数で注入できます（未設定時は debug 署名にフォールバック）: `ANDROID_KEYSTORE_PATH`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`。

## CI とリリースフロー

- `.github/workflows/ci.yml`: `main` への push および PR ごとに `:app:lintDebug`、`:app:testDebugUnitTest`、`:app:assembleDebug` を自動実行します（`jlink` に JDK 25、Gradle 実行に JDK 21 を使用）。
- `.github/workflows/release.yml`: `v*` タグ（`app/build.gradle.kts` の `versionName` と一致必須）の push または手動の `workflow_dispatch` で起動します。リポジトリ Secret（`ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`）で `ACC_Patch_vX.Y.Z_arm64.apk` に署名・検証し、手動確認用の **Draft Pre-release** を作成します。署名 Secret 未設定時は `dry_run=true` のみ実行可能です。

## 互換性と検証範囲

- **実機検証済み（Environment Verified）**:
  - OnePlus 13（ColorOS / Android 16 / API 36 / `arm64-v8a`）: 単一 APK および SkyLeap の 5 分割 Split APK パッチ、モジュールのサイレント更新確認（6 時間キャッシュ TTL）、インストール案内フローを確認済み。
  - Xiaomi 12s Pro（HyperOS 2–3 / Android 15、ユーザー報告）: 分割 APK の直接インストールと起動が正常に動作。
- **既知の制限**: `arm64-v8a` および Android システム標準 WebView ベースのブラウザのみ対応しています（`SkyLeap` 推奨、独立した Chromium / Gecko エンジンは非対応）。Android 版 ACGPower（`acgp`）には非対応です。SkyLeap 以外のブラウザにパッチを当てる前に、元のブラウザで GBF に正常ログインできることを確認してください。
- **現環境で未検証（Not verified in current environment）**: 旧バージョンの MIUI / HyperOS における標準分割インストール挙動（失敗時は `.apks` をエクスポートして SAI / Shizuku でインストールする案内を表示）、Android 8–14、16 KB ページサイズ端末、および 4 GB RAM 端末での大容量 APK 処理。

## ライセンスと謝辞

本プロジェクトは **GNU General Public License v3.0 (GPL-3.0)** で公開されています。設計にあたり以下のオープンソースプロジェクトを参考・利用しています。

- [MorpheApp/morphe-manager](https://github.com/MorpheApp/morphe-manager) (GPL-3.0)
- [MorpheApp/morphe-jvm](https://github.com/MorpheApp/morphe-jvm) (MIT)
- [JingMatrix/LSPatch](https://github.com/JingMatrix/LSPatch) (GPL-3.0)

本リポジトリにはサードパーティ製ブラウザの公式 APK（SkyLeap など）は含まれていません。正規のインストーラは利用者自身で用意し、端末上でパッチを適用してください。
