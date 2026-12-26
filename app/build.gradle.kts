import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val moduleVersionName = "2.7.0"
val moduleVersionParts = moduleVersionName.split('.').map(String::toInt)
require(moduleVersionParts.size == 3 && moduleVersionParts[0] >= 0 &&
        moduleVersionParts.drop(1).all { it in 0..9 }) {
    "版本号须为主版本.次版本.修订号，次版本和修订号的范围为 0～9"
}
val moduleVersionCode = moduleVersionParts[0] * 100 + moduleVersionParts[1] * 10 + moduleVersionParts[2]

val keystoreFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystoreFile.exists()) keystoreFile.inputStream().use { load(it) }
}

android {
    namespace = "com.x"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "com.x"
        minSdk = 27
        targetSdk = 37
        versionCode = moduleVersionCode
        versionName = moduleVersionName

        buildConfigField(
                "String",
                "BUILD_TIME",
                "\"${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date())}\""
        )

        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        create("release") {
            val storePath = keystoreProps.getProperty("storeFile")
            if (!storePath.isNullOrBlank()) {
                storeFile = file(storePath)
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        // 冷启动对齐包：与 debug 同一套代码，关闭 debuggable 才能让 R8 真正裁剪，
        // 模块 APK 的 dex 体积直接决定 LSPosed 注入各进程的耗时。
        create("perf") {
            initWith(getByName("debug"))
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    "proguard-rules.pro",
                    "proguard-debug.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    "proguard-rules.pro"
            )
            if (!keystoreProps.getProperty("storeFile").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    lint {
        disable += setOf(
                "DiscouragedPrivateApi", "PrivateApi", "DiscouragedApi",
                "ChromeOsAbiSupport", "ObsoleteSdkInt"
        )
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    tasks.matching { it.name.startsWith("compile") && it.name.endsWith("ArtProfile") }
            .configureEach { enabled = false }

    packaging {
        jniLibs {
            // 只有 arm64；模块自己从 APK 里解 so 再加载，不需要系统 mmap，压缩存储省约 2.8MB。
            useLegacyPackaging = true
            excludes += listOf("lib/armeabi-v7a/**", "lib/x86/**", "lib/x86_64/**")
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "DebugProbesKt.bin"
            excludes += "META-INF/**/LICENSE.txt"
            excludes += "kotlin/**/*.kotlin_builtins"
            excludes += "kotlin/*.kotlin_builtins"
            excludes += "META-INF/*.version"
        }
    }

    testOptions { unitTests.isReturnDefaultValues = true }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")

    implementation("io.github.libxposed:service:102.0.0")

    // 宿主类、方法与调用关系的运行时锚点查询。
    implementation("org.luckypray:dexkit:2.3.0") {
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    }

    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.navigationevent:navigationevent:1.2.0")
    implementation("androidx.navigationevent:navigationevent-compose:1.2.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    val miuixVersion = "0.9.5-rc06"
    listOf("core", "ui", "preference", "squircle", "material", "blur", "icons-symbol", "glass", "nav").forEach { module ->
        implementation("top.yukonga.miuix.kmp:miuix-$module:$miuixVersion")
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.google.code.gson:gson:2.10.1")
    testImplementation("org.json:json:20240303")
    testImplementation("io.github.libxposed:api:102.0.0")
}
