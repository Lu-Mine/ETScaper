import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// 官方客户端的固定签名密钥，与 backend/ets100/client.py 的 SECRET_KEY 是同一个值。
// 直接内置，构建时不需要 local.properties 或任何环境变量。
val etsSecret = "555ffbe95ccf4e9535a110170b445ab8"

// ---------------------------------------------------------------------------
// 发行签名来源
//
// 优先级：local.properties 里的 RELEASE_* 四项 > debug keystore。
// .jks 不进仓库，路径只在 local.properties（已被 .gitignore 忽略）里出现。
// 四项没配全、或 STORE_FILE 指向的文件不存在，就当成“没配”，退回 debug keystore，
// 免得 CI/新机器上因为缺文件直接配置期失败。
// ---------------------------------------------------------------------------
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

val releaseStoreFile: File? = localProps.getProperty("RELEASE_STORE_FILE")
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.let { rootProject.file(it) }
    ?.takeIf { it.isFile }

val releaseStorePassword: String = localProps.getProperty("RELEASE_STORE_PASSWORD").orEmpty()
val releaseKeyAlias: String = localProps.getProperty("RELEASE_KEY_ALIAS").orEmpty()
val releaseKeyPassword: String = localProps.getProperty("RELEASE_KEY_PASSWORD").orEmpty()

val hasOwnKeystore: Boolean = releaseStoreFile != null &&
    releaseStorePassword.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty() &&
    releaseKeyPassword.isNotEmpty()

android {
    namespace = "cn.xlumi.etscaper"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "cn.xlumi.etscaper"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0-demo"
        buildConfigField("String", "ETS100_SECRET_KEY", "\"$etsSecret\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // 只有 local.properties 里配了完整 RELEASE_* 才创建这个 signingConfig；
    // 没配就完全不声明，下面 release 直接复用 AGP 自带的 debug 签名。
    signingConfigs {
        if (hasOwnKeystore) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                // targetSdk 36 上 v2/v3 签名由 AGP 保证，v1 留着兼容老设备（minSdk 26 其实用不到，但无害）
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    /**
     * release 构建策略。
     *
     * 签名：demo 阶段直接用 debug keystore 签名 —— 就是为了 `assembleRelease` 出来的包
     * 能 `adb install -r` 装到模拟器上，验证 R8 有没有把东西削坏（debug 包验不出这个）。
     * 正式发版要换成自己的 jks：在 android/local.properties 里写
     * `RELEASE_STORE_FILE` / `RELEASE_STORE_PASSWORD` / `RELEASE_KEY_ALIAS` / `RELEASE_KEY_PASSWORD`，
     * 构建脚本会自动切到上面那个 release signingConfig；jks 本身永远不进仓库。
     *
     * 裁剪：isMinifyEnabled 开 R8（混淆 + 收缩 + 优化），isShrinkResources 顺带清未被引用的
     * 资源。两者是配套的 —— 只开 minify 会把可删资源留成空壳，只开 shrinkResources 又跑不起来。
     */
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (hasOwnKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:protocol"))
    implementation(project(":core:auth"))
    implementation(project(":core:paper"))
    implementation(project(":core:scoring"))
    implementation(project(":core:engine"))
    implementation(project(":data:local"))
    implementation(project(":data:remote"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
}
