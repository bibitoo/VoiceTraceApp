plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "cn.jetool.teleprompter"
    compileSdk = 34

    defaultConfig {
        applicationId = "cn.jetool.teleprompter"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "1.0.0"
    }

    signingConfigs {
        // 与捷兔社区 App 同一签名：同签名共享登录（JetDeskSessionProvider）才认；
        // 用本机默认 debug key 会读不到社区 App 的登录态。
        create("jetdesk") {
            storeFile = rootProject.file("signing/jetdesk-release.keystore")
            storePassword = "jetdesk2026"
            keyAlias = "jetdesk"
            keyPassword = "jetdesk2026"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("jetdesk")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("jetdesk")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // 音色管理包（cosyvoice-voice）：零第三方依赖的 AAR，含发现/列表/克隆/删除/试听/合成。
    // 只给文件不给仓库（没有发布到任何 maven），接入说明见 ../../音色管理包/README.md。
    implementation(files("libs/cosyvoice-voice-1.0.3.aar"))

    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

}
