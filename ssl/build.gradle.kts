plugins {
    alias(libs.plugins.android.library)
}

val usePrebuiltSsl = providers.gradleProperty("usePrebuiltSsl").isPresent

android {
    namespace = "top.xjunz.tasker.ssl"
    compileSdk = libs.versions.compileSdk.get().toInt()
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        // When -PusePrebuiltSsl=true, the native libssl.so is NOT built by
        // CMake/ninja. Instead the .so files produced ahead of time with the
        // NDK clang driver (see jniLibs.prebuilt/) are packaged verbatim.
        // This exists because ninja hangs in confined sandboxes that block
        // child-process creation, which is what blocked assembleDebug before.
        if (!usePrebuiltSsl) {
            externalNativeBuild {
                cmake {
                    cppFlags += listOf("-std=c++11", "-fvisibility=hidden")
                    cFlags += "-fvisibility=hidden"
                }
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    if (!usePrebuiltSsl) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    // Package the clang-built .so files verbatim when CMake/ninja is bypassed.
    if (usePrebuiltSsl) {
        sourceSets {
            getByName("main") {
                jniLibs.directories.clear()
                jniLibs.directories.add("jniLibs.prebuilt")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.espresso.core)
}
