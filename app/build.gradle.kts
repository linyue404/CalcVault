import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 从根目录的 keystore.properties 读签名信息（该文件不进 git，见 .gitignore）。
// 文件不存在时 release 包保持"未签名"，不会让构建失败。
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
val hasReleaseKey = keystoreProps.getProperty("storeFile") != null

android {
    namespace = "com.tools.simplecalculator"
    compileSdk = 35

    defaultConfig {
        // 包名会显示在“应用信息”里，必须看起来像一个普通小工具
        applicationId = "com.tools.simplecalculator"
        minSdk = 26          // 26+ 才有完整的文件级加密与 Keystore AES-GCM 支持
        targetSdk = 35
        versionCode = 18
        versionName = "1.0.17"

        // 只打包中英文，减小体积、减少可被静态分析的资源
        resourceConfigurations += listOf("zh", "en")
    }

    // ── 两个 flavor：唯一的区别是"要不要网络" ────────────────────────────────
    //  offline：一个网络权限都没有，检查更新 = 打开下载页（浏览器去下载）
    //  online ：拿到 INTERNET + REQUEST_INSTALL_PACKAGES，能自己拉版本清单、
    //           自己下 APK、校验签名后拉起系统安装器覆盖安装
    //  applicationId 保持一致，所以两个包可以互相覆盖安装，数据都留着。
    flavorDimensions += "net"
    productFlavors {
        create("offline") {
            dimension = "net"
            buildConfigField("boolean", "HAS_NET", "false")
        }
        create("online") {
            dimension = "net"
            buildConfigField("boolean", "HAS_NET", "true")
        }
    }

    buildFeatures {
        viewBinding = true   // 选项 A：XML + ViewBinding
        buildConfig = true   // VaultApp 里用 BuildConfig.DEBUG 决定是否开 StrictMode
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // 调试包与正式包不同包名，避免覆盖正式包的数据
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true       // R8：混淆 + 抹 Log
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 签名信息不硬编码在仓库里，从 keystore.properties 读
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf("META-INF/*.kotlin_module", "DebugProbesKt.bin")
        }
    }
}

dependencies {
    // ── 白名单：只用下面这几个基础库 ──
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")        // Photo Picker 合约
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.exifinterface:exifinterface:1.3.7")  // 需求指定的 EXIF 剥离
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")        // lifecycleScope
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1") // 导入流程需要 IO 调度与取消


    // 只用于 JVM 单元测试（验证加密容器格式），不进 APK
    testImplementation("junit:junit:4.13.2")

    // ── 明确禁止（写在这里是为了让 review 时一眼看到）──
    // 禁止：coil / glide / picasso（自带磁盘缓存 + 可能联网）
    // 禁止：任何 crypto 三方库（直接 javax.crypto）
    // 禁止：firebase / analytics / crashlytics / okhttp / retrofit / webview
    // 禁止：androidx.security:security-crypto（已废弃，且它的封装不满足“文件头防篡改”需求）
}
