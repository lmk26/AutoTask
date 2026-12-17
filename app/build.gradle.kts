plugins {
    alias(libs.plugins.android.application)
    // legacy-kapt is required even though no kapt(...) processor is declared: with
    // `android.buildFeatures.dataBinding = true`, the data binding compiler
    // generates the *BindingImpl classes through the kapt stub pipeline.
    // Removing it makes data binding fail to resolve custom BindingAdapters
    // ("Cannot find a setter for <TextView linkable>").
    alias(libs.plugins.android.legacy.kapt)
    alias(libs.plugins.refine)
    alias(libs.plugins.kotlin.serialization)
}

val commonSigningStore = providers.gradleProperty("common.signing.storeFile")

android {
    signingConfigs {
        if (commonSigningStore.isPresent) {
            create("common") {
                storeType = "PKCS12"
                storeFile = file(commonSigningStore.get())
                storePassword = providers.gradleProperty("common.signing.storePassword").get()
                keyAlias = providers.gradleProperty("common.signing.keyAlias").get()
                keyPassword = providers.gradleProperty("common.signing.keyPassword").get()
            }
        }
    }

    namespace = "top.xjunz.tasker"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "io.github.lmk26.autotask"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 200
        versionName = "2.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("x86", "arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    // Publish one APK per ABI plus a universal APK (GitHub release assets).
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    // No per-ABI versionCode override on purpose: all five APKs (four splits + universal)
    // share the exact same versionCode from `defaultConfig`.
    //
    // History: this used to be `tier * 10000 + versionCode` so that each split carried a
    // distinct, higher code than the universal APK. That made the packages mutually
    // incomparable — installing universal over a split (or the reverse) was rejected as a
    // downgrade, and which one lost depended on which tier you happened to have installed.
    // A single shared code removes that whole class of problem: any package can be installed
    // over any other package of the same version, in either direction.
    //
    // The value must stay above every previously shipped code, because older releases shipped
    // with tiered codes (v1.6.9.3's armeabi-v7a build was 10087, the tier-5 universal of this
    // very version was 50088). 51000 clears all of them. Bump it by 1 each version.

    buildTypes {
        release {
            isShrinkResources = true
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (commonSigningStore.isPresent) {
                signingConfig = signingConfigs.getByName("common")
            }
        }
        debug {
            isDebuggable = true
            isMinifyEnabled = false
            versionNameSuffix = "-debug"
            if (commonSigningStore.isPresent) {
                signingConfig = signingConfigs.getByName("common")
            }
        }
    }

    buildFeatures {
        dataBinding = true
        aidl = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        disable += "NullSafeMutableLiveData"
    }
}

dependencies {
    compileOnly(project(":hidden-apis"))
    implementation(project(":tasker-engine"))
    implementation(project(":coroutine-ui-automator"))
    implementation(project(":shared-library"))
    implementation(project(":ssl"))

    implementation(libs.appcenter.analytics)
    implementation(libs.appcenter.crashes)

    // shizuku
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    // libsu
    implementation(libs.libsu.core)
    implementation(libs.libsu.service)
    // ktx
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment.ktx)
    // kt reflection
    implementation(libs.kotlin.reflect)
    // design
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    // coroutine
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    // ktor
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    // lifecycle
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.livedata.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    // hidden api bypass
    implementation(libs.hiddenapibypass)
    // app icon loader
    implementation(libs.appiconloader)
    // test
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.espresso.core)
    // debugImplementation("com.squareup.leakcanary:leakcanary-android:2.10")
}
