plugins {
    id("com.android.application") version "8.5.2"
    id("org.jetbrains.kotlin.android") version "1.9.24"
}

// 产物仍然落在 /tmp，与你原来的 CI 路径保持一致
layout.buildDirectory.set(file("${System.getProperty("java.io.tmpdir")}/sysmonitor-build"))

android {
    namespace = "com.sysmonitor.overlay"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.sysmonitor.overlay"
        minSdk = 24
        targetSdk = 34
        versionCode = 2
        versionName = "1.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // TODO 自用可先用 debug 签名；要分发就换成自己的 keystore
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        getByName("main") {
            // 保持“单文件 + 无 res 目录”的结构：源码就在仓库根目录
            manifest.srcFile("AndroidManifest.xml")
            java.setSrcDirs(listOf("."))
            res.setSrcDirs(emptyList<String>())
            assets.setSrcDirs(emptyList<String>())
        }
    }
}

// 根目录里还躺着 build.gradle.kts / settings.gradle.kts，别让 Kotlin 把它们当源码
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    exclude("**/*.kts")
}
