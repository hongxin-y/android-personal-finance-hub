plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

private fun gitOutput(vararg args: String): String = runCatching {
    ProcessBuilder(listOf("git") + args.toList())
        .directory(rootProject.projectDir)
        .redirectErrorStream(true)
        .start()
        .inputStream
        .bufferedReader()
        .use { it.readText().trim() }
}.getOrDefault("unknown")

private val sourceGitSha = gitOutput("rev-parse", "--short=12", "HEAD")
private val sourceGitDirty = gitOutput("status", "--porcelain").isNotBlank()

android {
    namespace = "com.relos.personalfinance"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.relos.personalfinance"
        minSdk = 26
        targetSdk = 35
        versionCode = 110
        versionName = "0.16.35"
        buildConfigField("String", "GIT_SHA", "\"$sourceGitSha${if (sourceGitDirty) "-dirty" else ""}\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/NOTICE.md"
            excludes += "/META-INF/LICENSE.md"
        }
    }

    testOptions {
        unitTests {
            // Robolectric 需要真实 Android 资源与 SQLite（本机无真机/模拟器）。
            isIncludeAndroidResources = true
        }
    }
}

ksp {
    // 导出 Room schema，便于审计表结构与迁移（1.json 缺失属历史原因，见 docs/offline_import_v02.md）。
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 本地邮箱连接：仅使用 IMAP/SMTP over TLS，不保存邮箱明文密码。
    implementation("com.sun.mail:android-mail:1.6.7")
    implementation("com.sun.mail:android-activation:1.6.7")
    // Apache-2.0 纯 Java ZIP 解析：支持支付宝/招行邮件附件的 ZipCrypto 与 AES 加密压缩包，密码仅在内存中一次性使用。
    implementation("net.lingala.zip4j:zip4j:2.11.5")
    // Apache-2.0 Android port; text extraction runs locally, including Android 8+.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")

    testImplementation("junit:junit:4.13.2")
    // v0.3：本地 Compose 交互验收（版本由上面的 composeBom 统一决定，不单独升级依赖）。
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.room:room-testing:2.6.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}
