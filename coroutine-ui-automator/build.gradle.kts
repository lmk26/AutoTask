plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "top.xjunz.tasker.uiautomator"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            // 上游 4608e42 起这里是 true，但本模块的 proguard-rules.pro 一直是空模板。
            // 库模块的 minifyEnabled 会让 AGP 对库单独跑一次 R8（规则只有本模块的空文件，
            // 看不到 app 的 keep），于是 CoroutineUiAutomatorBridge / CoroutineUiDevice 这些
            // 只被继承与反射使用的类被整体收缩，release dex 里这个包只剩 R 类。
            // 症状：release 包 Shizuku 服务进程启动即
            // NoClassDefFoundError: Ltop/xjunz/tasker/uiautomator/CoroutineUiAutomatorBridge;
            // → 界面弹"发生错误"。最终收缩由 :app 的 R8 统一负责（与其余 5 个库模块一致）。
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":ui-automator"))
    implementation(project(":shared-library"))
    // ktx
    implementation(libs.androidx.core.ktx)
    // coroutine
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.espresso.core)
}
