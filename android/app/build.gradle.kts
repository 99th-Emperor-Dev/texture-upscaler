plugins { id("com.android.application") }

val home = System.getProperty("user.home")
val thirdParty = File(home, providers.gradleProperty("upscaler.thirdParty").get())

android {
    namespace = "com.textureupscaler.app"
    compileSdk = 36
    ndkVersion = "26.0.10792818"
    defaultConfig {
        applicationId = "com.textureupscaler.app"
        minSdk = 28
        targetSdk = 35
        versionCode = 4
        versionName = "2.2"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static",
                    "-DTHIRD_PARTY=${thirdParty.absolutePath.replace('\\', '/')}")
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.5"
            buildStagingDirectory = File(home, "upscaler-build/android/cxx")
        }
    }
    // The presets and AI models are the same files the PC app uses.
    sourceSets["main"].assets.srcDir("../../shared")
    androidResources { noCompress += listOf("bin", "param") }
    // Needed by libadrenotools: its hook libraries must exist as real files.
    packaging { jniLibs { useLegacyPackaging = true } }
    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with this PC's debug key so it can be installed directly.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
