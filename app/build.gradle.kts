import java.io.File

plugins {
    id("com.android.application")
}

val jvmReleaseTag = "jdk-25.0.5.1-3"
val jvmAarch64Sha256 = "eb40bfc0f032fc2850c47d6d6dfeadd8aaa482ac67e0f20e65cc414596c4b5f3"
val lspatchSha256Value = "d238fdc414d121b7fa454d8b4ccf420df3a8c97d563761861ff92bd9c5da2165"

val prepareJvmAssets = tasks.register<PrepareJvmAssetsTask>("prepareJvmAssets") {
    group = "build"
    description = "Downloads, verifies, jlinks, and packs embedded JVM + LSPatch assets."

    jvmUrl.set("https://github.com/MorpheApp/morphe-jvm/releases/download/$jvmReleaseTag/openjdk-aarch64.tar.xz")
    jvmSha256.set(jvmAarch64Sha256)
    jvmCacheFileName.set("openjdk-aarch64-$jvmReleaseTag.tar.xz")

    lspatchUrl.set("https://github.com/Sagisawa/GBF-Accelerator-Assets/releases/download/v2.3.0/lspatch.jar")
    lspatchSha256.set(lspatchSha256Value)
    lspatchCacheFileName.set("lspatch-v1.2-487.jar")

    // Verified minimal module set for JingMatrix/LSPatch v1.2 (Build 487) on OnePlus 13 / Android 16
    modules.set(
        listOf(
            "java.base",
            "java.logging",
            "java.xml",
            "jdk.unsupported"
        )
    )

    runtimeFiles.set(
        listOf(
            "lib/libjli.so",
            "lib/server/libjvm.so",
            "lib/libjava.so",
            "lib/libjimage.so",
            "lib/libzip.so",
            "lib/libnet.so",
            "lib/libnio.so",
            "lib/libverify.so",
            "lib/libsyslookup.so",
            "lib/libandroid-spawn.so",
            "lib/libc++_shared.so",
            "lib/libz.so.1",
            "legal/libandroid-spawn",
            "legal/libc++",
            "legal/zlib",
            "lib/jvm.cfg",
            "lib/tzdb.dat",
            "lib/security",
            "conf"
        )
    )

    val customJlink = providers.gradleProperty("jlinkPath").orElse(
        providers.provider {
            val winStudio = File("C:/Program Files/Android/Android Studio/jbr/bin/jlink.exe")
            if (winStudio.isFile) winStudio.absolutePath else ""
        }
    )
    jlinkPath.set(customJlink)

    downloadCacheDir.set(File(gradle.gradleUserHomeDir, "caches/accmobile-jvm"))
}

android {
    namespace = "com.sagisawa.accmobile"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.sagisawa.accmobile"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    val ciKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")?.trim().orEmpty()
    val hasCiKeystore = ciKeystorePath.isNotEmpty()

    signingConfigs {
        if (hasCiKeystore) {
            create("release") {
                val ksFile = file(ciKeystorePath)
                require(ksFile.exists() && ksFile.isFile) {
                    "ANDROID_KEYSTORE_PATH points to a missing file: ${ksFile.absolutePath}"
                }
                storeFile = ksFile
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")?.takeIf { it.isNotEmpty() } ?: "android"
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")?.takeIf { it.isNotEmpty() } ?: "androiddebugkey"
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")?.takeIf { it.isNotEmpty() } ?: storePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasCiKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // Required so libjava_exec.so is unpacked into nativeLibraryDir with execute permission
            useLegacyPackaging = true
        }
    }

    androidResources {
        // Avoid double-compressing runtime.zip.xz
        noCompress += listOf("xz")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            prepareJvmAssets,
            PrepareJvmAssetsTask::assetsDir
        )
        variant.sources.jniLibs?.addGeneratedSourceDirectory(
            prepareJvmAssets,
            PrepareJvmAssetsTask::nativeLibsDir
        )
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.tukaani:xz:1.10")
    testImplementation("junit:junit:4.13.2")
}
