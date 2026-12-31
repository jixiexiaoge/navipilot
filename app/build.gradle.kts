import java.util.Properties
import java.io.FileOutputStream
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.JarEntry
import org.objectweb.asm.*

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.detekt)
}

detekt {
    buildUponDefaultConfig = true
    allRules = false
    config.setFrom(files("$rootDir/config/detekt/detekt-config.yml"))
}

// P0-1：签名配置集中读取一次，供 signingConfigs 与发布校验任务共用（顶层可见）。
// 从 local.properties 读取，不硬编码密码；不要提交该文件到版本库。
val releaseSigningProps = Properties().apply {
    val propsFile = rootProject.file("local.properties")
    if (propsFile.exists()) propsFile.inputStream().use { load(it) }
}
val releaseStoreFile = project.file(
    releaseSigningProps.getProperty("RELEASE_STORE_FILE", "release.keystore")
)
val releaseSigningReady = releaseStoreFile.isFile &&
    releaseSigningProps.getProperty("RELEASE_STORE_PASSWORD").orEmpty().isNotBlank() &&
    releaseSigningProps.getProperty("RELEASE_KEY_ALIAS").orEmpty().isNotBlank() &&
    releaseSigningProps.getProperty("RELEASE_KEY_PASSWORD").orEmpty().isNotBlank()

android {
    /*
     * 单测里 android.util.Log 默认会抛「not mocked」。
     *
     * 适配器在「探针会话变更 / 旧会话回跳」两处会打日志（这两条正是需要被测试覆盖的路径），
     * 与其在业务代码里包 runCatching，不如按 Android 官方推荐打开 returnDefaultValues：
     * 未被 mock 的 android.* 方法返回类型默认值，测试只关心业务行为。
     */
    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    namespace = "com.jixiexiaoge.drivingassist"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.jixiexiaoge.drivingassist"
        minSdk = 31
        targetSdk = 35
        // versionCode 规范：26 + MM + DD + 当日序号。
        versionCode = 26121405
        versionName = "14.5.5"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // GitHub OAuth Client ID（从 local.properties 读取，不硬编码）
        val props = Properties()
        val localPropsFile = rootProject.file("local.properties")
        if (localPropsFile.exists()) props.load(localPropsFile.inputStream())
        buildConfigField("String", "GITHUB_CLIENT_ID", "\"${props.getProperty("GITHUB_CLIENT_ID", "Ov23ctaOHfiktpd9aTE6")}\"")

    }


    // 签名配置：使用文件顶层统一读取的 releaseSigningProps / releaseStoreFile。
    signingConfigs {
        create("release") {
            storeFile = releaseStoreFile
            storePassword = releaseSigningProps.getProperty("RELEASE_STORE_PASSWORD", "")
            keyAlias = releaseSigningProps.getProperty("RELEASE_KEY_ALIAS", "")
            keyPassword = releaseSigningProps.getProperty("RELEASE_KEY_PASSWORD", "")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
                "security-config.pro",
            )
            isDebuggable = false
            isJniDebuggable = false
            isPseudoLocalesEnabled = false
            isCrunchPngs = true
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
            isMinifyEnabled = false
            isShrinkResources = false
            isDebuggable = true
            isJniDebuggable = false
            isPseudoLocalesEnabled = false
            isCrunchPngs = false
            packaging {
                jniLibs {
                    pickFirsts += listOf("**/libc++_shared.so")
                    keepDebugSymbols += setOf(
                        "*/libc++_shared.so",
                        "*/libnavicore.so",
                        "*/libsynthesizer.so",
                        "*/libtxmapvis.so"
                    )
                }
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        isCoreLibraryDesugaringEnabled = true
    }
    
    // Kotlin JVM 目标版本（必须与 Java compileOptions 一致）
    kotlinOptions {
        jvmTarget = "11"
        // 修复 Kotlin 编译器内部错误
        freeCompilerArgs += listOf(
            "-Xjvm-default=all",  // 启用 JVM 默认方法
            "-Xno-call-assertions",  // 减少编译时断言检查
            "-Xno-param-assertions",
            "-Xno-receiver-assertions"
        )
    }
    
    // Kotlin Compose Compiler配置（Gradle 9.x + Kotlin 2.1）
    composeCompiler {
        // 启用强跳过模式以提升性能
        // enableStrongSkippingMode = true  // 已废弃，使用featureFlags
    }

    // Google Navigation SDK 需要较大的 heap（Gradle 9.x 已移除 dexOptions javaMaxHeapSize）

    buildFeatures {
        compose = true
        buildConfig = true  // 启用BuildConfig生成
        aidl = true
    }

    lint {
        /*
         * 2026-11-28：
         * - `DuplicateNamespace` 不是合法的检查项 id（lint 会报 UnknownIssueId），删掉；
         * - `LogNotTimber` 占全部告警的 90%（960/1047），而本项目**刻意**统一用 android.util.Log
         *   （logcat 探针就是要抓原始 tag，接 Timber 反而多一层转发）。开着它只会把
         *   真正要看的 40 多条有效告警淹掉，所以关掉。
         */
        disable += "LogNotTimber"
        disable += "PackagedPrivateKey"
    }

    // R8优化配置
    packaging {
        resources {
            merges += setOf("META-INF/LICENSE*.md", "META-INF/NOTICE*.md")
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/license.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/notice.txt",
                "META-INF/ASL2.0",
                "META-INF/*.kotlin_module",
                "META-INF/*.version",
                "META-INF/proguard/*",
                "META-INF/com.android.tools/*",
                "META-INF/gradle-plugins/*",
                "META-INF/versions/*",
                "META-INF/INDEX.LIST",
                "META-INF/io.netty.versions.properties",
            )
        }
        jniLibs {
            pickFirsts += listOf(
                "**/libc++_shared.so",
            )
        }
    }
    
    
    // 启用资源混淆（使用新的 androidResources API）
    androidResources {
        ignoreAssetsPattern += setOf("!.svn", "!.git", "!.ds_store", "!*.scc", ".*", "<dir>_*", "!CVS", "!thumbs.db", "!picasa.ini", "!*~")
    }
}



dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)

    // Material View层组件 - 已移除（原为腾讯导航SDK提供主题属性）

    // AppCompat - 已移除（原为腾讯SDK drawable主题解析）

    // HTTP客户端 - 用于导航确认API请求和反馈提交
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    /*
     * 行程中心：分段视频播放（2026-11-27）。
     *
     * 只加 exoplayer + ui：P0 播的是车端 `video/{segment}` 的单文件流（progressing），
     * 不需要 HLS/MP4 分离的额外模块。若阶段 0 验证发现车端给的是 HLS，
     * 再补 media3-exoplayer-hls 一行即可。
     */
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    /*
     * 回放 HUD 需要解压车端日志（2026-11-29）。
     *
     * - zstd-jni 用 **AAR** 而不是 jar：jar 里只有桌面平台的 .so，AAR 才带
     *   `jni/arm64-v8a/libzstd-jni-*.so`（本机/车机都是 arm64）。
     *   代价是四个 ABI 各一份 .so，APK +约 2.4MB；只装自己用，不做 ABI 裁剪
     *   （裁了会连带影响其它 native 依赖，收益不值）。
     * - commons-compress 只为历史 `.bz2` 日志；Zstd 走 zstd-jni。
     */
    implementation("com.github.luben:zstd-jni:1.5.6-9@aar")
    implementation("org.apache.commons:commons-compress:1.26.2")
    testImplementation("com.github.luben:zstd-jni:1.5.6-9")
    debugImplementation("com.squareup.okhttp3:logging-interceptor:4.12.0")
    implementation("com.google.code.gson:gson:2.10.1")
    
    // Koin依赖注入 - 已移除（无使用）
    // implementation("io.insert-koin:koin-android:3.5.3")
    // implementation("io.insert-koin:koin-androidx-compose:3.5.3")
    // implementation("io.insert-koin:koin-androidx-navigation:3.5.3")
    
    // Timber日志库 - P2 代码质量优化
    implementation("com.jakewharton.timber:timber:5.0.1")
    
    // DataStore - P3 功能增强（示例）
    // 已移除（无代码使用）
    // implementation("androidx.datastore:datastore-preferences:1.0.0")
    
    // 🆕 安全存储（EncryptedSharedPreferences）
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Amap Auto virtual-display projection for browser/Tesla viewing
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:4.3")
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")

    // ZeroMQ - 已移除（无使用）
    // implementation("org.zeromq:jeromq:0.6.0")

    // SSH - 用于远程连接 comma3 设备
    // 已移除（SshConnectionManager 已删除）
    // implementation("com.hierynomus:sshj:0.38.0")
    //
    // SLF4J - SSHJ依赖的日志框架
    // implementation("org.slf4j:slf4j-api:2.0.9")
    // implementation("com.github.tony19:logback-android:3.0.0")
    //
    // BouncyCastle - 用于解析 RSA 私钥（SSHJ需要）
    // implementation("org.bouncycastle:bcprov-jdk18on:1.77")
    // BouncyCastle - 已移除（SSH 已删除）
    // implementation("org.bouncycastle:bcpkix-jdk18on:1.77")

    // 测试框架 - P0 优先级优化
    testImplementation(libs.junit)
    testImplementation("com.google.truth:truth:1.1.5")  // Google Truth 断言库
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")  // 协程测试
    testImplementation("io.mockk:mockk:1.13.8")  // Kotlin Mock 框架
    testImplementation("org.json:json:20240303")
    // 车端 7000 API 客户端用假服务器做真 HTTP 验证（Android 单测的 android.jar 里没有 com.sun.net.httpserver）
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    androidTestImplementation("io.mockk:mockk-android:1.13.8")  // Android Mock 支持
    
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}

// P0-1：出正式包前强制校验签名。
// 以前 local.properties 缺失时会静默落到 release.keystore + 空密码，AGP 可能退回
// debug 签名，装到设备上与正式包互不兼容（只能卸载重装），且很难从现象反推原因。
// 现在只要跑 assembleRelease / bundleRelease，缺任何一项就直接拒绝出包。
val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    doLast {
        check(releaseSigningReady) {
            "Release 签名未配置完整，拒绝出包：\n" +
                "  RELEASE_STORE_FILE=$releaseStoreFile (exists=${releaseStoreFile.isFile})\n" +
                "  RELEASE_STORE_PASSWORD=" +
                (if (releaseSigningProps.getProperty("RELEASE_STORE_PASSWORD").orEmpty()
                        .isNotBlank()) "已配置" else "缺失") + "\n" +
                "  RELEASE_KEY_ALIAS=" +
                (if (releaseSigningProps.getProperty("RELEASE_KEY_ALIAS").orEmpty()
                        .isNotBlank()) "已配置" else "缺失") + "\n" +
                "  RELEASE_KEY_PASSWORD=" +
                (if (releaseSigningProps.getProperty("RELEASE_KEY_PASSWORD").orEmpty()
                        .isNotBlank()) "已配置" else "缺失") + "\n" +
                "请在项目根目录 local.properties 配置以上四项（不要提交到版本库）。"
        }
        logger.lifecycle("Release signing verified: ${releaseStoreFile.name}")
    }
}
tasks.matching { it.name == "assembleRelease" || it.name == "bundleRelease" }
    .configureEach { dependsOn(verifyReleaseSigning) }
