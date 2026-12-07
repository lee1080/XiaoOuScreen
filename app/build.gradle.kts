import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val composeCompilerVersion = "1.5.8"

// 自动版本自增管理 (每构建一次增加一个小版本)
val versionPropsFile = rootProject.file("version.properties")
val versionProps = Properties()

if (versionPropsFile.exists()) {
    FileInputStream(versionPropsFile).use { versionProps.load(it) }
} else {
    versionProps["VERSION_MAJOR"] = "1"
    versionProps["VERSION_MINOR"] = "0"
    versionProps["VERSION_PATCH"] = "0"
    versionProps["VERSION_BUILD"] = "0"
}

val isBuilding = gradle.startParameter.taskNames.any { name ->
    val lower = name.lowercase()
    lower.contains("assemble") || lower.contains("bundle") || lower.contains("build") || lower.contains("package") || lower.contains("install")
}

var major = (versionProps["VERSION_MAJOR"] as? String)?.toIntOrNull() ?: 1
var minor = (versionProps["VERSION_MINOR"] as? String)?.toIntOrNull() ?: 0
var patch = (versionProps["VERSION_PATCH"] as? String)?.toIntOrNull() ?: 0
var buildNum = (versionProps["VERSION_BUILD"] as? String)?.toIntOrNull() ?: 0

if (isBuilding) {
    patch += 1
    buildNum += 1
    versionProps["VERSION_PATCH"] = patch.toString()
    versionProps["VERSION_BUILD"] = buildNum.toString()
    FileOutputStream(versionPropsFile).use { 
        versionProps.store(it, "Auto-incremented build version for XiaoOu Screen") 
    }
}

val currentVersionCode = buildNum.coerceAtLeast(1)
val currentVersionName = "$major.$minor.$patch"

// 读取本地安全密钥配置（不进公开 GitHub 仓库）并生成混淆后的 Native C++ 头文件
val localProps = Properties()
listOf(
    rootProject.file("../xiaoou_secrets.properties"),
    rootProject.file("../local.properties"),
    rootProject.file("local.properties")
).forEach { f ->
    if (f.exists()) {
        FileInputStream(f).use { localProps.load(it) }
    }
}
val appHmacSecret = (localProps.getProperty("xiaoou.appHmacSecret")
    ?: System.getenv("XIAOOU_APP_HMAC_SECRET")
    ?: "").trim()
val appCertSha256Hex = (localProps.getProperty("xiaoou.appCertSha256")
    ?: System.getenv("XIAOOU_APP_CERT_SHA256")
    ?: "").replace(":", "").trim().uppercase()

val nativeGenIncludeDir = layout.buildDirectory.dir("generated/xiaoou_native/include").get().asFile
val nativeSecretHeaderFile = File(nativeGenIncludeDir, "secret_obf.h")
val nativeSecretStampFile = File(nativeGenIncludeDir, ".secret_stamp")

fun generateObfuscatedSecretHeader() {
    nativeGenIncludeDir.mkdirs()
    val pkgName = "com.car.xiaoouscreen"
    val stampInput = "v2|$appHmacSecret|$appCertSha256Hex|$pkgName"
    val stampDigest = MessageDigest.getInstance("SHA-256")
        .digest(stampInput.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    if (nativeSecretHeaderFile.exists() &&
        nativeSecretStampFile.exists() &&
        nativeSecretStampFile.readText(Charsets.UTF_8).trim() == stampDigest
    ) {
        return
    }

    val rng = SecureRandom()
    val secretBytes = appHmacSecret.toByteArray(Charsets.UTF_8)
    val secretMask = ByteArray(secretBytes.size.coerceAtLeast(1))
    rng.nextBytes(secretMask)
    val secretEnc = if (secretBytes.isNotEmpty()) {
        ByteArray(secretBytes.size) { i ->
            val salt = ((i * 0x5A + 0xA5) and 0xFF)
            ((secretBytes[i].toInt() and 0xFF) xor (secretMask[i].toInt() and 0xFF) xor salt).toByte()
        }
    } else {
        byteArrayOf(0)
    }

    val certValid = appCertSha256Hex.length == 64 && appCertSha256Hex.all { it in '0'..'9' || it in 'A'..'F' }
    val certBytes = if (certValid) {
        ByteArray(32) { i -> appCertSha256Hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    } else {
        ByteArray(32)
    }
    val certMask = ByteArray(32)
    rng.nextBytes(certMask)
    val certEnc = ByteArray(32) { i ->
        val salt = ((i * 0x1F + 0x73) and 0xFF)
        ((certBytes[i].toInt() and 0xFF) xor (certMask[i].toInt() and 0xFF) xor salt).toByte()
    }

    val pkgBytes = pkgName.toByteArray(Charsets.UTF_8)
    val pkgMask = ByteArray(pkgBytes.size)
    rng.nextBytes(pkgMask)
    val pkgEnc = ByteArray(pkgBytes.size) { i ->
        val salt = ((i * 0x3D + 0x5A) and 0xFF)
        ((pkgBytes[i].toInt() and 0xFF) xor (pkgMask[i].toInt() and 0xFF) xor salt).toByte()
    }

    fun ByteArray.toCppHexArray(): String =
        joinToString(", ") { "0x%02Xu".format(it.toInt() and 0xFF) }

    val headerText = buildString {
        appendLine("#pragma once")
        appendLine("#include <cstddef>")
        appendLine("#include <cstdint>")
        appendLine()
        appendLine("namespace xiaoou_sec {")
        appendLine("static constexpr size_t kSecretLen = ${secretBytes.size};")
        appendLine("static const volatile uint8_t kSecretEnc[${secretEnc.size}] = { ${secretEnc.toCppHexArray()} };")
        appendLine("static const volatile uint8_t kSecretMask[${secretMask.size}] = { ${secretMask.toCppHexArray()} };")
        appendLine()
        appendLine("static constexpr bool kCertCheckEnabled = ${if (certValid) "true" else "false"};")
        appendLine("static const volatile uint8_t kCertSha256Enc[32] = { ${certEnc.toCppHexArray()} };")
        appendLine("static const volatile uint8_t kCertSha256Mask[32] = { ${certMask.toCppHexArray()} };")
        appendLine()
        appendLine("static constexpr size_t kPkgLen = ${pkgBytes.size};")
        appendLine("static const volatile uint8_t kPkgEnc[${pkgBytes.size}] = { ${pkgEnc.toCppHexArray()} };")
        appendLine("static const volatile uint8_t kPkgMask[${pkgMask.size}] = { ${pkgMask.toCppHexArray()} };")
        appendLine("} // namespace xiaoou_sec")
    }

    nativeSecretHeaderFile.writeText(headerText, Charsets.UTF_8)
    nativeSecretStampFile.writeText(stampDigest, Charsets.UTF_8)
    if (appHmacSecret.isEmpty()) {
        logger.warn("[XiaoOuScreen] xiaoou.appHmacSecret is empty in local.properties; store downloads requiring HMAC will be disabled.")
    }
}

generateObfuscatedSecretHeader()

val generateNativeSecretHeaderTask = tasks.register("generateNativeSecretHeader") {
    doLast {
        generateObfuscatedSecretHeader()
    }
}

tasks.configureEach {
    if (name == "preBuild" || name.startsWith("configureCMake") || name.startsWith("buildCMake")) {
        dependsOn(generateNativeSecretHeaderTask)
    }
}

android {
    namespace = "com.car.xiaoouscreen"
    compileSdk = 34
    ndkVersion = "25.2.9519653"

    defaultConfig {
        applicationId = "com.car.xiaoouscreen"
        minSdk = 24
        targetSdk = 28
        versionCode = currentVersionCode
        versionName = currentVersionName

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                arguments += "-DXIAOOU_GEN_INCLUDE_DIR=${nativeGenIncludeDir.absolutePath.replace("\\", "/")}"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        create("aospPlatform") {
            val keyFile = rootProject.file("key/aosp_platform.jks")
            if (keyFile.exists()) {
                storeFile = keyFile
                storePassword = "android"
                keyAlias = "android"
                keyPassword = "android"
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            val aospConfig = signingConfigs.getByName("aospPlatform")
            if (aospConfig.storeFile != null) {
                signingConfig = aospConfig
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            val aospConfig = signingConfigs.getByName("aospPlatform")
            if (aospConfig.storeFile != null) {
                signingConfig = aospConfig
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    applicationVariants.all {
        outputs.all {
            val outputImpl = this as? com.android.build.gradle.internal.api.ApkVariantOutputImpl
            if (outputImpl != null) {
                if (buildType.name == "release") {
                    outputImpl.outputFileName = "XiaoOuScreen-v${versionName}.apk"
                } else {
                    outputImpl.outputFileName = "XiaoOuScreen-v${versionName}-${buildType.name}.apk"
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        aidl = true
        buildConfig = true
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = composeCompilerVersion
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.6.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.6.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.6.2")

    val composeBom = platform("androidx.compose:compose-bom:2024.02.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Retrofit + OkHttp + Gson
    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.retrofit2:converter-gson:2.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.10.1")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Glide for album cover loading
    implementation("com.github.bumptech.glide:glide:4.16.0")

    // Palette for cover color extraction
    implementation("androidx.palette:palette-ktx:1.0.0")

    // Media session compat
    implementation("androidx.media:media:1.7.0")

    // Rhino JavaScript engine (pure Java, runs on all Android architectures)
    implementation("org.mozilla:rhino:1.7.15")

    // UI layouts
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // Tencent libpag for A/C slot cute pet PAG animation
    implementation("com.tencent.tav:libpag:4.5.102")
}
